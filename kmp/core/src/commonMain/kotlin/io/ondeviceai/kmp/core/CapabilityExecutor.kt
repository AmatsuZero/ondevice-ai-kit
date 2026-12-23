/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 多后端 KMP 能力门面共用的生命周期、选择与执行协调器。
 *
 * @param P 后端 Provider 类型，需实现 [CapabilityBackendProvider]。
 * @property capabilityName 能力标识名，用于在严格拒绝 [FallbackPolicy.FALLBACK_ORIGINAL] 及错误消息中标识能力。
 * @param backends 注册的后端列表；`backendId` 不可为空白或重复。
 * @property defaultBackendId 可选的默认后端 ID，若指定则必须存在于 [backends] 中。
 * @property exclusive 为 `true` 时同一时刻仅允许一个在途 [execute] 调用，并在 [close] 时等待其排空。
 */
class CapabilityExecutor<P : CapabilityBackendProvider>(
    private val capabilityName: String,
    backends: List<P>,
    private val defaultBackendId: String? = null,
    private val exclusive: Boolean = false,
) {
    /** 注册后端的不可变有序快照。 */
    val orderedBackends: List<P>

    private val backendMap: Map<String, P>
    private val stateMutex = Mutex()
    private val operationMutex = Mutex()
    private val closeMutex = Mutex()
    private val closeCompletedIds = mutableSetOf<String>()
    private var closed = false
    private var busy = false

    init {
        val seen = mutableSetOf<String>()
        for (backend in backends) {
            require(backend.backendId.isNotBlank()) { "backendId must not be blank" }
            require(seen.add(backend.backendId)) { "duplicate $capabilityName backendId: ${backend.backendId}" }
        }
        if (defaultBackendId != null) {
            require(defaultBackendId in seen) { "defaultBackendId is not registered: $defaultBackendId" }
        }
        orderedBackends = backends.toList()
        backendMap = orderedBackends.associateBy { it.backendId }
    }

    /** 按精确 `backendId` 获取已注册后端，未找到时抛出 [OnDeviceAIError.BackendNotRegistered]。 */
    fun backend(id: String): P =
        backendMap[id] ?: throw OnDeviceAIError.BackendNotRegistered(id)

    /** 判断当前执行器是否已进入关闭状态。 */
    suspend fun isClosed(): Boolean = stateMutex.withLock { closed }

    /** 将执行器标记为已关闭（幂等），阻止后续新调用进入；实际后端释放由 [close] 执行。 */
    suspend fun markClosed() {
        stateMutex.withLock {
            closed = true
        }
    }

    /** 若执行器已关闭则抛出 [OnDeviceAIError.Closed]。 */
    suspend fun ensureOpen() {
        stateMutex.withLock {
            if (closed) throw OnDeviceAIError.Closed()
        }
    }

    /** 实时探测并返回所有已注册后端的可用性快照。 */
    suspend fun listBackends(): List<CapabilityBackendInfo> {
        ensureOpen()
        return orderedBackends.map { backend ->
            backend.availability().also { ensureOpen() }
        }
    }

    /** 仅返回当前处于 [CapabilityStatus.AVAILABLE] 状态的后端快照。 */
    suspend fun availableBackends(): List<CapabilityBackendInfo> =
        listBackends().filter { it.available }

    /** 判断指定 [preference] 下是否存在可用后端。 */
    suspend fun isAvailable(preference: BackendPreference = BackendPreference.Auto): Boolean =
        BackendResolver.isAvailable(listBackends(), preference, defaultBackendId)

    /**
     * 按 [preference] 严格解析目标后端并执行 [block]。
     * [FallbackPolicy.FALLBACK_ORIGINAL] 不会被静默放行，而是抛出
     * [OnDeviceAIError.BackendUnavailable]`(capabilityName, UnavailableReason.UNSUPPORTED_DEVICE)`。
     * 当 [exclusive] 为 `true` 时，并发调用将抛出 [OnDeviceAIError.Busy]，且取消后仍保证重置忙碌状态。
     */
    suspend fun <R> execute(
        preference: BackendPreference,
        block: suspend (provider: P, selected: BackendResolution.Selected) -> R,
    ): R {
        if (!exclusive) {
            return executeInternal(preference, block)
        }
        stateMutex.withLock {
            if (closed) throw OnDeviceAIError.Closed()
            if (busy) throw OnDeviceAIError.Busy()
            busy = true
        }
        return try {
            operationMutex.withLock {
                executeInternal(preference, block)
            }
        } finally {
            withContext(NonCancellable) {
                stateMutex.withLock { busy = false }
            }
        }
    }

    /**
     * 关闭执行器并依次关闭所有尚未完成关闭的已注册后端；可重复安全调用。
     * 当 [exclusive] 为 `true` 时会等待在途 [execute] 完成排空后再关闭后端。
     * 关闭过程在 [NonCancellable] 上下文中执行，避免取消导致后续后端清理中断；若在等待排空或某个后端关闭期间取消，
     * 未完成关闭的后端不会丢失，后续再次调用 [close] 会继续关闭它们，且 [CancellationException] 不会被吞入首个错误。
     * 即使部分后端关闭抛出非取消异常，仍会继续尝试关闭剩余后端，并最终重新抛出首个异常。
     */
    suspend fun close() {
        markClosed()
        var firstError: Throwable? = null
        var cancellation: CancellationException? = null
        closeMutex.withLock {
            val pending = stateMutex.withLock {
                orderedBackends.filterNot { it.backendId in closeCompletedIds }
            }
            if (pending.isEmpty()) return
            val closePending: suspend () -> Unit = {
                withContext(NonCancellable) {
                    for (backend in pending) {
                        try {
                            backend.close()
                            stateMutex.withLock { closeCompletedIds.add(backend.backendId) }
                        } catch (error: CancellationException) {
                            if (cancellation == null) cancellation = error
                        } catch (error: Throwable) {
                            stateMutex.withLock { closeCompletedIds.add(backend.backendId) }
                            if (firstError == null) firstError = error
                        }
                    }
                }
            }
            if (exclusive) {
                operationMutex.withLock { closePending() }
            } else {
                closePending()
            }
        }
        cancellation?.let { throw it }
        currentCoroutineContext().ensureActive()
        firstError?.let { throw it }
    }

    private suspend fun <R> executeInternal(
        preference: BackendPreference,
        block: suspend (provider: P, selected: BackendResolution.Selected) -> R,
    ): R {
        ensureOpen()
        val infos = orderedBackends.map { backend ->
            backend.availability().also { ensureOpen() }
        }
        val selected = when (val resolution = BackendResolver.resolve(infos, preference, defaultBackendId)) {
            is BackendResolution.Selected -> resolution
            is BackendResolution.Rejected -> throw resolution.error
            BackendResolution.FallbackOriginal -> throw OnDeviceAIError.BackendUnavailable(
                backendId = capabilityName,
                reason = UnavailableReason.UNSUPPORTED_DEVICE,
            )
        }
        return block(backend(selected.backend.backendId), selected)
    }
}
