/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.face.FaceDetectionClient
import io.ondeviceai.kmp.face.FaceDetectionRequest
import io.ondeviceai.kmp.face.FaceDetectionResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class FaceState(
    val busy: Boolean = false,
    val error: String? = null,
    val result: FaceDetectionResult? = null,
    val cancelled: Boolean = false,
    val streaming: Boolean = false,
    val backends: List<CapabilityBackendInfo> = emptyList(),
) {
    val showProgress: Boolean get() = busy && !streaming
    val canSelectInput: Boolean get() = !busy || streaming
}

/** Directly drives [FaceDetectionClient]; all state mutations occur on [mainDispatcher]. */
class FaceViewModel(
    val client: FaceDetectionClient,
    private val resolveInputPath: (String) -> String?,
    private val onInputFinished: (String) -> Unit = {},
    private val defaultBackendId: String? = null,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val workDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    var onTerminal: DemoTerminalObserver? = null
    var onResult: ((FaceDetectionResult) -> Unit)? = null
    var state by mutableStateOf(FaceState())
        private set

    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private var generation = 0L
    private var activeJob: Job? = null
    private var closed = false

    val isAvailable: Boolean
        get() = !closed && (state.backends.isEmpty() || state.backends.any { it.status == CapabilityStatus.AVAILABLE })

    val backendLabel: String
        get() = state.result?.actualBackendId
            ?: state.backends.firstOrNull { it.status == CapabilityStatus.AVAILABLE }?.backendId
            ?: defaultBackendId
            ?: "未接入"

    fun refreshBackends() {
        if (closed) return
        scope.launch {
            try {
                val list = withContext(workDispatcher) { client.listBackends() }
                if (!closed) state = state.copy(backends = list, error = null)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                if (!closed) state = state.copy(error = error.message ?: "unavailable")
            }
        }
    }

    fun detect(inputId: String, preference: BackendPreference = BackendPreference.Auto) =
        detectInternal(inputId, preference, streaming = false)

    fun detectFrame(inputId: String, preference: BackendPreference = BackendPreference.Auto) =
        detectInternal(inputId, preference, streaming = true)

    private fun detectInternal(inputId: String, preference: BackendPreference, streaming: Boolean) {
        if (closed) {
            onInputFinished(inputId)
            return
        }
        val previous = if (streaming) state.result else null
        cancel()
        val path = resolveInputPath(inputId)
        if (path == null) {
            onInputFinished(inputId)
            state = FaceState(error = "invalidInput", result = previous, streaming = streaming, backends = state.backends)
            if (!streaming) terminal(DemoRecordOutcome.FAILED)
            return
        }
        val current = ++generation
        state = FaceState(busy = true, result = previous, streaming = streaming, backends = state.backends)
        activeJob = scope.launch {
            try {
                val result = withContext(workDispatcher) {
                    client.detect(FaceDetectionRequest(path), preference)
                }
                if (current == generation && !closed) {
                    state = FaceState(result = result, streaming = streaming, backends = state.backends)
                    activeJob = null
                    onResult?.invoke(result)
                    if (!streaming) terminal(DemoRecordOutcome.COMPLETED)
                }
            } catch (_: CancellationException) {
                if (current == generation && !closed) {
                    state = state.copy(busy = false, cancelled = true, streaming = false)
                    activeJob = null
                    if (!streaming) terminal(DemoRecordOutcome.CANCELLED)
                }
            } catch (error: Throwable) {
                if (current == generation && !closed) {
                    val failure = DemoFailure.fromThrowable(error)
                    state = FaceState(
                        error = failure.detail ?: failure.code,
                        result = previous,
                        streaming = streaming,
                        backends = state.backends,
                    )
                    activeJob = null
                    if (!streaming) terminal(DemoRecordOutcome.FAILED)
                }
            } finally {
                onInputFinished(inputId)
            }
        }
    }

    fun cancel() {
        val record = state.busy && !state.streaming
        generation++
        activeJob?.cancel()
        activeJob = null
        state = state.copy(busy = false, error = null, cancelled = true, streaming = false)
        if (record) terminal(DemoRecordOutcome.CANCELLED)
    }

    fun permissionDenied() {
        cancel()
        state = state.copy(error = "permissionDenied")
    }

    fun close() {
        if (closed) return
        closed = true
        cancel()
        scope.launch {
            runCatching { withContext(workDispatcher) { client.close() } }
            scope.cancel()
        }
    }

    private fun terminal(outcome: DemoRecordOutcome) {
        onTerminal?.invoke(DemoCapabilityId.FACE_DETECTION, outcome, "图片人脸检测 · $outcome")
    }
}
