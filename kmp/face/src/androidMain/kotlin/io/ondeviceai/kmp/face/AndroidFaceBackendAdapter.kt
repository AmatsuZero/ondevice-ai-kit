/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.face

import android.graphics.BitmapFactory
import io.ondeviceai.face.FaceDetector
import io.ondeviceai.face.FaceOptions
import io.ondeviceai.face.ImageInput
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.toKmpReason
import io.ondeviceai.kmp.core.toKmpStatus

internal actual fun platformDefaultFaceBackends(context: OnDeviceAIContext): List<FaceBackendProvider> =
    emptyList()

/**
 * 将原生 Android [FaceDetector] 适配为统一 KMP [FaceBackendProvider]。
 *
 * @param delegate 原生 Android 人脸检测器实现。
 * @param engineFamily 跨平台引擎家族名。
 * @param kind 后端执行类型。
 * @param requiresModelAssets 是否需要外部模型资产。
 */
class AndroidFaceBackendAdapter(
    private val delegate: FaceDetector,
    override val engineFamily: String,
    override val kind: CapabilityProviderKind,
    override val requiresModelAssets: Boolean = kind == CapabilityProviderKind.MODEL,
) : FaceBackendProvider {
    override val backendId: String
        get() = delegate.backendId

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

    override suspend fun detect(request: FaceDetectionRequest): FaceDetectionPayload {
        val bitmap = BitmapFactory.decodeFile(request.imagePath)
            ?: throw OnDeviceAIError.InvalidInput("unable to decode image file: ${request.imagePath}")
        try {
            val result = delegate.detect(ImageInput(bitmap = bitmap), FaceOptions(landmarks = request.landmarks))
            return FaceDetectionPayload(
                frameId = result.frameId,
                orientedWidth = result.orientedWidth,
                orientedHeight = result.orientedHeight,
                faces = result.faces.map { face ->
                    FaceObservation(
                        box = FaceBox(face.box.x, face.box.y, face.box.width, face.box.height),
                        landmarkTopology = face.landmarkTopology,
                        yaw = face.yaw,
                        pitch = face.pitch,
                        roll = face.roll,
                        quality = face.quality,
                        confidence = face.confidence,
                        trackingId = face.trackingId,
                    )
                },
            )
        } finally {
            bitmap.recycle()
        }
    }

    override suspend fun close() {
        delegate.close()
    }
}
