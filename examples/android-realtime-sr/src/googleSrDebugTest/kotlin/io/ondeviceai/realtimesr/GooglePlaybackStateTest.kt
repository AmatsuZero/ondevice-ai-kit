package io.ondeviceai.realtimesr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GooglePlaybackStateTest {
    @Test
    fun moduleNotReadyReturnsToOriginalWithoutLosingSnapshot() {
        val state = GooglePlaybackState()
        state.sourceOrSurfaceChanged()
        val snapshot = GooglePlaybackState.Snapshot(3_210_000L, true)
        val token = requireNotNull(state.requestGoogle(snapshot))

        assertEquals(snapshot, state.moduleNotReady(token))
        assertEquals(GooglePlaybackState.Route.ORIGINAL, state.view().route)
        assertFalse(state.view().googleRequested)
    }

    @Test
    fun decoderFailurePreservesPositionAndPlayIntentForOriginalRecovery() {
        val state = GooglePlaybackState()
        state.sourceOrSurfaceChanged()
        val snapshot = GooglePlaybackState.Snapshot(8_765_000L, false)
        val token = requireNotNull(state.requestGoogle(snapshot))
        assertTrue(state.decoderConnected(token))

        assertEquals(snapshot, state.decoderFailed(token))
        assertEquals(GooglePlaybackState.Route.ORIGINAL, state.view().route)
    }

    @Test
    fun newRequestDoesNotInvalidateTheCurrentOriginalSource() {
        val state = GooglePlaybackState()
        val sourceToken = state.sourceOrSurfaceChanged()
        requireNotNull(state.requestGoogle(GooglePlaybackState.Snapshot(0L, true)))

        assertTrue(state.isSourceCurrent(sourceToken))
    }

    @Test
    fun cancellingGoogleWhileOriginalStillOwnsTheSurfaceKeepsOriginalCallbacksValid() {
        val state = GooglePlaybackState()
        val sourceToken = state.sourceOrSurfaceChanged()
        val request = requireNotNull(
            state.requestGoogle(GooglePlaybackState.Snapshot(2_000_000L, false))
        )

        state.useOriginal()

        assertTrue(state.isSourceCurrent(sourceToken))
        assertFalse(state.isRequestCurrent(request))
        assertFalse(state.decoderConnected(request))
        assertNull(state.decoderFailed(request))
        assertEquals(GooglePlaybackState.Route.ORIGINAL, state.view().route)
    }

    @Test
    fun lateCallbackAfterCloseIsIgnored() {
        val state = GooglePlaybackState()
        state.sourceOrSurfaceChanged()
        val token = requireNotNull(state.requestGoogle(GooglePlaybackState.Snapshot(0L, true)))
        assertTrue(state.decoderConnected(token))
        state.close()

        assertFalse(state.callbackReceived(token))
        assertNull(state.decoderFailed(token))
        assertEquals(GooglePlaybackState.Route.CLOSED, state.view().route)
    }
}
