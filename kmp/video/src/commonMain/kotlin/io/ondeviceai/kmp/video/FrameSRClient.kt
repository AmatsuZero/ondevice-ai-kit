/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.video

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.BackendResolution
import io.ondeviceai.kmp.core.BackendResolver
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityClient
import io.ondeviceai.kmp.core.FrameBuffer
import io.ondeviceai.kmp.core.FrameSRBackend
import io.ondeviceai.kmp.core.FrameSupport
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 异步逐帧视频超分 KMP 门面客户端。
 * 负责维护帧 lease 移交、超时回退原画、generation 过期结果丢弃以及关闭时的在途提交等待。
 *
 * @param backends 注册的逐帧超分后端列表，`backendId` 不可为空或重复。
 * @param defaultBackendId 可选的默认后端 ID。
 * @param dispatcher 用于驱动超时调度的协程调度器。
 */
class FrameSRClient(
    backends: List<FrameSRBackend>,
    private val defaultBackendId: String? = null,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : CapabilityClient {
    private enum class DeliveryState {
        PENDING,
        TIMED_OUT,
        DROPPED,
    }

    private class Request(
        val generation: Long,
        val backendId: String,
        val backend: FrameSRBackend,
        val callback: (FrameSRResult) -> Unit,
    ) {
        var timeoutJob: Job? = null
    }

    private data class RequestState(val delivery: DeliveryState = DeliveryState.PENDING)

    private data class ClientState(
        val closing: Boolean = false,
        val closed: Boolean = false,
        val infos: List<CapabilityBackendInfo> = emptyList(),
        val latestGeneration: Long? = null,
        val inFlight: Map<Request, RequestState> = emptyMap(),
        val submitHandoffs: Int = 0,
    )

    private data class Transition<T>(val state: ClientState, val result: T)

    private data class CompletionAction(
        val result: FrameSRResult? = null,
        val releaseOutput: FrameBuffer? = null,
    )

    private val orderedBackends: List<FrameSRBackend>
    private val backendMap: Map<String, FrameSRBackend>
    private val state = MutableStateFlow(ClientState())
    private val refreshMutex = Mutex()
    private val closeMutex = Mutex()
    private val closedBackends = mutableSetOf<String>()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    init {
        val seen = mutableSetOf<String>()
        backends.forEach { backend ->
            require(backend.backendId.isNotBlank()) { "backendId must not be blank" }
            require(seen.add(backend.backendId)) { "duplicate frame SR backendId: ${backend.backendId}" }
        }
        orderedBackends = backends.toList()
        backendMap = orderedBackends.associateBy { it.backendId }
        require(defaultBackendId == null || defaultBackendId in backendMap) {
            "defaultBackendId is not registered: $defaultBackendId"
        }
    }

    /** 刷新并缓存所有已注册逐帧后端的可用性快照。 */
    override suspend fun listBackends(): List<CapabilityBackendInfo> = refreshMutex.withLock {
        ensureOpen()
        val infos = orderedBackends.map { it.availability() }
        ensureOpen()
        updateState { current ->
            Transition(current.copy(infos = infos.toList()), Unit)
        }
        infos
    }

    /**
     * 刷新已注册后端的可用性，判断 [preference] 能否选中可用后端。
     * 要单独查询某个实现，请将其后端 ID 传给 [BackendPreference.Explicit]；
     * 仅设备支持该实现所用的图形 API，不会使未注册的后端变为可用。
     * 查询成功不保证给定输入帧受支持，应用可用 [diagnose] 检查帧兼容性。
     */
    override suspend fun isAvailable(
        preference: BackendPreference,
    ): Boolean = BackendResolver.isAvailable(listBackends(), preference, defaultBackendId)

    /**
     * 基于最近一次缓存的可用性快照诊断指定输入帧是否受支持；
     * 调用前需至少调用过一次 [listBackends]、[availableBackends] 或 [isAvailable] 以刷新快照。
     */
    fun diagnose(
        frame: FrameBuffer,
        preference: BackendPreference = BackendPreference.Auto,
    ): FrameSupport {
        val resolution = BackendResolver.resolve(state.value.infos, preference, defaultBackendId)
        return when (resolution) {
            is BackendResolution.Selected -> {
                val backend = backendMap[resolution.backend.backendId]
                    ?: return unsupported(UnavailableReason.BACKEND_NOT_LINKED, "Selected backend is not registered")
                when (val support = backend.support(frame)) {
                    is FrameSupport.Unsupported -> if (support.detail.isBlank()) {
                        unsupported(support.reason, "Backend ${backend.backendId} returned no support detail")
                    } else {
                        support
                    }
                    FrameSupport.Supported -> support
                }
            }
            is BackendResolution.Rejected -> unsupported(
                reason = (resolution.error as? OnDeviceAIError.BackendUnavailable)?.reason
                    ?: UnavailableReason.BACKEND_NOT_LINKED,
                detail = resolution.error.message ?: "No backend selected for this frame",
            )
            BackendResolution.FallbackOriginal -> unsupported(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "No backend selected for this frame",
            )
        }
    }

    /**
     * 提交单帧进行异步超分处理。
     *
     * @param frame 输入帧缓冲区。返回 `false` 时该帧仍完全归调用方所有；返回 `true` 时内部已通过 `acquire()` 持有独立租约。
     * @param preference 后端选择偏好，默认为 [BackendPreference.Auto]。
     * @param timeoutMs 超时毫秒数，超时后将以 `fellBack = true` 回调 `null` 输出并丢弃后续迟到结果。
     * @param generation 调用方单调递增的代次标识；切换参数或重置时递增可自动丢弃旧代次回调。
     * @param callback 处理完成或超时回调。
     * @return 若成功被选中后端接纳则返回 `true`，否则返回 `false`。
     */
    fun submit(
        frame: FrameBuffer,
        preference: BackendPreference = BackendPreference.Auto,
        timeoutMs: Long,
        generation: Long,
        callback: (FrameSRResult) -> Unit,
    ): Boolean {
        val selectedState = updateState { current ->
            val latest = current.latestGeneration
            if (current.closing || (latest != null && generation < latest)) {
                Transition(current, null)
            } else {
                val next = if (latest == generation) current else current.copy(latestGeneration = generation)
                Transition(next, next)
            }
        } ?: return false
        val selected = BackendResolver.resolve(selectedState.infos, preference, defaultBackendId)
            as? BackendResolution.Selected ?: return false
        val backend = backendMap[selected.backend.backendId] ?: return false
        val sdkLease = frame.acquire()
        val request = Request(generation, backend.backendId, backend, callback)

        val registered = updateState { current ->
            val latest = current.latestGeneration
            if (current.closing || (latest != null && generation < latest)) {
                Transition(current, false)
            } else {
                Transition(
                    current.copy(
                        latestGeneration = generation,
                        inFlight = current.inFlight + (request to RequestState()),
                        submitHandoffs = current.submitHandoffs + 1,
                    ),
                    true,
                )
            }
        }
        if (!registered) {
            sdkLease.release()
            return false
        }

        try {
            val accepted = try {
                backend.submit(sdkLease) { output -> complete(request, output) }
            } catch (error: Throwable) {
                removeRequest(request)
                sdkLease.release()
                throw error
            }
            if (!accepted) {
                removeRequest(request)
                sdkLease.release()
                return false
            }

            val timeoutJob = scope.launch {
                delay(timeoutMs.coerceAtLeast(0L))
                onTimeout(request)
            }
            request.timeoutJob = timeoutJob
            if (request !in state.value.inFlight) timeoutJob.cancel()
            return true
        } finally {
            updateState { current ->
                Transition(current.copy(submitHandoffs = current.submitHandoffs - 1), Unit)
            }
        }
    }

    /** 关闭客户端，等待所有在途 `submit` 交接与处理完成后释放全部后端；可重复安全调用。 */
    override suspend fun close() = closeMutex.withLock {
        if (state.value.closed) return@withLock
        updateState { current -> Transition(current.copy(closing = true), Unit) }
        state.first { it.submitHandoffs == 0 }
        var firstError: Throwable? = null
        for (backend in orderedBackends) {
            if (backend.backendId in closedBackends) continue
            try {
                backend.close()
                closedBackends += backend.backendId
                clearBackendRequests(backend)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                clearBackendRequests(backend)
                if (firstError == null) firstError = error
            }
        }
        scope.cancel()
        if (firstError == null) {
            updateState { current -> Transition(current.copy(closed = true), Unit) }
        } else {
            throw firstError
        }
    }

    private suspend fun ensureOpen() {
        if (state.value.closing) throw OnDeviceAIError.Closed()
    }

    private fun onTimeout(request: Request) {
        val shouldDeliver = updateState { current ->
            val requestState = current.inFlight[request]
                ?: return@updateState Transition(current, false)
            if (requestState.delivery != DeliveryState.PENDING) {
                return@updateState Transition(current, false)
            }
            val currentGeneration = !current.closing && current.latestGeneration == request.generation
            val nextState = current.copy(
                inFlight = current.inFlight + (
                    request to RequestState(if (currentGeneration) DeliveryState.TIMED_OUT else DeliveryState.DROPPED)
                    ),
            )
            Transition(nextState, currentGeneration)
        }
        if (shouldDeliver) deliver(request.callback, FrameSRResult(null, null, fellBack = true))
    }

    private fun complete(request: Request, output: FrameBuffer?) {
        val action = updateState { current ->
            val requestState = current.inFlight[request]
                ?: return@updateState Transition(current, CompletionAction(releaseOutput = output))
            val shouldDeliver = requestState.delivery == DeliveryState.PENDING &&
                !current.closing && current.latestGeneration == request.generation
            val result = if (shouldDeliver) {
                if (output == null) FrameSRResult(null, null, fellBack = true)
                else FrameSRResult(output, request.backendId, fellBack = false)
            } else {
                null
            }
            Transition(
                current.copy(inFlight = current.inFlight - request),
                CompletionAction(result, if (shouldDeliver) null else output),
            )
        }
        request.timeoutJob?.cancel()
        action.releaseOutput?.release()
        action.result?.let { deliver(request.callback, it) }
    }

    private fun removeRequest(request: Request) {
        updateState { current ->
            Transition(current.copy(inFlight = current.inFlight - request), Unit)
        }
    }

    private fun clearBackendRequests(backend: FrameSRBackend) {
        val removed = updateState { current ->
            val remaining = current.inFlight.filterKeys { it.backend !== backend }
            if (remaining.size == current.inFlight.size) {
                Transition(current, emptyList())
            } else {
                val drained = current.inFlight.keys.filter { it.backend === backend }
                Transition(current.copy(inFlight = remaining), drained)
            }
        }
        removed.forEach { it.timeoutJob?.cancel() }
    }

    private fun deliver(callback: (FrameSRResult) -> Unit, result: FrameSRResult) {
        callback(result)
    }

    private fun <T> updateState(transform: (ClientState) -> Transition<T>): T {
        while (true) {
            val current = state.value
            val transition = transform(current)
            if (transition.state == current || state.compareAndSet(current, transition.state)) {
                return transition.result
            }
        }
    }

    private fun unsupported(reason: UnavailableReason, detail: String): FrameSupport.Unsupported =
        FrameSupport.Unsupported(reason, detail.ifBlank { "Frame is not supported" })
}
