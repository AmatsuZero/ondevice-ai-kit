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
import io.ondeviceai.kmp.speech.SpeechAsrRequest
import io.ondeviceai.kmp.speech.SpeechAsrResult
import io.ondeviceai.kmp.speech.SpeechCapability
import io.ondeviceai.kmp.speech.SpeechClient
import io.ondeviceai.kmp.speech.SpeechTtsRequest
import io.ondeviceai.kmp.speech.SpeechTtsResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class SpeechPhase { IDLE, RUNNING, FINISHING, CANCELLING, SUCCEEDED, FAILED, CANCELLED }

data class SpeechBackendState(
    val backends: List<CapabilityBackendInfo> = emptyList(),
    val refreshing: Boolean = false,
    val failure: DemoFailure? = null,
)

data class SpeechState(
    val phase: SpeechPhase = SpeechPhase.IDLE,
    val tts: SpeechBackendState = SpeechBackendState(),
    val asr: SpeechBackendState = SpeechBackendState(),
    val ttsPreference: BackendPreference = BackendPreference.Auto,
    val asrPreference: BackendPreference = BackendPreference.Auto,
    val audioReference: String? = null,
    val audioDisplayName: String? = null,
    val ttsResult: SpeechTtsResult? = null,
    val asrResult: SpeechAsrResult? = null,
    val failure: DemoFailure? = null,
    val closed: Boolean = false,
    val canFinishInput: Boolean = false,
) {
    val controlsEnabled: Boolean
        get() = !closed && phase != SpeechPhase.RUNNING && phase != SpeechPhase.FINISHING && phase != SpeechPhase.CANCELLING
}

interface SpeechDemoActions {
    fun selectAudioFile()
    fun clearAudioFile()
    fun openSpeechSettings()
    fun leavePage() {}
    /** Optional permission gate invoked before starting microphone ASR. */
    fun ensureMicrophonePermission(onResult: (Boolean) -> Unit) = onResult(true)
    /** Optional speech recognition permission gate (e.g., iOS SFSpeechRecognizer). */
    fun ensureSpeechPermission(onResult: (Boolean) -> Unit) = onResult(true)
}

