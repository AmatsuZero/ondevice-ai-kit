/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.video

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityClient
import io.ondeviceai.kmp.core.CapabilityExecutor
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.withContext

internal expect fun platformDefaultVideoBackends(context: OnDeviceAIContext): List<VideoBackendProvider>

/**
 * 离线视频超分统一 KMP 门面客户端。
 * 支持通过 [BackendPreference] 显式指定执行类型（SYSTEM / MODEL / SHADER / VENDOR）、
 * 精确 `backendId`、跨平台引擎家族或有序优先级链。
 *
 * @param backends 注册的视频超分后端列表，`backendId` 不可为空或重复。
 * @param defaultBackendId 可选的默认后端 ID。
 */
class VideoSuperResolutionClient(
    backends: List<VideoBackendProvider>,
    defaultBackendId: String? = null,
) : CapabilityClient {
    private val executor = CapabilityExecutor("video.sr", backends, defaultBackendId, exclusive = true)

    /** 实时查询所有已注册视频超分后端的可用性快照。 */
    override suspend fun listBackends(): List<CapabilityBackendInfo> = executor.listBackends()

    /** 仅返回当前处于可用状态的视频超分后端快照。 */
    override suspend fun availableBackends(): List<CapabilityBackendInfo> = executor.availableBackends()

    /** 实时查询所有已注册视频超分后端的可用性、支持倍率与音轨策略描述符。 */
    suspend fun listBackendDescriptors(): List<VideoBackendDescriptor> =
        executor.listBackends().map { info ->
            val backend = executor.backend(info.backendId)
            VideoBackendDescriptor(
                info = info,
                supportedScaleFactors = backend.supportedScaleFactors.toList(),
                supportedAudioPolicies = backend.supportedAudioPolicies.toList(),
            )
        }

    /** 判断指定 [preference] 下是否存在可用的视频超分后端。 */
    override suspend fun isAvailable(
        preference: BackendPreference,
    ): Boolean = executor.isAvailable(preference)

    /**
     * 执行一次离线视频超分处理。同一时刻仅允许一个在途任务，否则抛出 [OnDeviceAIError.Busy]。
     *
     * @param request 视频超分请求参数。
     * @param preference 后端选择偏好，默认为 [BackendPreference.Auto]。
     * @param onProgress 可选的帧处理进度回调。
     * @return 输出文件租约及实际执行后端元信息；调用方需在使用完毕后调用 `output.release()`。
     */
    suspend fun process(
        request: VideoSuperResolutionRequest,
        preference: BackendPreference = BackendPreference.Auto,
        onProgress: ((VideoProcessingProgress) -> Unit)? = null,
    ): VideoSuperResolutionResult = executor.execute(preference) { provider, selected ->
        if (request.scaleFactor !in provider.supportedScaleFactors) {
            throw OnDeviceAIError.UnsupportedOption(
                option = "scaleFactor",
                detail = "${request.scaleFactor}x is not supported by ${provider.backendId}",
            )
        }
        if (request.audioPolicy !in provider.supportedAudioPolicies) {
            throw OnDeviceAIError.UnsupportedOption(
                option = "audioPolicy",
                detail = "${request.audioPolicy} is not supported by ${provider.backendId}",
            )
        }

        val lease = provider.process(request, onProgress)
        releaseLeaseOnFailure(lease) {
            currentCoroutineContext().ensureActive()
            if (executor.isClosed()) {
                throw CancellationException("video client closed")
            }
            currentCoroutineContext().ensureActive()
            VideoSuperResolutionResult(
                actualBackendId = selected.backend.backendId,
                actualEngineFamily = selected.backend.engineFamily,
                actualKind = selected.backend.kind,
                fellBack = selected.fellBack,
                output = lease,
            )
        }
    }.let { result ->
        releaseLeaseOnFailure(result.output) {
            currentCoroutineContext().ensureActive()
            result
        }
    }

    /**
     * 以 Kotlin [Flow] 形式流式返回处理进度 [VideoSuperResolutionEvent.Progress] 与最终结果
     * [VideoSuperResolutionEvent.Completed]。
     */
    fun processAsFlow(
        request: VideoSuperResolutionRequest,
        preference: BackendPreference = BackendPreference.Auto,
    ): Flow<VideoSuperResolutionEvent> = channelFlow {
        val result = process(request, preference) { progress ->
            trySend(VideoSuperResolutionEvent.Progress(progress))
        }
        send(VideoSuperResolutionEvent.Completed(result))
    }

    /** 关闭客户端并等待在途任务排空后依次释放所有后端；已交付的输出租约不受影响。 */
    override suspend fun close() = executor.close()

    private suspend inline fun <R> releaseLeaseOnFailure(
        lease: VideoOutputLease,
        block: () -> R,
    ): R = try {
        block()
    } catch (error: Throwable) {
        val cleanupError = withContext(NonCancellable) {
            try {
                lease.release()
                null
            } catch (releaseError: Throwable) {
                releaseError
            }
        }
        if (cleanupError != null && cleanupError !== error) {
            error.addSuppressed(cleanupError)
        }
        throw error
    }

    companion object {
        /**
         * 创建预装配平台默认后端（如 iOS `apple.videotoolbox.sr`）的离线视频超分客户端，
         * 可通过 [extraBackends] 挂载 `createCuNNyVideoBackend`、`createLiteRtEsrganVideoBackend` 等可选插件。
         */
        fun create(
            context: OnDeviceAIContext,
            defaultBackendId: String? = null,
            extraBackends: List<VideoBackendProvider> = emptyList(),
        ): VideoSuperResolutionClient {
            val combined = buildList {
                addAll(platformDefaultVideoBackends(context))
                addAll(extraBackends)
            }
            return VideoSuperResolutionClient(
                backends = combined,
                defaultBackendId = defaultBackendId,
            )
        }
    }
}
