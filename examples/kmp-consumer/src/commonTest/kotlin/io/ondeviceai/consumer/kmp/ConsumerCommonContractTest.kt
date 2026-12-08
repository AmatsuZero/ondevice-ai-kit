package io.ondeviceai.consumer.kmp

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.BackendResolution
import io.ondeviceai.kmp.core.BackendResolver
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class ConsumerCommonContractTest {
    @Test
    fun consumerCanSelectSystemVsModelVsShaderViaPublishedCoreApi() {
        val backends = listOf(
            CapabilityBackendInfo("apple.videotoolbox.sr", "system", CapabilityProviderKind.SYSTEM, CapabilityStatus.AVAILABLE),
            CapabilityBackendInfo("litert.esrgan.x4", "esrgan", CapabilityProviderKind.MODEL, CapabilityStatus.AVAILABLE),
            CapabilityBackendInfo("cunny.x2", "cunny", CapabilityProviderKind.SHADER, CapabilityStatus.AVAILABLE),
        )

        val sys = assertIs<BackendResolution.Selected>(
            BackendResolver.resolve(backends, BackendPreference.ByKind(CapabilityProviderKind.SYSTEM)),
        )
        assertEquals("apple.videotoolbox.sr", sys.backend.backendId)

        val model = assertIs<BackendResolution.Selected>(
            BackendResolver.resolve(backends, BackendPreference.ByKind(CapabilityProviderKind.MODEL)),
        )
        assertEquals("litert.esrgan.x4", model.backend.backendId)

        val cunny = assertIs<BackendResolution.Selected>(
            BackendResolver.resolve(backends, BackendPreference.Explicit("cunny")),
        )
        assertEquals("cunny.x2", cunny.backend.backendId)

        val missing = assertIs<BackendResolution.Rejected>(
            BackendResolver.resolve(
                listOf(
                    CapabilityBackendInfo(
                        "apple.videotoolbox.sr",
                        "system",
                        CapabilityProviderKind.SYSTEM,
                        CapabilityStatus.UNAVAILABLE,
                        UnavailableReason.UNSUPPORTED_DEVICE,
                    ),
                ),
                BackendPreference.ByKind(CapabilityProviderKind.SYSTEM),
            ),
        )
        assertIs<OnDeviceAIError.BackendUnavailable>(missing.error)
    }
}
