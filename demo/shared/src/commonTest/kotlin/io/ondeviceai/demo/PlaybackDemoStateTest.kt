package io.ondeviceai.demo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaybackDemoStateTest {
    @Test fun readsHostOwnedPlaybackAndSrState() {
        val requestedBackend = "vendor-future-sr-2027"
        val actualBackend = "experimental-tile-sr"
        val backends = listOf(
            DemoPlaybackBackend(requestedBackend, "Future SR"),
            DemoPlaybackBackend(actualBackend, "Tile SR"),
        )
        val player = object : PlaybackEnhancementDemoActions {
            override val playerAvailable = true
            override val playerDescription = "player"
            override val hasVideo = true
            override val isPlaying = true
            override val inputName = "clip.mp4"
            override val playbackStatus = "playing"
            override fun openPlayer() = Unit
        }
        val sr = object : RealtimeSRDemoActions {
            override val availableBackends = backends
            override val selectedBackendId = requestedBackend
            override val presentation = DemoPlaybackPresentation(actualBackend)
            override val fallbackToOriginal = true
            override fun selectBackend(backendId: String?) = true
        }
        val state = PlaybackDemoState.read(player, sr)
        assertTrue(state.hasVideo)
        assertTrue(state.isPlaying)
        assertEquals("clip.mp4", state.inputName)
        assertEquals("playing", state.status)
        assertEquals(backends, state.availableBackends)
        assertEquals(requestedBackend, state.selectedBackendId)
        assertEquals(DemoPlaybackPresentation(actualBackend), state.presentation)
        assertTrue(state.fallbackToOriginal)
    }

    @Test fun absentPresentationIsDistinctFromConfirmedOriginal() {
        val sr = object : RealtimeSRDemoActions {
            override val availableBackends = emptyList<DemoPlaybackBackend>()
            override val selectedBackendId = null
            override val presentation = null
            override val fallbackToOriginal = false
            override fun selectBackend(backendId: String?) = true
        }
        val state = PlaybackDemoState.read(null, sr)
        assertNull(state.presentation)
        assertNull(state.selectedBackendId)
        assertTrue(state.availableBackends.isEmpty())
        assertFalse(state.fallbackToOriginal)

        val original = object : RealtimeSRDemoActions {
            override val availableBackends = listOf(DemoPlaybackBackend("custom-sr", "Custom SR"))
            override val selectedBackendId = "custom-sr"
            override val presentation = DemoPlaybackPresentation(null)
            override val fallbackToOriginal = true
            override fun selectBackend(backendId: String?) = true
        }
        val originalState = PlaybackDemoState.read(null, original)
        assertEquals(DemoPlaybackPresentation(null), originalState.presentation)
        assertNull(originalState.presentation?.backendId)
        assertEquals("custom-sr", originalState.selectedBackendId)
        assertTrue(originalState.fallbackToOriginal)
    }

    @Test fun missingHostDefaultsToSafeEmptyState() {
        val state = PlaybackDemoState.read(null, null)
        assertFalse(state.hasVideo)
        assertFalse(state.isPlaying)
        assertTrue(state.availableBackends.isEmpty())
        assertNull(state.selectedBackendId)
        assertNull(state.presentation)
        assertFalse(state.fallbackToOriginal)
    }
}
