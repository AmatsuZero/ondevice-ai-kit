package io.ondeviceai.realtimesr

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.realtimesr.RealtimeSRBackends
import io.ondeviceai.kmp.realtimesr.RealtimeSRStatus
import org.junit.Assert.*
import org.junit.Test

class PlaybackOpenStateTest {
    @Test fun directFallbackPreservesRequestWithoutInventingPresentation() {
        val state = PlaybackOpenState()
        assertTrue(state.opened(state.begin(), direct = true))
        val pending = RealtimeSRStatus(
            enabled = true,
            activePreference = BackendPreference.Explicit(RealtimeSRBackends.CUNNY),
            preferredBackendId = RealtimeSRBackends.CUNNY,
            preferredEngineFamily = RealtimeSRBackends.FAMILY_CUNNY,
            preferredKind = CapabilityProviderKind.SHADER,
            presentedBackendId = null,
            fellBackToOriginal = false,
            generation = 1L,
        )
        for (mode in listOf(PlaybackMode.AUTO, PlaybackMode.CUNNY, PlaybackMode.SPATIAL)) {
            val actual = state.status(mode, pending)
            assertTrue("$mode must report direct-original fallback", actual.fellBackToOriginal)
            assertNull(actual.presentedBackendId)
            assertEquals(RealtimeSRBackends.CUNNY, actual.preferredBackendId)
        }
        assertFalse(state.status(PlaybackMode.ORIGINAL, pending).fellBackToOriginal)
    }

    @Test fun onlyCurrentSuccessfulOpenClearsPreviousFailure() {
        val state = PlaybackOpenState()
        val failed = state.begin()
        assertTrue(state.failed(failed, "decoder failed"))
        val retry = state.begin()
        assertEquals("decoder failed", state.error)
        assertFalse(state.opened(failed, direct = true))
        assertEquals("decoder failed", state.error)
        assertTrue(state.opened(retry, direct = false))
        assertNull(state.error)
        assertFalse(state.failed(failed, "late failure"))
        assertNull(state.error)
    }

    @Test fun reopeningOrLeavingInvalidatesDirectRouteAndLateResults() {
        val state = PlaybackOpenState()
        val first = state.begin()
        state.opened(first, direct = true)
        val pending = RealtimeSRStatus(
            enabled = true,
            activePreference = BackendPreference.Explicit(RealtimeSRBackends.SPATIAL),
            preferredBackendId = RealtimeSRBackends.SPATIAL,
            preferredEngineFamily = RealtimeSRBackends.FAMILY_SPATIAL,
            preferredKind = CapabilityProviderKind.SHADER,
            presentedBackendId = null,
            fellBackToOriginal = false,
            generation = 1L,
        )
        val second = state.begin()
        assertFalse(state.status(PlaybackMode.SPATIAL, pending).fellBackToOriginal)
        state.failed(second, "failure")
        state.reset()
        assertFalse(state.opened(second, direct = true))
        assertFalse(state.failed(second, "late error"))
        assertNull(state.error)
        assertFalse(state.status(PlaybackMode.SPATIAL, pending).fellBackToOriginal)
    }

    @Test fun rendererRouteRetainsRealFrameFallbackAndPresentation() {
        val state = PlaybackOpenState()
        state.opened(state.begin(), direct = false)
        val confirmed = RealtimeSRStatus(
            enabled = true,
            activePreference = BackendPreference.Explicit(RealtimeSRBackends.SPATIAL),
            preferredBackendId = RealtimeSRBackends.SPATIAL,
            preferredEngineFamily = RealtimeSRBackends.FAMILY_SPATIAL,
            preferredKind = CapabilityProviderKind.SHADER,
            presentedBackendId = null,
            fellBackToOriginal = true,
            generation = 2L,
        )
        assertEquals(confirmed, state.status(PlaybackMode.SPATIAL, confirmed))
    }
}
