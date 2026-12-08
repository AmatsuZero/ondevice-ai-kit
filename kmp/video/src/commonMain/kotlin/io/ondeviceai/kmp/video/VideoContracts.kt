package io.ondeviceai.kmp.video

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind

enum class VideoAudioPolicy {
    PRESERVE,
    DISCARD,
}

data class VideoSuperResolutionRequest(
    val inputPath: String,
    val scaleFactor: Int = 4,
    val audioPolicy: VideoAudioPolicy = VideoAudioPolicy.PRESERVE,
) {
    init {
        require(inputPath.isNotBlank()) { "inputPath must not be blank" }
        require(scaleFactor >= 2) { "scaleFactor must be at least 2" }
    }
}

data class VideoBackendDescriptor(
    val info: CapabilityBackendInfo,
    val supportedScaleFactors: List<Int>,
    val supportedAudioPolicies: List<VideoAudioPolicy>,
)

data class VideoProcessingProgress(
    val completedFrames: Int,
    val totalFrames: Int? = null,
) {
    init {
        require(completedFrames >= 0) { "completedFrames must be non-negative" }
        require(totalFrames == null || (totalFrames > 0 && completedFrames <= totalFrames)) {
            "invalid progress bounds"
        }
    }
}

data class VideoOutputInfo(
    val width: Int,
    val height: Int,
    val frameCount: Int,
    val durationSeconds: Double,
    val audioTrackCount: Int,
) {
    init {
        require(width > 0 && height > 0 && frameCount > 0) { "invalid output dimensions/frameCount" }
        require(durationSeconds.isFinite() && durationSeconds > 0.0) { "invalid output durationSeconds" }
        require(audioTrackCount >= 0) { "invalid output audioTrackCount" }
    }
}

/**
 * Caller-owned output file lease. Delivered outputs outlive client.close() until release() is called.
 */
interface VideoOutputLease {
    val outputPath: String
    val info: VideoOutputInfo
    suspend fun release()
}

data class VideoSuperResolutionResult(
    val actualBackendId: String,
    val actualEngineFamily: String,
    val actualKind: CapabilityProviderKind,
    val fellBack: Boolean,
    val output: VideoOutputLease,
)

sealed interface VideoSuperResolutionEvent {
    data class Progress(val progress: VideoProcessingProgress) : VideoSuperResolutionEvent
    data class Completed(val result: VideoSuperResolutionResult) : VideoSuperResolutionEvent
}

/**
 * Pluggable video super-resolution backend SPI (system, model, or shader).
 */
interface VideoBackendProvider {
    val backendId: String
    val engineFamily: String
    val kind: CapabilityProviderKind
    val supportedScaleFactors: List<Int>
    val supportedAudioPolicies: List<VideoAudioPolicy>
    val requiresModelAssets: Boolean
        get() = kind == CapabilityProviderKind.MODEL

    suspend fun availability(): CapabilityBackendInfo

    suspend fun process(
        request: VideoSuperResolutionRequest,
        onProgress: ((VideoProcessingProgress) -> Unit)? = null,
    ): VideoOutputLease

    suspend fun close()
}
