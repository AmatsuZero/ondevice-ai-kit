/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.video.VideoAudioPolicy
import io.ondeviceai.kmp.video.VideoBackendDescriptor
import io.ondeviceai.kmp.video.VideoOutputLease
import io.ondeviceai.kmp.video.VideoProcessingProgress
import io.ondeviceai.kmp.video.VideoSuperResolutionClient
import io.ondeviceai.kmp.video.VideoSuperResolutionRequest
import io.ondeviceai.kmp.video.VideoSuperResolutionResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class VideoPhase { IDLE, RUNNING, CANCELLING, SUCCEEDED, FAILED, CANCELLED }

data class VideoState(
    val phase: VideoPhase = VideoPhase.IDLE,
    val descriptors: List<VideoBackendDescriptor> = emptyList(),
    val defaultAvailable: Boolean = false,
    val vendorAvailable: Boolean = false,
    val refreshing: Boolean = false,
    val importing: Boolean = false,
    val queryFailure: DemoFailure? = null,
    val preference: BackendPreference = BackendPreference.Auto,
    val scaleFactor: Int = 2,
    val audioPolicy: VideoAudioPolicy = VideoAudioPolicy.PRESERVE,
    val inputReference: String? = null,
    val inputDisplayName: String? = null,
    val progress: VideoProcessingProgress? = null,
    val output: VideoSuperResolutionResult? = null,
    val failure: DemoFailure? = null,
    val releaseFailure: DemoFailure? = null,
    val pendingReleases: Int = 0,
    val closed: Boolean = false,
) {
    val controlsEnabled: Boolean
        get() = !closed && !importing && phase != VideoPhase.RUNNING && phase != VideoPhase.CANCELLING
}

interface VideoModelSetupDemoActions {
    val canImportVideoModel: Boolean
    val videoProfileDescription: String
    fun importVideoModel()
}

interface VideoDemoActions {
    fun selectVideoFile()
    fun clearVideoFile()
    fun openVideo(reference: String)
    fun shareVideo(reference: String)
    fun leavePage() {}
}

