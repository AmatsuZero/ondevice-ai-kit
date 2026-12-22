/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.video

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.toKmpReason
import io.ondeviceai.kmp.core.toKmpStatus
import io.ondeviceai.video.VideoAudioPolicy as NativeVideoAudioPolicy
import io.ondeviceai.video.VideoClientError as NativeVideoClientError
import io.ondeviceai.video.VideoOutputLease as NativeVideoOutputLease
import io.ondeviceai.video.VideoProcessingRequest as NativeVideoProcessingRequest
import io.ondeviceai.video.VideoSuperResolutionBackend as NativeVideoSuperResolutionBackend
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal actual fun platformDefaultVideoBackends(context: OnDeviceAIContext): List<VideoBackendProvider> =
    emptyList()

/**
 * 将原生 Android [NativeVideoSuperResolutionBackend] 适配为统一 KMP [VideoBackendProvider]，
 * 使其可通过 [io.ondeviceai.kmp.core.BackendPreference] 与其他平台后端统一调度。
 *
 * @param delegate 原生 Android 视频超分后端。
 * @param engineFamily 跨平台引擎家族名。
 * @param kind 后端执行类型。
 * @param requiresModelAssets 是否需要外部模型资产。
 */
class AndroidVideoBackendAdapter(
    private val delegate: NativeVideoSuperResolutionBackend,
    override val engineFamily: String,
    override val kind: CapabilityProviderKind,
    override val requiresModelAssets: Boolean = kind == CapabilityProviderKind.MODEL,
) : VideoBackendProvider {
    override val backendId: String
        get() = delegate.backendId

    override val supportedScaleFactors: List<Int>
        get() = delegate.supportedScaleFactors.toList()

    override val supportedAudioPolicies: List<VideoAudioPolicy>
        get() = delegate.supportedAudioPolicies.map { policy ->
            when (policy) {
                NativeVideoAudioPolicy.PRESERVE -> VideoAudioPolicy.PRESERVE
                NativeVideoAudioPolicy.DISCARD -> VideoAudioPolicy.DISCARD
            }
        }

    override suspend fun availability(): CapabilityBackendInfo {
        val native = delegate.availability()
        return CapabilityBackendInfo(
            backendId = native.backendId,
            engineFamily = engineFamily,
            kind = kind,
            status = native.status.toKmpStatus(),
            unavailableReason = native.reason?.toKmpReason(),
            minimumOS = native.minOS,
            offline = native.offline,
            requiresModelAssets = requiresModelAssets,
        )
    }

    override suspend fun process(
        request: VideoSuperResolutionRequest,
        onProgress: ((VideoProcessingProgress) -> Unit)?,
    ): VideoOutputLease {
        val nativeRequest = NativeVideoProcessingRequest(
            inputFile = File(request.inputPath),
            scaleFactor = request.scaleFactor,
            audioPolicy = when (request.audioPolicy) {
                VideoAudioPolicy.PRESERVE -> NativeVideoAudioPolicy.PRESERVE
                VideoAudioPolicy.DISCARD -> NativeVideoAudioPolicy.DISCARD
            },
        )
        var lease: NativeVideoOutputLease? = null
        try {
            lease = delegate.process(nativeRequest) { progress ->
                onProgress?.invoke(VideoProcessingProgress(progress.completedFrames, progress.totalFrames))
            }
            return AndroidVideoOutputLeaseAdapter(lease)
        } catch (error: CancellationException) {
            withContext(NonCancellable) {
                delegate.drain()
                lease?.release()
            }
            throw error
        } catch (error: NativeVideoClientError) {
            withContext(NonCancellable) {
                delegate.drain()
                lease?.release()
            }
            throw mapNativeError(error)
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                delegate.drain()
                lease?.release()
            }
            throw OnDeviceAIError.PlatformFailure(
                domain = "android.video",
                code = 1,
                detail = error.message,
                cause = error,
            )
        }
    }

    override suspend fun close() {
        delegate.drain()
        delegate.close()
    }

    private fun mapNativeError(error: NativeVideoClientError): OnDeviceAIError = when (error) {
        is NativeVideoClientError.BackendNotRegistered -> OnDeviceAIError.BackendNotRegistered(error.backendId)
        is NativeVideoClientError.BackendUnavailable ->
            OnDeviceAIError.BackendUnavailable(error.backendId, error.reason.toKmpReason())
        is NativeVideoClientError.UnsupportedScaleFactor ->
            OnDeviceAIError.UnsupportedOption("scaleFactor", "unsupported scale factor: ${error.scaleFactor}")
        is NativeVideoClientError.UnsupportedAudioPolicy ->
            OnDeviceAIError.UnsupportedOption("audioPolicy", "unsupported audio policy: ${error.policy}")
        is NativeVideoClientError.Busy -> OnDeviceAIError.Busy()
        is NativeVideoClientError.Closed -> OnDeviceAIError.Closed()
    }
}

private class AndroidVideoOutputLeaseAdapter(
    private val delegate: NativeVideoOutputLease,
) : VideoOutputLease {
    override val outputPath: String
        get() = delegate.file.path

    override val info: VideoOutputInfo = VideoOutputInfo(
        width = delegate.info.width,
        height = delegate.info.height,
        frameCount = delegate.info.frameCount,
        durationSeconds = delegate.info.durationSeconds,
        audioTrackCount = delegate.info.audioTrackCount,
    )

    override suspend fun release() {
        delegate.release()
    }
}
