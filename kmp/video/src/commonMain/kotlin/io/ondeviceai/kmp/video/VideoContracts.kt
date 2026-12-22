/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.video

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind

/**
 * 离线视频超分导出时的音轨处理策略。
 */
enum class VideoAudioPolicy {
    /** 尽量保留源视频音轨；若后端不支持源音轨格式则显式报错。 */
    PRESERVE,

    /** 显式丢弃源视频音轨，仅导出视频画面。 */
    DISCARD,
}

/**
 * 离线视频超分请求参数。
 *
 * @property inputPath 源视频文件的本地路径，不可为空白。
 * @property scaleFactor 放大倍率（如 `2`、`4`），必须大于等于 `2`，默认 `4`。
 * @property audioPolicy 音轨处理策略，默认为 [VideoAudioPolicy.PRESERVE]。
 */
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

/**
 * 视频超分后端的能力描述符（包含可用性、支持的倍率与音轨策略）。
 *
 * @property info 通用后端可用性信息。
 * @property supportedScaleFactors 支持的放大倍率列表。
 * @property supportedAudioPolicies 支持的音轨处理策略列表。
 */
data class VideoBackendDescriptor(
    val info: CapabilityBackendInfo,
    val supportedScaleFactors: List<Int>,
    val supportedAudioPolicies: List<VideoAudioPolicy>,
)

/**
 * 离线视频处理进度快照。
 *
 * @property completedFrames 已处理完成的帧数（非负）。
 * @property totalFrames 预估总帧数（可选；未知时为 `null`）。
 */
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

/**
 * 离线视频超分输出文件的媒体属性摘要。
 *
 * @property width 输出视频宽度（像素）。
 * @property height 输出视频高度（像素）。
 * @property frameCount 实际输出帧数。
 * @property durationSeconds 输出视频时长（秒）。
 * @property audioTrackCount 输出文件中的音轨数量。
 */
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
 * 由调用方持有的输出文件租约。
 * 已交付的输出文件在 [VideoSuperResolutionClient.close] 后仍保持有效，直至调用 [release] 清理。
 */
interface VideoOutputLease {
    /** 输出视频文件的本地绝对路径。 */
    val outputPath: String

    /** 输出视频的分辨率、帧数、时长与音轨摘要。 */
    val info: VideoOutputInfo

    /** 释放并删除该租约关联的临时输出文件。 */
    suspend fun release()
}

/**
 * [VideoSuperResolutionClient.process] 返回的处理结果，附带实际执行后端元信息。
 *
 * @property actualBackendId 实际执行的后端 ID。
 * @property actualEngineFamily 实际执行的引擎家族。
 * @property actualKind 实际执行的后端类型。
 * @property fellBack 是否经由优先级链回退命中。
 * @property output 调用方持有的输出文件租约；使用完毕后请调用 [VideoOutputLease.release]。
 */
data class VideoSuperResolutionResult(
    val actualBackendId: String,
    val actualEngineFamily: String,
    val actualKind: CapabilityProviderKind,
    val fellBack: Boolean,
    val output: VideoOutputLease,
)

/**
 * [VideoSuperResolutionClient.processAsFlow] 输出的流式事件。
 */
sealed interface VideoSuperResolutionEvent {
    /** 处理进度更新事件。 */
    data class Progress(val progress: VideoProcessingProgress) : VideoSuperResolutionEvent

    /** 处理完成事件，包含输出租约与后端元信息。 */
    data class Completed(val result: VideoSuperResolutionResult) : VideoSuperResolutionEvent
}

/**
 * 可插拔的离线视频超分后端 SPI（支持系统、模型或着色器后端）。
 */
interface VideoBackendProvider {
    /** 后端全局唯一标识符。 */
    val backendId: String

    /** 跨平台引擎家族名（如 `"system"`、`"cunny"`、`"esrgan"`）。 */
    val engineFamily: String

    /** 后端执行类型。 */
    val kind: CapabilityProviderKind

    /** 支持的放大倍率列表。 */
    val supportedScaleFactors: List<Int>

    /** 支持的音轨处理策略列表。 */
    val supportedAudioPolicies: List<VideoAudioPolicy>

    /** 是否依赖外部导入的模型资产；默认对 [CapabilityProviderKind.MODEL] 为 `true`。 */
    val requiresModelAssets: Boolean
        get() = kind == CapabilityProviderKind.MODEL

    /** 查询后端当前可用性。 */
    suspend fun availability(): CapabilityBackendInfo

    /** 执行一次离线视频超分处理，可选通过 [onProgress] 汇报帧进度。 */
    suspend fun process(
        request: VideoSuperResolutionRequest,
        onProgress: ((VideoProcessingProgress) -> Unit)? = null,
    ): VideoOutputLease

    /** 关闭后端并等待底层在途任务排空。 */
    suspend fun close()
}
