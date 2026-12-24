package io.ondeviceai.realtimesr

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.UnavailableReason
import io.ondeviceai.kmp.realtimesr.RealtimeSRBackends
import io.ondeviceai.kmp.realtimesr.RealtimeSRRendererHost
import io.ondeviceai.kmp.realtimesr.RealtimeSRSelectionOutcome
import io.ondeviceai.kmp.realtimesr.RealtimeSuperResolutionController
import org.junit.Assert.*
import org.junit.Test

class RealtimeSRSelectionTest {
    private class FakeHost(
        var spatialAvailable: Boolean = true,
        var acceptSwitches: Boolean = true,
    ) : RealtimeSRRendererHost {
        val switches = mutableListOf<Pair<String?, Long>>()
        override fun registeredBackends(): List<CapabilityBackendInfo> = listOf(
            CapabilityBackendInfo(
                backendId = RealtimeSRBackends.CUNNY,
                engineFamily = RealtimeSRBackends.FAMILY_CUNNY,
                kind = CapabilityProviderKind.SHADER,
                status = CapabilityStatus.AVAILABLE,
                unavailableReason = null,
                minimumOS = "26",
                offline = true,
            ),
            CapabilityBackendInfo(
                backendId = RealtimeSRBackends.SPATIAL,
                engineFamily = RealtimeSRBackends.FAMILY_SPATIAL,
                kind = CapabilityProviderKind.SHADER,
                status = if (spatialAvailable) CapabilityStatus.AVAILABLE else CapabilityStatus.UNAVAILABLE,
                unavailableReason = if (spatialAvailable) null else UnavailableReason.UNSUPPORTED_DEVICE,
                minimumOS = "26",
                offline = true,
            ),
        )

        override fun applyBackend(backendId: String?, generation: Long): Boolean {
            if (!acceptSwitches) return false
            switches += backendId to generation
            return true
        }
    }

    @Test
    fun unsupportedAndUnavailableSelectionsAreRejectedWithoutStateChange() {
        val host = FakeHost(spatialAvailable = false)
        val controller = RealtimeSuperResolutionController(host)

        val cunny = controller.select(BackendPreference.Explicit(RealtimeSRBackends.CUNNY))
        assertTrue(cunny is RealtimeSRSelectionOutcome.Applied)
        val beforeStatus = controller.status()
        val beforeCount = host.switches.size

        assertTrue(controller.select(BackendPreference.Explicit(RealtimeSRBackends.SYSTEM)) is RealtimeSRSelectionOutcome.Rejected)
        assertTrue(controller.select(BackendPreference.Explicit(RealtimeSRBackends.LITERT)) is RealtimeSRSelectionOutcome.Rejected)
        assertTrue(controller.select(BackendPreference.Explicit(RealtimeSRBackends.SPATIAL)) is RealtimeSRSelectionOutcome.Rejected)
        assertEquals(beforeStatus, controller.status())
        assertEquals(beforeCount, host.switches.size)
    }

    @Test
    fun hostRefusalLeavesGenerationAndSelectedBackendUnchanged() {
        val host = FakeHost(spatialAvailable = true, acceptSwitches = true)
        val controller = RealtimeSuperResolutionController(host)

        assertTrue(controller.select(BackendPreference.Explicit(RealtimeSRBackends.CUNNY)) is RealtimeSRSelectionOutcome.Applied)
        val before = controller.status()
        host.acceptSwitches = false

        assertTrue(controller.select(BackendPreference.Explicit(RealtimeSRBackends.SPATIAL)) is RealtimeSRSelectionOutcome.Rejected)
        assertEquals(before, controller.status())
    }
}