/** Directly drives [VideoSuperResolutionClient] with explicit [OutputLease] tracking. */
class VideoViewModel(
    val client: VideoSuperResolutionClient,
    private val resolveInputPath: (String) -> String?,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val workDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    var onTerminal: DemoTerminalObserver? = null
    var state by mutableStateOf(VideoState())
        private set

    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private var generation = 0L
    private var activeJob: Job? = null
    private var queryGeneration = 0L
    private var queryJob: Job? = null
    private val leases = mutableMapOf<String, VideoOutputLease>()
    private val retired = mutableSetOf<String>()
    private val releasing = mutableSetOf<String>()
    private val releaseJobs = mutableMapOf<String, Job>()
    private var userCustomizedScale = false

    fun outputPath(reference: String): String? = leases[reference]?.outputPath

    fun refreshBackends() {
        if (state.closed) return
        val ticket = ++queryGeneration
        queryJob?.cancel()
        state = state.copy(refreshing = true, queryFailure = null)
        queryJob = scope.launch {
            try {
                val descriptors = withContext(workDispatcher) { client.listBackendDescriptors() }
                val defaultAvail = withContext(workDispatcher) { client.isAvailable(BackendPreference.Auto) }
                val vendorAvail = withContext(workDispatcher) {
                    client.isAvailable(BackendPreference.ByKind(CapabilityProviderKind.VENDOR))
                }
                if (state.closed || ticket != queryGeneration) return@launch
                val nextScale = if (!userCustomizedScale && state.preference == BackendPreference.Auto) {
                    recommendedScale(state.preference, descriptors, state.scaleFactor)
                } else {
                    state.scaleFactor
                }
                state = state.copy(
                    descriptors = descriptors,
                    defaultAvailable = defaultAvail,
                    vendorAvailable = vendorAvail,
                    scaleFactor = nextScale,
                    refreshing = false,
                    queryFailure = null,
                )
            } catch (_: CancellationException) {
                if (!state.closed && ticket == queryGeneration) {
                    state = state.copy(refreshing = false)
                }
            } catch (error: Throwable) {
                if (!state.closed && ticket == queryGeneration) {
                    state = state.copy(refreshing = false, queryFailure = DemoFailure.fromThrowable(error))
                }
            } finally {
                if (ticket == queryGeneration) queryJob = null
            }
        }
    }

    fun selectPreference(preference: BackendPreference) {
        if (state.closed || preference == state.preference) return
        cancel()
        clearOutput()
        userCustomizedScale = false
        state = state.copy(
            preference = preference,
            scaleFactor = recommendedScale(preference, state.descriptors, state.scaleFactor),
        )
    }

    fun selectScaleFactor(scaleFactor: Int) {
        if (state.closed || scaleFactor < 2 || scaleFactor == state.scaleFactor) return
        cancel()
        clearOutput()
        userCustomizedScale = true
        state = state.copy(scaleFactor = scaleFactor)
    }

    fun selectAudioPolicy(policy: VideoAudioPolicy) {
        if (state.closed || policy == state.audioPolicy) return
        cancel()
        clearOutput()
        state = state.copy(audioPolicy = policy)
    }

    fun selectVideo(reference: String?, displayName: String?) {
        if (state.closed) return
        if (reference != state.inputReference) {
            cancel()
            clearOutput()
        }
        state = state.copy(inputReference = reference, inputDisplayName = if (reference == null) null else displayName)
    }

    fun setImporting(importing: Boolean) {
        if (!state.closed) state = state.copy(importing = importing)
    }

    fun inputFailed() {
        if (!state.closed) {
            state = state.copy(
                phase = if (activeJob != null) state.phase else VideoPhase.FAILED,
                failure = DemoFailure("INVALID_INPUT", "videoImportFailed"),
            )
        }
    }

    fun process() {
        if (!state.controlsEnabled) {
            state = state.copy(failure = DemoFailure(if (state.closed) "CLOSED" else "BUSY"))
            return
        }
        val inputRef = state.inputReference ?: run { inputFailed(); return }
        val inputPath = resolveInputPath(inputRef) ?: run { inputFailed(); return }
        clearOutput()
        val ticket = ++generation
        val request = VideoSuperResolutionRequest(
            inputPath = inputPath,
            scaleFactor = state.scaleFactor,
            audioPolicy = state.audioPolicy,
        )
        val preference = state.preference
        state = state.copy(phase = VideoPhase.RUNNING, progress = null, failure = null)
        activeJob = scope.launch {
            try {
                val result = withContext(workDispatcher) {
                    client.process(request, preference) { progress ->
                        scope.launch {
                            if (ticket == generation && state.phase == VideoPhase.RUNNING && !state.closed &&
                                progress.completedFrames >= (state.progress?.completedFrames ?: -1)
                            ) {
                                state = state.copy(progress = progress)
                            }
                        }
                    }
                }
                val outputPath = result.output.outputPath
                leases[outputPath] = result.output
                if (ticket != generation || state.closed || state.phase == VideoPhase.CANCELLING) {
                    retire(outputPath)
                    terminal(ticket, VideoPhase.CANCELLED)
                } else {
                    terminal(ticket, VideoPhase.SUCCEEDED, output = result)
                }
            } catch (_: CancellationException) {
                terminal(ticket, VideoPhase.CANCELLED)
            } catch (error: Throwable) {
                terminal(ticket, VideoPhase.FAILED, failure = DemoFailure.fromThrowable(error))
            }
        }
    }

    fun cancel() {
        if (activeJob == null || state.phase == VideoPhase.CANCELLING) return
        state = state.copy(phase = VideoPhase.CANCELLING)
        activeJob?.cancel()
    }

    fun clearOutput() {
        val path = state.output?.output?.outputPath ?: return
        state = state.copy(output = null)
        retire(path)
    }

    fun retryReleases() {
        retired.toList().forEach(::release)
    }

    fun leavePage() {
        cancel()
        cancelQuery()
        clearOutput()
    }

    fun background() = leavePage()

    fun close() {
        if (state.closed) return
        val inFlight = activeJob
        val inFlightQuery = queryJob
        cancel()
        cancelQuery()
        clearOutput()
        val pendingReleases = releaseJobs.values.toList()
        state = state.copy(closed = true)
        scope.launch {
            inFlight?.join()
            inFlightQuery?.join()
            pendingReleases.forEach { it.join() }
            runCatching { withContext(workDispatcher) { client.close() } }
            activeJob = null
            scope.cancel()
        }
    }

    private fun terminal(
        ticket: Long,
        phase: VideoPhase,
        output: VideoSuperResolutionResult? = null,
        failure: DemoFailure? = null,
    ) {
        if (generation != ticket) return
        val cancelled = state.closed || state.phase == VideoPhase.CANCELLING
        activeJob = null
        state = state.copy(
            phase = if (cancelled) VideoPhase.CANCELLED else phase,
            output = if (cancelled) null else output,
            failure = if (cancelled) null else failure,
        )
        onTerminal?.invoke(
            DemoCapabilityId.FILE_SUPER_RESOLUTION,
            when (state.phase) {
                VideoPhase.SUCCEEDED -> DemoRecordOutcome.COMPLETED
                VideoPhase.CANCELLED -> DemoRecordOutcome.CANCELLED
                else -> DemoRecordOutcome.FAILED
            },
            "视频处理 · ${state.phase}",
        )
    }

    private fun cancelQuery() {
        queryGeneration++
        queryJob?.cancel()
        queryJob = null
        state = state.copy(refreshing = false)
    }

    private fun retire(path: String) {
        retired += path
        release(path)
    }

    private fun release(path: String) {
        val lease = leases[path] ?: run {
            retired -= path
            state = state.copy(pendingReleases = retired.size)
            return
        }
        if (!releasing.add(path)) return
        state = state.copy(pendingReleases = retired.size)
        val job = scope.launch {
            try {
                withContext(workDispatcher) { lease.release() }
                leases -= path
                retired -= path
                releasing -= path
                state = state.copy(
                    pendingReleases = retired.size,
                    releaseFailure = if (retired.isEmpty()) null else state.releaseFailure,
                )
            } catch (error: Throwable) {
                releasing -= path
                state = state.copy(
                    pendingReleases = retired.size,
                    releaseFailure = DemoFailure.fromThrowable(error),
                )
            } finally {
                releaseJobs.remove(path)
            }
        }
        releaseJobs[path] = job
    }

    private fun recommendedScale(
        preference: BackendPreference,
        descriptors: List<VideoBackendDescriptor>,
        fallback: Int,
    ): Int = when (preference) {
        is BackendPreference.ByKind -> {
            descriptors.firstOrNull { it.info.kind == preference.kind }?.supportedScaleFactors?.firstOrNull()
                ?: when (preference.kind) {
                    CapabilityProviderKind.SHADER -> 2
                    CapabilityProviderKind.SYSTEM, CapabilityProviderKind.MODEL, CapabilityProviderKind.VENDOR -> 4
                }
        }
        is BackendPreference.Explicit -> {
            descriptors.firstOrNull {
                it.info.backendId.equals(preference.id, ignoreCase = true) ||
                    it.info.engineFamily.equals(preference.id, ignoreCase = true)
            }?.supportedScaleFactors?.firstOrNull()
                ?: if (preference.id.contains("cunny", ignoreCase = true)) 2 else fallback
        }
        BackendPreference.Auto, is BackendPreference.Priority -> {
            descriptors.firstOrNull { it.info.status == CapabilityStatus.AVAILABLE }
                ?.supportedScaleFactors?.firstOrNull()
                ?: fallback
        }
    }
}
