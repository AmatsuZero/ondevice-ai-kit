/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.voiceeffects.VoiceEffectsClient
import io.ondeviceai.kmp.voiceeffects.VoiceEffectsOutputLease
import io.ondeviceai.kmp.voiceeffects.VoiceEffectsPreset
import io.ondeviceai.kmp.voiceeffects.VoiceEffectsRequest
import io.ondeviceai.kmp.voiceeffects.VoiceEffectsResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class VoiceEffectsPhase { IDLE, RUNNING, CANCELLING, SUCCEEDED, FAILED, CANCELLED }

enum class DemoVoiceEffect(val label: String, val preset: VoiceEffectsPreset) {
    ORIGINAL("原声", VoiceEffectsPreset.ORIGINAL),
    HIGH("升调", VoiceEffectsPreset.HIGH),
    LOW("降调", VoiceEffectsPreset.LOW),
}

data class VoiceEffectsState(
    val phase: VoiceEffectsPhase = VoiceEffectsPhase.IDLE,
    val inputReference: String? = null,
    val inputName: String? = null,
    val effect: DemoVoiceEffect = DemoVoiceEffect.ORIGINAL,
    val exampleReference: String? = null,
    val output: VoiceEffectsResult? = null,
    val importing: Boolean = false,
    val recording: Boolean = false,
    val mediaBusy: Boolean = false,
    val failure: DemoFailure? = null,
    val releaseFailure: DemoFailure? = null,
    val pendingReleases: Int = 0,
    val closed: Boolean = false,
) {
    val controlsEnabled: Boolean
        get() = !closed && !importing && !recording && !mediaBusy &&
            phase != VoiceEffectsPhase.RUNNING && phase != VoiceEffectsPhase.CANCELLING
}

interface VoiceEffectsDemoActions {
    fun useExample()
    fun selectAudioFile()
    fun startRecording()
    fun stopRecording()
    fun playOriginal()
    fun playResult(reference: String)
    fun stopPlayback()
    fun exportAudio(reference: String)
    fun leavePage()
    fun clearVoiceInput()
    fun readVoiceWave(reference: String, reply: VoiceWaveReply)
    fun playVoiceAt(reference: String, fraction: Float)
    fun playbackFraction(reference: String): Float
}

interface VoiceWaveReply { fun ready(wave: VoiceWaveform?) }

/**
 * Directly drives [VoiceEffectsClient] presets ([VoiceEffectsPreset.ORIGINAL]/[HIGH]/[LOW]).
 * Legacy OpenVoice V2 callback adapters have been retired; raw assets under `demo/openvoice/` stay intact.
 */