/** Directly drives [SpeechClient]; hosts supply optional permission gates via [SpeechDemoActions]. */
class SpeechViewModel(
    val client: SpeechClient,
    private val resolveAudioPath: (String) -> String?,
    val supportsFileInput: Boolean = true,
    val supportsMicrophoneInput: Boolean = true,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val workDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    var onTerminal: DemoTerminalObserver? = null
    var state by mutableStateOf(SpeechState())
        private set

    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private var currentCapability = DemoCapabilityId.TTS
    private var generation = 0L
    private var activeJob: Job? = null
    private var finishJob: Job? = null
    private var microphoneActive = false
    private val queryGenerations = mutableMapOf<SpeechCapability, Long>()
    private val queryJobs = mutableMapOf<SpeechCapability, Job>()

    fun refreshBackends(capability: SpeechCapability) {
        if (state.closed) return
        val ticket = (queryGenerations[capability] ?: 0L) + 1L
        queryGenerations[capability] = ticket
        queryJobs.remove(capability)?.cancel()
        updateBackends(capability, backends(capability).copy(refreshing = true, failure = null))
        queryJobs[capability] = scope.launch {
            try {
                val list = withContext(workDispatcher) { client.listBackends(capability) }
                if (!state.closed && queryGenerations[capability] == ticket) {
                    updateBackends(capability, SpeechBackendState(backends = list))
                }
            } catch (_: CancellationException) {
                if (!state.closed && queryGenerations[capability] == ticket) {
                    updateBackends(capability, backends(capability).copy(refreshing = false))
                }
            } catch (error: Throwable) {
                if (!state.closed && queryGenerations[capability] == ticket) {
                    updateBackends(
                        capability,
                        backends(capability).copy(refreshing = false, failure = DemoFailure.fromThrowable(error)),
                    )
                }
            } finally {
                if (queryGenerations[capability] == ticket) queryJobs.remove(capability)
            }
        }
    }

    fun selectBackend(capability: SpeechCapability, preference: BackendPreference) {
        if (state.closed) return
        val prev = if (capability == SpeechCapability.TTS) state.ttsPreference else state.asrPreference
        if (prev == preference) return
        invalidateRequest()
        state = if (capability == SpeechCapability.TTS) state.copy(ttsPreference = preference)
        else state.copy(asrPreference = preference)
    }

    fun selectAudio(reference: String?, displayName: String?) {
        if (state.closed) return
        if (reference != state.audioReference) invalidateRequest()
        state = state.copy(audioReference = reference, audioDisplayName = if (reference == null) null else displayName)
    }

    fun inputFailed() {
        if (!state.closed) {
            state = state.copy(
                phase = if (activeJob != null) state.phase else SpeechPhase.FAILED,
                failure = DemoFailure("INVALID_INPUT", "audioImportFailed"),
            )
        }
    }

    fun speak(request: SpeechTtsRequest, preference: BackendPreference = state.ttsPreference) {
        val ticket = begin(microphone = false) ?: return
        currentCapability = DemoCapabilityId.TTS
        activeJob = scope.launch {
            try {
                val result = withContext(workDispatcher) { client.speak(request, preference) }
                terminal(ticket, SpeechPhase.SUCCEEDED, tts = result)
            } catch (_: CancellationException) {
                terminal(ticket, SpeechPhase.CANCELLED)
            } catch (error: Throwable) {
                terminal(ticket, SpeechPhase.FAILED, failure = DemoFailure.fromThrowable(error))
            }
        }
    }

    fun recognize(
        locale: String,
        input: DemoSpeechInput,
        preference: BackendPreference = state.asrPreference,
    ) {
        val audioPath = when (input) {
            DemoSpeechInput.Microphone -> null
            is DemoSpeechInput.AudioFile -> resolveAudioPath(input.reference) ?: run {
                inputFailed()
                return
            }
        }
        val ticket = begin(microphone = input == DemoSpeechInput.Microphone) ?: return
        currentCapability = DemoCapabilityId.ASR
        state = state.copy(canFinishInput = input == DemoSpeechInput.Microphone)
        activeJob = scope.launch {
            try {
                val result = withContext(workDispatcher) {
                    client.recognize(SpeechAsrRequest(locale = locale, audioPath = audioPath), preference)
                }
                terminal(ticket, SpeechPhase.SUCCEEDED, asr = result)
            } catch (_: CancellationException) {
                terminal(ticket, SpeechPhase.CANCELLED)
            } catch (error: Throwable) {
                terminal(ticket, SpeechPhase.FAILED, failure = DemoFailure.fromThrowable(error))
            }
        }
    }

    fun finishInput() {
        if (activeJob == null || !microphoneActive || state.phase != SpeechPhase.RUNNING) return
        state = state.copy(phase = SpeechPhase.FINISHING, canFinishInput = false)
        finishJob = scope.launch {
            runCatching { withContext(workDispatcher) { client.finishMicrophone() } }
        }
    }

    fun cancel() {
        if (activeJob == null || state.phase == SpeechPhase.CANCELLING) return
        state = state.copy(phase = SpeechPhase.CANCELLING, canFinishInput = false)
        activeJob?.cancel()
    }

    fun invalidateRequest() {
        cancel()
        state = state.copy(ttsResult = null, asrResult = null)
    }

    fun permissionDenied(reason: String = "PERMISSION_DENIED") {
        if (state.closed) return
        cancel()
        state = state.copy(phase = SpeechPhase.FAILED, failure = DemoFailure("BACKEND_UNAVAILABLE", reason))
    }

    fun leavePage() {
        cancel()
        cancelQueries()
        state = state.copy(asrResult = null, ttsResult = null)
    }

    fun background() = leavePage()

    fun close() {
        if (state.closed) return
        val inFlight = activeJob
        val inFlightFinish = finishJob
        val inFlightQueries = queryJobs.values.toList()
        state = state.copy(closed = true, asrResult = null, ttsResult = null, canFinishInput = false)
        cancel()
        cancelQueries()
        scope.launch {
            inFlight?.join()
            inFlightFinish?.join()
            inFlightQueries.forEach { it.join() }
            runCatching { withContext(workDispatcher) { client.close() } }
            activeJob = null
            finishJob = null
            microphoneActive = false
            scope.cancel()
        }
    }

    private fun begin(microphone: Boolean): Long? {
        if (!state.controlsEnabled) {
            state = state.copy(failure = DemoFailure(if (state.closed) "CLOSED" else "BUSY"))
            return null
        }
        microphoneActive = microphone
        state = state.copy(
            phase = SpeechPhase.RUNNING,
            ttsResult = null,
            asrResult = null,
            failure = null,
            canFinishInput = false,
        )
        return ++generation
    }

    private fun terminal(
        ticket: Long,
        phase: SpeechPhase,
        tts: SpeechTtsResult? = null,
        asr: SpeechAsrResult? = null,
        failure: DemoFailure? = null,
    ) {
        if (generation != ticket) return
        val cancelled = state.closed || state.phase == SpeechPhase.CANCELLING
        activeJob = null
        microphoneActive = false
        state = state.copy(
            phase = if (cancelled) SpeechPhase.CANCELLED else phase,
            ttsResult = if (cancelled) null else tts,
            asrResult = if (cancelled) null else asr,
            failure = if (cancelled) null else failure,
            canFinishInput = false,
        )
        onTerminal?.invoke(
            currentCapability,
            when (state.phase) {
                SpeechPhase.SUCCEEDED -> DemoRecordOutcome.COMPLETED
                SpeechPhase.CANCELLED -> DemoRecordOutcome.CANCELLED
                else -> DemoRecordOutcome.FAILED
            },
            "语音任务 · ${state.phase}",
        )
    }

    private fun cancelQueries() {
        SpeechCapability.entries.forEach { cap ->
            queryGenerations[cap] = (queryGenerations[cap] ?: 0L) + 1L
            queryJobs.remove(cap)?.cancel()
            updateBackends(cap, backends(cap).copy(refreshing = false))
        }
    }

    private fun backends(capability: SpeechCapability) =
        if (capability == SpeechCapability.TTS) state.tts else state.asr

    private fun updateBackends(capability: SpeechCapability, value: SpeechBackendState) {
        state = if (capability == SpeechCapability.TTS) state.copy(tts = value) else state.copy(asr = value)
    }
}
