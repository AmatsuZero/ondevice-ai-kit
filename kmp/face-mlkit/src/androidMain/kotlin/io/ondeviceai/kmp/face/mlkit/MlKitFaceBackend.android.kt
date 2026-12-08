package io.ondeviceai.kmp.face.mlkit

import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.face.AndroidFaceBackendAdapter
import io.ondeviceai.kmp.face.FaceBackendProvider
import io.ondeviceai.mlkit.MLKitFaceDetector

actual fun createMlKitFaceBackend(): FaceBackendProvider? = AndroidFaceBackendAdapter(
    delegate = MLKitFaceDetector(),
    engineFamily = "mlkit",
    kind = CapabilityProviderKind.MODEL,
    requiresModelAssets = false,
)