class VoiceEffectsViewModel(
    val client: VoiceEffectsClient,
    private val resolveInputPath: (String) -> String?,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val workDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    var onTerminal: DemoTerminalObserver? = null
    var state by mutableStateOf(VoiceEffectsState())
        private set

    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private var generation = 0L
    private var activeJob: Job? = null
    private val leases = mutableMapOf<String, VoiceEffectsOutputLease>()
    private val retired = mutableSetOf<String>()
    private val releasing = mutableSetOf<String>()
    private val releaseJobs = mutableMapOf<String, Job>()
    private val holds = mutableMapOf<String, Int>()
    private var finalized = false

    fun outputPath(reference: String): String? = leases[reference]?.outputPath

    fun setExample(reference: String) {
        if (state.closed) return
        state = state.copy(exampleReference = reference)
        if (state.inputReference == null) useExample()
    }

    fun useExample() {
        if (state.controlsEnabled) selectInput(state.exampleReference, "内置普通话示例")
    }

    fun selectInput(reference: String?, name: String?) {
        if (state.closed || reference == null) return
        if (reference != state.inputReference) {
            cancel()
            clearOutput()
        }
        state = state.copy(
            inputReference = reference,
            inputName = name,
            failure = null,
            phase = if (activeJob != null || state.output != null) state.phase else VoiceEffectsPhase.IDLE,
        )
    }

    fun clearInput() {
        if (state.closed) return
        cancel()
        clearOutput()
        state = state.copy(
            inputReference = null,
            inputName = null,
            failure = null,
            phase = if (activeJob != null) VoiceEffectsPhase.CANCELLING else VoiceEffectsPhase.IDLE,
        )
    }

    fun selectEffect(effect: DemoVoiceEffect) {
        if (!state.controlsEnabled || effect == state.effect) return
        clearOutput()
        state = state.copy(effect = effect, phase = VoiceEffectsPhase.IDLE, failure = null)
    }

    fun setImporting(value: Boolean) {
        if (!state.closed) state = state.copy(importing = value)
    }

    fun setRecording(value: Boolean) {
        if (!state.closed) state = state.copy(recording = value)
    }

    fun setMediaBusy(value: Boolean) {
        if (!state.closed) state = state.copy(mediaBusy = value)
    }

    fun inputFailed(reason: String = "audioImportFailed") {
        if (!state.closed) {
            state = state.copy(
                phase = if (activeJob != null) state.phase else VoiceEffectsPhase.FAILED,
                failure = DemoFailure("INVALID_INPUT", reason),
            )
        }
    }

    fun process(preference: BackendPreference = BackendPreference.Auto) {
        if (!state.controlsEnabled || activeJob != null) return
        val inputRef = state.inputReference ?: run { inputFailed(); return }
        val inputPath = resolveInputPath(inputRef) ?: run { inputFailed(); return }
        clearOutput()
        val ticket = ++generation
        val request = VoiceEffectsRequest(inputPath = inputPath, preset = state.effect.preset)
        state = state.copy(phase = VoiceEffectsPhase.RUNNING, failure = null)
        activeJob = scope.launch {
            try {
                val result = withContext(workDispatcher) { client.process(request, preference) }
                val id = result.output.outputId
                leases[id] = result.output
                if (ticket != generation || state.closed || state.phase == VoiceEffectsPhase.CANCELLING) {
                    retire(id)
                    terminal(ticket, VoiceEffectsPhase.CANCELLED)
                } else {
                    terminal(ticket, VoiceEffectsPhase.SUCCEEDED, output = result)
                }
            } catch (_: CancellationException) {
                terminal(ticket, VoiceEffectsPhase.CANCELLED)
            } catch (error: Throwable) {
                terminal(ticket, VoiceEffectsPhase.FAILED, failure = DemoFailure.fromThrowable(error))
            }
        }
    }

    fun cancel() {
        if (activeJob == null) return
        state = state.copy(phase = VoiceEffectsPhase.CANCELLING)
        activeJob?.cancel()
    }

    fun clearOutput() {
        val id = state.output?.output?.outputId ?: return
        state = state.copy(output = null, phase = VoiceEffectsPhase.IDLE)
        retire(id)
    }

    fun holdOutput(reference: String): Boolean {
        if (state.output?.output?.outputId != reference || reference in releasing || state.closed) return false
        holds[reference] = (holds[reference] ?: 0) + 1
        return true
    }

    fun endOutputUse(reference: String) {
        val count = holds[reference] ?: return
        if (count > 1) holds[reference] = count - 1 else holds.remove(reference)
        if (reference in retired) release(reference)
        if (state.closed) finalizeCloseIfReady()
    }

    fun retryReleases() {
        retired.toList().forEach(::release)
    }

    fun leavePage() {
        cancel()
        clearOutput()
    }

    fun close() {
        if (state.closed) return
        leavePage()
        state = state.copy(closed = true)
        finalizeCloseIfReady()
    }

    private fun finalizeCloseIfReady() {
        if (finalized || holds.isNotEmpty()) return
        finalized = true
        val inFlight = activeJob
        val pendingReleases = releaseJobs.values.toList()
        scope.launch {
            inFlight?.join()
            pendingReleases.forEach { it.join() }
            runCatching { withContext(workDispatcher) { client.close() } }
            activeJob = null
            scope.cancel()
        }
    }

    private fun terminal(
        ticket: Long,
        phase: VoiceEffectsPhase,
        output: VoiceEffectsResult? = null,
        failure: DemoFailure? = null,
    ) {
        if (ticket != generation) return
        val cancelled = state.closed || state.phase == VoiceEffectsPhase.CANCELLING
        activeJob = null
        state = state.copy(
            phase = if (cancelled) VoiceEffectsPhase.CANCELLED else phase,
            output = if (cancelled) null else output,
            failure = if (cancelled) null else failure,
        )
        onTerminal?.invoke(
            DemoCapabilityId.VOICE_EFFECTS,
            when (state.phase) {
                VoiceEffectsPhase.SUCCEEDED -> DemoRecordOutcome.COMPLETED
                VoiceEffectsPhase.CANCELLED -> DemoRecordOutcome.CANCELLED
                else -> DemoRecordOutcome.FAILED
            },
            "音频转换 · ${state.phase}",
        )
    }

    private fun retire(id: String) {
        retired += id
        release(id)
    }

    private fun release(id: String) {
        val lease = leases[id] ?: run {
            retired -= id
            state = state.copy(pendingReleases = retired.size)
            return
        }
        state = state.copy(pendingReleases = retired.size)
        if ((holds[id] ?: 0) > 0 || !releasing.add(id)) return
        val job = scope.launch {
            try {
                withContext(workDispatcher) { lease.release() }
                leases -= id
                retired -= id
                releasing -= id
                state = state.copy(
                    pendingReleases = retired.size,
                    releaseFailure = if (retired.isEmpty()) null else state.releaseFailure,
                )
            } catch (error: Throwable) {
                releasing -= id
                state = state.copy(releaseFailure = DemoFailure.fromThrowable(error))
            } finally {
                releaseJobs.remove(id)
            }
        }
        releaseJobs[id] = job
    }
}
