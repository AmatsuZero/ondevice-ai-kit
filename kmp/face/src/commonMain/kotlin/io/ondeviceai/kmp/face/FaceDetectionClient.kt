/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.face

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityClient
import io.ondeviceai.kmp.core.CapabilityExecutor
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError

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
    defaultBackendId: String? = null,
) : CapabilityClient {
    private val executor = CapabilityExecutor("face.detection", backends, defaultBackendId)

    /** 实时查询所有已注册人脸检测后端的可用性快照。 */
    override suspend fun listBackends(): List<CapabilityBackendInfo> = executor.listBackends()

    /** 仅返回当前处于可用状态的人脸检测后端快照。 */
    override suspend fun availableBackends(): List<CapabilityBackendInfo> = executor.availableBackends()

    /** 判断指定 [preference] 下是否存在可用的人脸检测后端。 */
    override suspend fun isAvailable(
        preference: BackendPreference,
    ): Boolean = executor.isAvailable(preference)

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
    ): FaceDetectionResult = executor.execute(preference) { provider, selected ->
        val payload = provider.detect(request)
        FaceDetectionResult(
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
    override suspend fun close() = executor.close()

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
