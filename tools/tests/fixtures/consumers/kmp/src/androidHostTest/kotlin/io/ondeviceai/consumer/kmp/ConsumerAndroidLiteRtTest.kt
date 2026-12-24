package io.ondeviceai.consumer.kmp

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import io.ondeviceai.kmp.face.FaceDetectionClient
import io.ondeviceai.kmp.face.mlkit.createMlKitFaceBackend
import io.ondeviceai.kmp.identity.IdentityCalibrationState
import io.ondeviceai.kmp.identity.IdentityClient
import io.ondeviceai.kmp.video.VideoSuperResolutionClient
import io.ondeviceai.kmp.video.VideoSuperResolutionRequest
import io.ondeviceai.kmp.video.litert.createLiteRtEsrganVideoBackend
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class ConsumerAndroidLiteRtTest {
    @Test
    fun androidConsumerExercisesPublishedLiteRtMlKitAndIdentityArtifacts() = runTest {
        val backend = assertNotNull(
            createLiteRtEsrganVideoBackend(
                modelPath = "/tmp/nonexistent-esrgan.tflite",
                outputDirPath = "/tmp/odai-consumer-out",
            ),
        )
        val client = VideoSuperResolutionClient(listOf(backend))
        try {
            val descriptors = client.listBackendDescriptors()
            assertEquals(1, descriptors.size)
            assertEquals("litert.esrgan.x4", descriptors.single().info.backendId)
            assertEquals(CapabilityProviderKind.MODEL, descriptors.single().info.kind)
            assertEquals(CapabilityStatus.REQUIRES_ASSETS, descriptors.single().info.status)

            val error = assertFailsWith<OnDeviceAIError.BackendUnavailable> {
                client.process(
                    request = VideoSuperResolutionRequest("/tmp/sample.mp4", scaleFactor = 4),
                    preference = BackendPreference.ByKind(CapabilityProviderKind.MODEL),
                )
            }
            assertEquals("litert.esrgan.x4", error.backendId)
            assertEquals(UnavailableReason.MISSING_ASSETS, error.reason)
        } finally {
            client.close()
        }

        val mlkit = assertNotNull(createMlKitFaceBackend())
        val faceClient = FaceDetectionClient(listOf(mlkit))
        try {
            assertEquals("android.mlkit.face.bundled", faceClient.listBackends().single().backendId)
        } finally {
            faceClient.close()
        }

        val idClient = IdentityClient()
        try {
            assertEquals(IdentityCalibrationState.UNVERIFIED, idClient.calibrationState)
        } finally {
            idClient.close()
        }
    }
}
