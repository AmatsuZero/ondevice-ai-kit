package io.ondeviceai.consumer.kmp

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import io.ondeviceai.kmp.face.FaceDetectionClient
import io.ondeviceai.kmp.multimodal.MultimodalClient
import io.ondeviceai.kmp.realtimesr.RealtimeSRBackends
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
import kotlin.test.assertTrue

/**
 * Verifies that a standalone KMP consumer with ZERO Swift code links ALL 6 embedded Apple CBridge
 * static libraries together without duplicate symbols and executes every capability on iOS Simulator.
 */
class ConsumerIosZeroSwiftTest {
    @Test
    fun zeroSwiftConsumerInvokesAllEmbeddedAppleCapabilities() = runTest {
        val context = OnDeviceAIContext()

        // 1) Offline Video SR (Apple VideoToolbox)
        val useCase = SuperResolutionUseCase(context)
        try {
            val backends = useCase.availableBackends()
            assertEquals(1, backends.size)
            assertEquals("apple.videotoolbox.sr", backends.single().info.backendId)
            assertEquals(CapabilityProviderKind.SYSTEM, backends.single().info.kind)
            assertEquals(CapabilityStatus.UNAVAILABLE, backends.single().info.status)

            val systemError = assertFailsWith<OnDeviceAIError.BackendUnavailable> {
                useCase.enhanceWithSystem("/tmp/input.mov", scaleFactor = 4)
            }
            assertEquals("apple.videotoolbox.sr", systemError.backendId)
            assertEquals(UnavailableReason.UNSUPPORTED_DEVICE, systemError.reason)

            val modelError = assertFailsWith<OnDeviceAIError.BackendNotRegistered> {
                useCase.enhanceWithModel("/tmp/input.mov", scaleFactor = 4)
            }
            assertEquals("kind:model", modelError.backendId)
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
        // Strict SYSTEM on Simulator is rejected without silent switch
        assertIs<RealtimeSRSelectionOutcome.Rejected>(
            controller.select(BackendPreference.ByKind(CapabilityProviderKind.SYSTEM)),
        )

        // 3) Face Detection (Apple Vision)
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

        // 6) Multimodal facade (pure contract, zero heavy runtime forced)
        val mmClient = MultimodalClient.create(context)
        try {
            assertTrue(mmClient.listBackends().isEmpty())
        } finally {
            mmClient.close()
        }
    }
}
