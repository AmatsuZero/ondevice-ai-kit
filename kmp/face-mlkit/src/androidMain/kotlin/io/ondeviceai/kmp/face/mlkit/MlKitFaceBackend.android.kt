/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.face.mlkit

import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.face.AndroidFaceBackendAdapter
import io.ondeviceai.kmp.face.FaceBackendProvider
import io.ondeviceai.mlkit.MLKitFaceDetector

/** Android 平台实现：返回内置模型的 bundled ML Kit 人脸检测后端。 */
actual fun createMlKitFaceBackend(): FaceBackendProvider? = AndroidFaceBackendAdapter(
    delegate = MLKitFaceDetector(),
    engineFamily = "mlkit",
    kind = CapabilityProviderKind.MODEL,
    requiresModelAssets = false,
)
