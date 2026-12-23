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
            DemoPlaybackBackend(requestedBackend, "Future SR", available = true),
            DemoPlaybackBackend(actualBackend, "Tile SR", available = false),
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
            override val availableBackends = listOf(DemoPlaybackBackend("custom-sr", "Custom SR", available = true))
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
        assertFalse(state.canSelect(null))
        assertFalse(state.canSelect("vendor-future-sr-2027"))
    }

    @Test fun canSelectGuardsSourcePlayingAvailabilityUnknownAndFutureIds() {
        val futureAvailableId = "vendor-future-sr-2027"
        val disabledId = "future-disabled-sr"
        val unknownId = "unregistered-sr"
        val candidates = listOf(
            DemoPlaybackBackend(futureAvailableId, "Future SR", available = true),
            DemoPlaybackBackend(disabledId, "Disabled SR", available = false),
        )

        fun stateFor(hasVideo: Boolean, isPlaying: Boolean) = PlaybackDemoState(
            hasVideo = hasVideo,
            isPlaying = isPlaying,
            inputName = if (hasVideo) "clip.mp4" else null,
            status = "status",
            availableBackends = candidates,
            selectedBackendId = null,
            presentation = null,
            fallbackToOriginal = false,
        )

        val noSource = stateFor(hasVideo = false, isPlaying = false)
        assertFalse(noSource.canSelect(null))
        assertFalse(noSource.canSelect(futureAvailableId))
        assertFalse(noSource.canSelect(disabledId))
        assertFalse(noSource.canSelect(unknownId))

        val playing = stateFor(hasVideo = true, isPlaying = true)
        assertFalse(playing.canSelect(null))
        assertFalse(playing.canSelect(futureAvailableId))
        assertFalse(playing.canSelect(disabledId))
        assertFalse(playing.canSelect(unknownId))

        val paused = stateFor(hasVideo = true, isPlaying = false)
        assertTrue(paused.canSelect(null))
        assertTrue(paused.canSelect(futureAvailableId))
        assertFalse(paused.canSelect(disabledId))
        assertFalse(paused.canSelect(unknownId))
    }
}
