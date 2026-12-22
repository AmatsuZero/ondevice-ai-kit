package io.ondeviceai.demo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaybackDemoStateTest {
    @Test fun readsHostOwnedPlaybackAndSrState() {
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
            override val supportedModes = listOf(DemoRealtimeSRMode.ORIGINAL, DemoRealtimeSRMode.CUNNY, DemoRealtimeSRMode.SPATIAL)
            override val selectedMode = DemoRealtimeSRMode.CUNNY
            override val presentedMode = DemoRealtimeSRMode.SPATIAL
            override val fallbackToOriginal = true
            override fun selectMode(mode: DemoRealtimeSRMode) = true
        }
        val state = PlaybackDemoState.read(player, sr)
        assertTrue(state.hasVideo)
        assertTrue(state.isPlaying)
        assertEquals("clip.mp4", state.inputName)
        assertEquals("playing", state.status)
        assertEquals(listOf(DemoRealtimeSRMode.ORIGINAL, DemoRealtimeSRMode.CUNNY, DemoRealtimeSRMode.SPATIAL), state.supportedModes)
        assertEquals(DemoRealtimeSRMode.CUNNY, state.selectedMode)
        assertEquals(DemoRealtimeSRMode.SPATIAL, state.presentedMode)
        assertTrue(state.fallbackToOriginal)
    }

    @Test fun missingHostDefaultsToSafeEmptyState() {
        val state = PlaybackDemoState.read(null, null)
        assertFalse(state.hasVideo)
        assertFalse(state.isPlaying)
        assertTrue(state.supportedModes.isEmpty())
        assertFalse(state.fallbackToOriginal)
    }
}
