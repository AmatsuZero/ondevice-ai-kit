package io.ondeviceai.realtimesr

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.realtimesr.RealtimeSRBackends
import io.ondeviceai.kmp.realtimesr.RealtimeSRRendererHost
import io.ondeviceai.kmp.realtimesr.RealtimeSRSelectionOutcome
import io.ondeviceai.kmp.realtimesr.RealtimeSuperResolutionController
import org.junit.Assert.*
import org.junit.Test

class PresentationPolicyTest {
    private class FakeRendererHost(
        var backends: List<CapabilityBackendInfo>,
    ) : RealtimeSRRendererHost {
        val switches = mutableListOf<Pair<String?, Long>>()
        var acceptSwitches = true
        override fun registeredBackends(): List<CapabilityBackendInfo> = backends
        override fun applyBackend(backendId: String?, generation: Long): Boolean {
            if (!acceptSwitches) return false
            switches += backendId to generation
            return true
        }
    }

    private fun backend(id: String, family: String, kind: CapabilityProviderKind) = CapabilityBackendInfo(
        backendId = id,
        engineFamily = family,
        kind = kind,
        status = CapabilityStatus.AVAILABLE,
        unavailableReason = null,
        minimumOS = "26",
        offline = true,
    )

    @Test
    fun rapidSwitchesDiscardStaleGenerationAndOutOfOrderOrdinals() {
        val host = FakeRendererHost(
            listOf(
                backend(RealtimeSRBackends.CUNNY, RealtimeSRBackends.FAMILY_CUNNY, CapabilityProviderKind.SHADER),
                backend(RealtimeSRBackends.SPATIAL, RealtimeSRBackends.FAMILY_SPATIAL, CapabilityProviderKind.SHADER),
            ),
        )
        val controller = RealtimeSuperResolutionController(host)

        val g1 = (controller.select(BackendPreference.Explicit(RealtimeSRBackends.CUNNY)) as RealtimeSRSelectionOutcome.Applied).generation
        assertTrue(controller.reportPresented(g1, 2L, null, true))
        assertTrue(controller.status().fellBackToOriginal)
        assertTrue(controller.reportPresented(g1, 3L, RealtimeSRBackends.CUNNY, true))
        assertEquals(RealtimeSRBackends.CUNNY, controller.status().presentedBackendId)
        assertFalse(controller.status().fellBackToOriginal)

        assertFalse(controller.reportPresented(g1, 1L, null, true))
        assertEquals(RealtimeSRBackends.CUNNY, controller.status().presentedBackendId)

        val g2 = (controller.select(BackendPreference.Explicit(RealtimeSRBackends.SPATIAL)) as RealtimeSRSelectionOutcome.Applied).generation
        assertTrue(g2 > g1)
        assertFalse(controller.reportPresented(g1, 9L, RealtimeSRBackends.CUNNY, true))
        assertNull(controller.status().presentedBackendId)

        val g3 = (controller.disable() as RealtimeSRSelectionOutcome.Disabled).generation
        assertTrue(g3 > g2)
        assertFalse(controller.reportPresented(g2, 0L, RealtimeSRBackends.SPATIAL, true))
        assertTrue(controller.reportPresented(g3, 0L, null, false))
        assertFalse(controller.status().enabled)
        assertFalse(controller.status().fellBackToOriginal)
    }

    @Test
    fun fallbackTracksPresentedOriginalNotPerFrameRequest() {
        val host = FakeRendererHost(
            listOf(backend(RealtimeSRBackends.CUNNY, RealtimeSRBackends.FAMILY_CUNNY, CapabilityProviderKind.SHADER)),
        )
        val controller = RealtimeSuperResolutionController(host)
        val g = (controller.select(BackendPreference.ByKind(CapabilityProviderKind.SHADER)) as RealtimeSRSelectionOutcome.Applied).generation
        assertTrue(controller.reportPresented(g, 0L, null, false))
        assertTrue(controller.status().fellBackToOriginal)
        assertNull(controller.status().presentedBackendId)

        assertTrue(controller.reportPresented(g, 1L, RealtimeSRBackends.CUNNY, true))
        assertEquals(RealtimeSRBackends.CUNNY, controller.status().presentedBackendId)
        assertFalse(controller.status().fellBackToOriginal)
    }
}
