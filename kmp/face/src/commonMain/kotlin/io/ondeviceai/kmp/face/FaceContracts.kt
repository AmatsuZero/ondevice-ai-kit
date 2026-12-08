package io.ondeviceai.kmp.face

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind

data class FaceBox(
    val x: Double,
    val y: Double,
    val width: Double,
    val height: Double,
)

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

data class FaceDetectionRequest(
    val imagePath: String,
    val landmarks: Boolean = true,
) {
    init {
        require(imagePath.isNotBlank()) { "imagePath must not be blank" }
    }
}

data class FaceDetectionPayload(
    val frameId: String,
    val orientedWidth: Int,
    val orientedHeight: Int,
    val faces: List<FaceObservation>,
)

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

interface FaceBackendProvider {
    val backendId: String
    val engineFamily: String
    val kind: CapabilityProviderKind
    val requiresModelAssets: Boolean
        get() = kind == CapabilityProviderKind.MODEL

    suspend fun availability(): CapabilityBackendInfo
    suspend fun detect(request: FaceDetectionRequest): FaceDetectionPayload
    suspend fun close()
}
