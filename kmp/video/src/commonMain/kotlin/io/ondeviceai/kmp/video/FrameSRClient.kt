package io.ondeviceai.kmp.video

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.BackendResolution
import io.ondeviceai.kmp.core.BackendResolver
import io.ondeviceai.kmp.core.CapabilityBackendInfo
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

/** KMP facade for asynchronous per-frame super-resolution backends. */
class FrameSRClient(
    backends: List<FrameSRBackend>,
    private val defaultBackendId: String? = null,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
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

    suspend fun listBackends(): List<CapabilityBackendInfo> = refreshMutex.withLock {
        ensureOpen()
        val infos = orderedBackends.map { it.availability() }
        ensureOpen()
        updateState { current ->
            Transition(current.copy(infos = infos.toList()), Unit)
        }
        infos
    }

    suspend fun isAvailable(
        preference: BackendPreference = BackendPreference.Auto,
    ): Boolean = BackendResolver.isAvailable(listBackends(), preference, defaultBackendId)

    /** Reads the latest availability snapshot; call [listBackends] or [isAvailable] to refresh it. */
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

    /** Returns false when the frame was not accepted and remains wholly caller-owned. */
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

    suspend fun close() = closeMutex.withLock {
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
