package io.ondeviceai.consumer.kmp

import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Verifies that a standalone KMP consumer with ZERO Swift code links and executes
 * the published `io.ondeviceai:kmp-video` iOS cinterop static library on iOS Simulator.
 */
class ConsumerIosZeroSwiftTest {
    @Test
    fun zeroSwiftConsumerInvokesEmbeddedAppleVideoBackend() = runTest {
        val useCase = SuperResolutionUseCase(OnDeviceAIContext())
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
    }
}
