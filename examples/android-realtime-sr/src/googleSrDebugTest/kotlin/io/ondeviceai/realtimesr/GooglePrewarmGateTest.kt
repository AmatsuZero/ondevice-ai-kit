package io.ondeviceai.realtimesr

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GooglePrewarmGateTest {
    private val maxDriftUs = 50_000L
    private val maxAgeNs = 100_000_000L
    private val nowNs = 5_000_000_000L

    @Test
    fun showsOnlyAfterFreshTextureObservationFollowingMatchedCallback() {
        val gate = GooglePrewarmGate(maxDriftUs, maxAgeNs)
        val token = gate.begin()
        val callbackNs = nowNs - 20_000_000L
        gate.onProcessed(token, 1_000_000L, callbackNs)

        assertFalse(gate.tryShow(token, callbackNs, nowNs, 1_000_000L, contentValid = true))
        assertFalse(gate.tryShow(token, callbackNs + 1L, nowNs, 1_100_001L, contentValid = true))
        assertTrue(gate.tryShow(token, callbackNs + 1L, nowNs, 1_050_000L, contentValid = true))
        assertTrue(gate.isGoogleVisible)
        assertFalse(gate.tryShow(token, callbackNs + 2L, nowNs, 1_000_000L, contentValid = true))
    }

    @Test
    fun rejectsZeroOrInvalidTextureAndStaleOrFutureObservations() {
        val gate = GooglePrewarmGate(maxDriftUs, maxAgeNs)
        val token = gate.begin()
        val callbackNs = nowNs - 20_000_000L
        gate.onProcessed(token, 2_000_000L, callbackNs)

        assertFalse(gate.tryShow(token, 0L, nowNs, 2_000_000L, contentValid = true))
        assertFalse(gate.tryShow(token, callbackNs + 1L, nowNs, 2_000_000L, contentValid = false))
        assertFalse(gate.tryShow(token, nowNs - maxAgeNs - 1L, nowNs, 2_000_000L, contentValid = true))
        assertFalse(gate.tryShow(token, nowNs + 1L, nowNs, 2_000_000L, contentValid = true))
        assertFalse(gate.tryShow(token, callbackNs + 1L, callbackNs - 1L, 2_000_000L, contentValid = true))
    }

    @Test
    fun newRequestAndInvalidationRejectOldCallbacksAndClearVisibility() {
        val gate = GooglePrewarmGate(maxDriftUs, maxAgeNs)
        val first = gate.begin()
        gate.onProcessed(first, 3_000_000L, nowNs - 10L)
        assertTrue(gate.tryShow(first, nowNs - 5L, nowNs, 3_000_000L, contentValid = true))

        val second = gate.begin()
        assertFalse(gate.isGoogleVisible)
        gate.onProcessed(first, 3_000_000L, nowNs - 10L)
        assertFalse(gate.tryShow(first, nowNs - 1L, nowNs, 3_000_000L, contentValid = true))
        assertFalse(gate.tryShow(second, nowNs - 1L, nowNs, 3_000_000L, contentValid = true))

        gate.onProcessed(second, 3_000_000L, nowNs - 10L)
        gate.invalidate()
        assertFalse(gate.isGoogleVisible)
        assertFalse(gate.tryShow(second, nowNs - 1L, nowNs, 3_000_000L, contentValid = true))
    }
}
