/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import android.content.Context
import android.net.Uri
import android.view.SurfaceHolder
import android.view.SurfaceView
import io.ondeviceai.realtimesr.PlaybackMode
import io.ondeviceai.realtimesr.RealtimePlaybackSession

/** CMP owns navigation/controls; the reused native session owns decoding, pixels and presentation. */
class PlaybackEnhancementHost(context: Context, private val chooseVideo: () -> Unit) :
    PlaybackEnhancementDemoActions, RealtimeSRDemoActions {
    private var active = false
    private var pickerEpoch = 0L
    private val session = RealtimePlaybackSession(context)
    val surfaceView = SurfaceView(context).also { view ->
        view.contentDescription = "实时超分视频画面"
        view.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = session.surfaceCreated(holder.surface)
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = session.surfaceChanged(holder.surface)
            override fun surfaceDestroyed(holder: SurfaceHolder) = session.surfaceDestroyed()
        })
    }
    override val playerAvailable = true
    override val controlsAvailable = true
    override val playerDescription = "默认播放原画。自动、CuNNy 和 Spatial 只对符合条件的片源尝试增强；不符合条件时播放原画。"
    override val hasVideo get() = session.hasVideo
    override val isPlaying get() = session.isPlaying
    override var inputName: String? = null
        private set
    override val playbackStatus get() = session.statusText
    override val supportedModes: List<DemoRealtimeSRMode>
        get() = session.supportedModes.map(::toDemoMode)
    override val selectedMode: DemoRealtimeSRMode
        get() = toDemoMode(session.selectedMode)
    override val presentedMode: DemoRealtimeSRMode?
        get() = if (!session.isPresentationConfirmed) null
        else DemoRealtimeSRMode.fromBackendId(session.srStatus.presentedBackendId)
    override val fallbackToOriginal: Boolean
        get() = session.srStatus.fellBackToOriginal
    val idle get() = !session.cleanupPending
    val selectionEpoch get() = pickerEpoch

    fun enter() { active = true; session.start(); session.resume() }
    fun picked(uri: Uri?, name: String?, epoch: Long) {
        if (!active || epoch != pickerEpoch || uri == null) return
        inputName = name ?: "本地视频"
        session.selectSource(uri)
    }
    override fun openPlayer() { if (active) chooseVideo() }
    override fun togglePlayback() = session.togglePlayback()
    override fun selectMode(mode: DemoRealtimeSRMode): Boolean {
        val playbackMode = when (mode) {
            DemoRealtimeSRMode.ORIGINAL -> PlaybackMode.ORIGINAL
            DemoRealtimeSRMode.AUTO -> PlaybackMode.AUTO
            DemoRealtimeSRMode.CUNNY -> PlaybackMode.CUNNY
            DemoRealtimeSRMode.SPATIAL -> PlaybackMode.SPATIAL
            DemoRealtimeSRMode.SYSTEM, DemoRealtimeSRMode.LITERT -> return false
        }
        return session.selectMode(playbackMode)
    }
    override fun showOriginal() { selectMode(DemoRealtimeSRMode.ORIGINAL) }
    override fun showEnhancedPreview() { selectMode(DemoRealtimeSRMode.AUTO) }
    fun background() { if (active) { session.pause(); session.stop() } }
    fun foreground() { if (active) { session.start(); session.resume() } }
    fun leave() { active = false; pickerEpoch++; inputName = null; session.leave() }
    fun close() { active = false; pickerEpoch++; session.close() }

    private fun toDemoMode(mode: PlaybackMode): DemoRealtimeSRMode = when (mode) {
        PlaybackMode.ORIGINAL -> DemoRealtimeSRMode.ORIGINAL
        PlaybackMode.AUTO -> DemoRealtimeSRMode.AUTO
        PlaybackMode.CUNNY -> DemoRealtimeSRMode.CUNNY
        PlaybackMode.SPATIAL -> DemoRealtimeSRMode.SPATIAL
    }
}
