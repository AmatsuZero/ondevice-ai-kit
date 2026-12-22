/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.face

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind

/**
 * 归一化人脸边界框（左上角原点，坐标范围通常为 `[0, 1]`，方向与 upright 图像一致）。
 *
 * @property x 左上角横坐标。
 * @property y 左上角纵坐标。
 * @property width 边界框宽度。
 * @property height 边界框高度。
 */
data class FaceBox(
    val x: Double,
    val y: Double,
    val width: Double,
    val height: Double,
)

/**
 * 单张检测到的人脸观测结果。
 *
 * @property box 归一化人脸边界框。
 * @property landmarkTopology 关键点拓扑结构标识（不同后端定义不同）。
 * @property yaw 偏航角（可选）。
 * @property pitch 俯仰角（可选）。
 * @property roll 翻滚角（可选）。
 * @property quality 人脸质量分（可选）。
 * @property confidence 检测置信度（可选）。
 * @property trackingId 可选跟踪 ID；注意跟踪 ID 仅用于帧间关联，不代表身份认证。
 */
data class FaceObservation(
    val box: FaceBox,
    val landmarkTopology: String,
    val yaw: Double? = null,
    val pitch: Double? = null,
    val roll: Double? = null,
    val quality: Double? = null,
    val confidence: Double? = null,
    val trackingId: String? = null,
)

/**
 * 人脸检测请求参数。
 *
 * @property imagePath 待检测图片的本地文件路径，不可为空白。
 * @property landmarks 是否同时提取人脸关键点信息，默认 `true`。
 */
data class FaceDetectionRequest(
    val imagePath: String,
    val landmarks: Boolean = true,
) {
    init {
        require(imagePath.isNotBlank()) { "imagePath must not be blank" }
    }
}

/**
 * 人脸检测后端返回的原始检测载荷。
 *
 * @property frameId 帧标识符。
 * @property orientedWidth 校正方向后的图像宽度（像素）。
 * @property orientedHeight 校正方向后的图像高度（像素）。
 * @property faces 检测到的人脸列表；无人脸时为空列表。
 */
data class FaceDetectionPayload(
    val frameId: String,
    val orientedWidth: Int,
    val orientedHeight: Int,
    val faces: List<FaceObservation>,
)

/**
 * [FaceDetectionClient.detect] 返回的人脸检测结果，附带实际执行后端信息。
 *
 * @property frameId 帧标识符。
 * @property orientedWidth 校正方向后的图像宽度（像素）。
 * @property orientedHeight 校正方向后的图像高度（像素）。
 * @property actualBackendId 实际执行的后端 ID。
 * @property actualEngineFamily 实际执行的引擎家族。
 * @property actualKind 实际执行的后端类型。
 * @property fellBack 是否经由优先级链回退命中。
 * @property faces 检测到的人脸列表；无人脸时为空列表。
 */
data class FaceDetectionResult(
    val frameId: String,
    val orientedWidth: Int,
    val orientedHeight: Int,
    val actualBackendId: String,
    val actualEngineFamily: String,
    val actualKind: CapabilityProviderKind,
    val fellBack: Boolean,
    val faces: List<FaceObservation>,
)

/**
 * 可插拔的人脸检测后端 SPI。
 */
interface FaceBackendProvider {
    /** 后端全局唯一标识符。 */
    val backendId: String

    /** 跨平台引擎家族名（如 `"vision"`、`"mlkit"`）。 */
    val engineFamily: String

    /** 后端执行类型。 */
    val kind: CapabilityProviderKind

    /** 是否依赖外部导入的模型资产；默认对 [CapabilityProviderKind.MODEL] 为 `true`。 */
    val requiresModelAssets: Boolean
        get() = kind == CapabilityProviderKind.MODEL

    /** 查询后端当前可用性。 */
    suspend fun availability(): CapabilityBackendInfo

    /** 执行单图人脸检测。 */
    suspend fun detect(request: FaceDetectionRequest): FaceDetectionPayload

    /** 关闭后端并等待底层资源释放。 */
    suspend fun close()
}
