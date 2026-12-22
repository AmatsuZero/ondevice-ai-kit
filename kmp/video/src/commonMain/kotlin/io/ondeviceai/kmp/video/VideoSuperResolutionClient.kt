/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.video

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.BackendResolution
import io.ondeviceai.kmp.core.BackendResolver
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private val defaultBackendId: String? = null,
) {
    private val orderedBackends: List<VideoBackendProvider>
    private val backendMap: Map<String, VideoBackendProvider>
    private val stateMutex = Mutex()
    private val operationMutex = Mutex()
    private var closed = false
    private var busy = false

    init {
        val seen = mutableSetOf<String>()
        for (backend in backends) {
            require(backend.backendId.isNotBlank()) { "backendId must not be blank" }
            require(seen.add(backend.backendId)) { "duplicate video backendId: ${backend.backendId}" }
        }
        if (defaultBackendId != null) {
            require(defaultBackendId in seen) { "defaultBackendId is not registered: $defaultBackendId" }
        }
        orderedBackends = backends.toList()
        backendMap = backends.associateBy { it.backendId }
    }

    /** 实时查询所有已注册视频超分后端的可用性、支持倍率与音轨策略。 */
    suspend fun listBackends(): List<VideoBackendDescriptor> {
        ensureOpen()
        return orderedBackends.map { backend ->
            val info = backend.availability()
            ensureOpen()
            VideoBackendDescriptor(
                info = info,
                supportedScaleFactors = backend.supportedScaleFactors.toList(),
                supportedAudioPolicies = backend.supportedAudioPolicies.toList(),
            )
        }
    }

    /** 判断指定 [preference] 下是否存在可用的视频超分后端。 */
    suspend fun isAvailable(
        preference: BackendPreference = BackendPreference.Auto,
    ): Boolean = BackendResolver.isAvailable(listBackends().map { it.info }, preference, defaultBackendId)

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
    ): VideoSuperResolutionResult {
        stateMutex.withLock {
            if (closed) throw OnDeviceAIError.Closed()
            if (busy) throw OnDeviceAIError.Busy()
            busy = true
        }
        return operationMutex.withLock {
            try {
                val infos = orderedBackends.map { it.availability() }
                ensureOpen()
                val resolution = BackendResolver.resolve(
                    backends = infos,
                    preference = preference,
                    defaultBackendId = defaultBackendId,
                )
                val selected = when (resolution) {
                    is BackendResolution.Selected -> resolution
                    is BackendResolution.Rejected -> throw resolution.error
                    BackendResolution.FallbackOriginal -> throw OnDeviceAIError.BackendUnavailable(
                        backendId = "video.sr",
                        reason = UnavailableReason.UNSUPPORTED_DEVICE,
                    )
                }
                val provider = backendMap.getValue(selected.backend.backendId)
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
                val isClosed = stateMutex.withLock { closed }
                if (isClosed) {
                    withContext(NonCancellable) { lease.release() }
                    throw CancellationException("video client closed")
                }
                VideoSuperResolutionResult(
                    actualBackendId = selected.backend.backendId,
                    actualEngineFamily = selected.backend.engineFamily,
                    actualKind = selected.backend.kind,
                    fellBack = selected.fellBack,
                    output = lease,
                )
            } finally {
                withContext(NonCancellable) {
                    stateMutex.withLock { busy = false }
                }
            }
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
    suspend fun close() {
        val shouldClose = stateMutex.withLock {
            if (closed) return
            closed = true
            true
        }
        if (!shouldClose) return
        var firstError: Throwable? = null
        operationMutex.withLock {
            for (backend in orderedBackends) {
                try {
                    backend.close()
                } catch (error: Throwable) {
                    if (firstError == null) firstError = error
                }
            }
        }
        firstError?.let { throw it }
    }

    private suspend fun ensureOpen() {
        stateMutex.withLock {
            if (closed) throw OnDeviceAIError.Closed()
        }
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
