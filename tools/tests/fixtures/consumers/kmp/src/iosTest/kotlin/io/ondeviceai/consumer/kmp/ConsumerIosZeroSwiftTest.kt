package io.ondeviceai.consumer.kmp

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import io.ondeviceai.kmp.face.FaceDetectionClient
import io.ondeviceai.kmp.face.mlkit.createMlKitFaceBackend
import io.ondeviceai.kmp.identity.IdentityCalibrationState
import io.ondeviceai.kmp.identity.IdentityClient
import io.ondeviceai.kmp.identity.appleIdentityBridgeAbiVersion
import io.ondeviceai.kmp.multimodal.MultimodalClient
import io.ondeviceai.kmp.realtimesr.RealtimeSRRendererHost
import io.ondeviceai.kmp.realtimesr.RealtimeSRSelectionOutcome
import io.ondeviceai.kmp.realtimesr.RealtimeSuperResolutionController
import io.ondeviceai.kmp.realtimesr.appleRealtimeSrMetalShaderSource
import io.ondeviceai.kmp.realtimesr.probeRealtimeSRCapabilities
import io.ondeviceai.kmp.speech.SpeechCapability
import io.ondeviceai.kmp.speech.SpeechClient
import io.ondeviceai.kmp.voiceeffects.VoiceEffectsClient
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Verifies that a standalone KMP consumer with ZERO Swift code links ALL 8 embedded Apple CBridge
 * static libraries together without duplicate symbols and executes every capability on iOS Simulator.
 */
class ConsumerIosZeroSwiftTest {
    @Test
    fun zeroSwiftConsumerInvokesAllEmbeddedAppleCapabilities() = runTest {
        val context = OnDeviceAIContext()

        // 1) Offline Video SR: Apple VideoToolbox (SYSTEM) + CuNNy 2x Metal (SHADER)
        val useCase = SuperResolutionUseCase(context, includeCuNNy = true)
        try {
            val backends = useCase.listBackendDescriptors()
            assertEquals(2, backends.size)
            val byId = backends.associateBy { it.info.backendId }
            assertEquals(CapabilityProviderKind.SYSTEM, byId.getValue("apple.videotoolbox.sr").info.kind)
            assertEquals(CapabilityStatus.UNAVAILABLE, byId.getValue("apple.videotoolbox.sr").info.status)
            assertEquals(CapabilityProviderKind.SHADER, byId.getValue("cunny.x2").info.kind)
            assertEquals("cunny", byId.getValue("cunny.x2").info.engineFamily)

            val systemError = assertFailsWith<OnDeviceAIError.BackendUnavailable> {
                useCase.enhanceWithSystem("/tmp/input.mov", scaleFactor = 4)
            }
            assertEquals("apple.videotoolbox.sr", systemError.backendId)
            assertEquals(UnavailableReason.UNSUPPORTED_DEVICE, systemError.reason)

            val modelError = assertFailsWith<OnDeviceAIError.BackendNotRegistered> {
                useCase.enhanceWithModel("/tmp/input.mov", scaleFactor = 4)
            }
            assertEquals("kind:model", modelError.backendId)

            if (byId.getValue("cunny.x2").info.status == CapabilityStatus.AVAILABLE) {
                assertFailsWith<OnDeviceAIError.InvalidInput> {
                    useCase.enhanceWithExplicitBackend("/tmp/nonexistent-consumer.mov", "cunny", scaleFactor = 2)
                }
            }
        } finally {
            useCase.close()
        }

        // 2) Realtime SR probe + embedded CuNNy/Spatial Metal shaders
        val rtCaps = probeRealtimeSRCapabilities(context)
        assertEquals(3, rtCaps.size)
        val cunnyMetal = assertNotNull(appleRealtimeSrMetalShaderSource("cunny"))
        assertTrue(cunnyMetal.contains("cunny0"))
        val rtHost = object : RealtimeSRRendererHost {
            override fun registeredBackends() = rtCaps
            override fun applyBackend(backendId: String?, generation: Long) = true
        }
        val controller = RealtimeSuperResolutionController(rtHost)
        assertIs<RealtimeSRSelectionOutcome.Rejected>(
            controller.select(BackendPreference.ByKind(CapabilityProviderKind.SYSTEM)),
        )

        // 3) Face Detection (Apple Vision) + ML Kit plugin cleanly null on iOS
        assertNull(createMlKitFaceBackend())
        val faceClient = FaceDetectionClient.create(context)
        try {
            val faceBackends = faceClient.listBackends()
            assertEquals("apple.vision.face", faceBackends.single().backendId)
            assertEquals(CapabilityStatus.AVAILABLE, faceBackends.single().status)
        } finally {
            faceClient.close()
        }

        // 4) Speech (Apple AVSpeech TTS + Apple Speech ASR)
        val speechClient = SpeechClient.create(context)
        try {
            assertEquals("apple.avspeech", speechClient.listBackends(SpeechCapability.TTS).single().backendId)
            assertEquals("apple.speech.recognizer", speechClient.listBackends(SpeechCapability.ASR).single().backendId)
        } finally {
            speechClient.close()
        }

        // 5) Voice Effects (Apple AVAudioUnitTimePitch)
        val voiceClient = VoiceEffectsClient.create(context)
        try {
            assertEquals("apple.time-pitch", voiceClient.listBackends().single().backendId)
        } finally {
            voiceClient.close()
        }

        // 6) Multimodal facade
        val mmClient = MultimodalClient.create(context)
        try {
            assertTrue(mmClient.listBackends().isEmpty())
        } finally {
            mmClient.close()
        }

        // 7) Identity facade (Apple ODAIKitIdentity linked, defaults to UNVERIFIED)
        assertEquals(1, appleIdentityBridgeAbiVersion())
        val idClient = IdentityClient.create(context)
        try {
            assertEquals(IdentityCalibrationState.UNVERIFIED, idClient.calibrationState)
        } finally {
            idClient.close()
        }
    }
}
