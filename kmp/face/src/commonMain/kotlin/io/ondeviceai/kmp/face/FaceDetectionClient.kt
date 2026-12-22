/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.face

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.BackendResolution
import io.ondeviceai.kmp.core.BackendResolver
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal expect fun platformDefaultFaceBackends(context: OnDeviceAIContext): List<FaceBackendProvider>

/**
 * 跨平台人脸检测统一门面客户端。
 * 支持通过 [BackendPreference] 显式选择系统框架（如 iOS Apple Vision）或模型插件（如 Android ML Kit）。
 *
 * @param backends 注册的人脸检测后端列表，`backendId` 不可为空或重复。
 * @param defaultBackendId 可选的默认后端 ID，必须存在于 [backends] 中。
 */
class FaceDetectionClient(
    backends: List<FaceBackendProvider>,
    private val defaultBackendId: String? = null,
) {
    private val orderedBackends: List<FaceBackendProvider>
    private val backendMap: Map<String, FaceBackendProvider>
    private val stateMutex = Mutex()
    private var closed = false

    init {
        val seen = mutableSetOf<String>()
        for (backend in backends) {
            require(backend.backendId.isNotBlank()) { "backendId must not be blank" }
            require(seen.add(backend.backendId)) { "duplicate face backendId: ${backend.backendId}" }
        }
        if (defaultBackendId != null) {
            require(defaultBackendId in seen) { "defaultBackendId is not registered: $defaultBackendId" }
        }
        orderedBackends = backends.toList()
        backendMap = backends.associateBy { it.backendId }
    }

    /** 实时查询所有已注册人脸检测后端的可用性快照。 */
    suspend fun listBackends(): List<CapabilityBackendInfo> {
        ensureOpen()
        return orderedBackends.map { backend ->
            val info = backend.availability()
            ensureOpen()
            info
        }
    }

    /** 判断指定 [preference] 下是否存在可用的人脸检测后端。 */
    suspend fun isAvailable(
        preference: BackendPreference = BackendPreference.Auto,
    ): Boolean = BackendResolver.isAvailable(listBackends(), preference, defaultBackendId)

    /**
     * 执行单图人脸检测。
     *
     * @param request 检测请求（包含本地图片路径及是否输出关键点）。
     * @param preference 后端选择偏好，默认为 [BackendPreference.Auto]。
     * @return 包含人脸列表及实际执行后端元信息的 [FaceDetectionResult]。
     * @throws OnDeviceAIError 若客户端已关闭、目标后端未注册/不可用或输入无效。
     */
    suspend fun detect(
        request: FaceDetectionRequest,
        preference: BackendPreference = BackendPreference.Auto,
    ): FaceDetectionResult {
        ensureOpen()
        val infos = orderedBackends.map { it.availability() }
        ensureOpen()
        val selected = when (val resolution = BackendResolver.resolve(infos, preference, defaultBackendId)) {
            is BackendResolution.Selected -> resolution
            is BackendResolution.Rejected -> throw resolution.error
            BackendResolution.FallbackOriginal -> throw OnDeviceAIError.BackendUnavailable(
                backendId = "face.detection",
                reason = UnavailableReason.UNSUPPORTED_DEVICE,
            )
        }
        val provider = backendMap.getValue(selected.backend.backendId)
        val payload = provider.detect(request)
        return FaceDetectionResult(
            frameId = payload.frameId,
            orientedWidth = payload.orientedWidth,
            orientedHeight = payload.orientedHeight,
            actualBackendId = selected.backend.backendId,
            actualEngineFamily = selected.backend.engineFamily,
            actualKind = selected.backend.kind,
            fellBack = selected.fellBack,
            faces = payload.faces,
        )
    }

    /** 关闭客户端并依次释放所有已注册后端；可重复安全调用。 */
    suspend fun close() {
        val shouldClose = stateMutex.withLock {
            if (closed) return@withLock false
            closed = true
            true
        }
        if (!shouldClose) return
        var firstError: Throwable? = null
        for (backend in orderedBackends) {
            try {
                backend.close()
            } catch (error: Throwable) {
                if (firstError == null) firstError = error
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
         * 创建预装配平台默认后端（如 iOS `apple.vision.face`）的人脸检测客户端。
         *
         * @param context 跨平台上下文句柄。
         * @param defaultBackendId 可选的默认后端 ID。
         * @param extraBackends 额外挂载的可选后端插件（如 `listOfNotNull(createMlKitFaceBackend())`）。
         */
        fun create(
            context: OnDeviceAIContext,
            defaultBackendId: String? = null,
            extraBackends: List<FaceBackendProvider> = emptyList(),
        ): FaceDetectionClient = FaceDetectionClient(
            backends = buildList {
                addAll(platformDefaultFaceBackends(context))
                addAll(extraBackends)
            },
            defaultBackendId = defaultBackendId,
        )
    }
}
