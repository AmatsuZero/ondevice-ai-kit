package io.ondeviceai.demo

/** Immutable cross-platform UI state. Pixel buffers and textures remain owned by the native host. */
data class PlaybackDemoState(
    val hasVideo: Boolean,
    val isPlaying: Boolean,
    val inputName: String?,
    val status: String,
    val availableBackends: List<DemoPlaybackBackend>,
    val selectedBackendId: String?,
    val presentation: DemoPlaybackPresentation?,
    val fallbackToOriginal: Boolean,
) {
    companion object {
        fun read(player: PlaybackEnhancementDemoActions?, sr: RealtimeSRDemoActions?) = PlaybackDemoState(
            player?.hasVideo == true,
            player?.isPlaying == true,
            player?.inputName,
            player?.playbackStatus ?: "尚未接入播放器",
            sr?.availableBackends?.toList().orEmpty(),
            sr?.selectedBackendId,
            sr?.presentation,
            sr?.fallbackToOriginal == true,
        )
    }
}
