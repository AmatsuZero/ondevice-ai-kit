/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import io.ondeviceai.kmp.speech.SpeechCapability
import io.ondeviceai.kmp.speech.SpeechClient
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/** One system prompt, with its result delivered to the latest admitted logical retry. */
internal class SpeechPermissionGate(private val launch: () -> Unit) {
    private var inFlight = false
    private var reply: ((Boolean) -> Unit)? = null
    fun request(callback: (Boolean) -> Unit) {
        reply = callback
        if (!inFlight) { inFlight = true; launch() }
    }
    fun complete(granted: Boolean) {
        inFlight = false
        val callback = reply
        reply = null
        callback?.invoke(granted)
    }
    fun clear() { reply = null }
}

/** Owns Demo speech permissions, audio picker, and [SpeechViewModel] lifecycle. */
class SpeechHost(
    client: SpeechClient,
    private val hasPermission: () -> Boolean,
    private val requestPermission: ((Boolean) -> Unit) -> Unit,
    private val openSettings: () -> Unit,
    override val asrResources: AsrResourceHost? = null,
    private val launchAudioPicker: (((String?, String?, Boolean) -> Unit) -> Unit)? = null,
    supportsFileInput: Boolean = false,
    mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    workDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : SpeechDemoActions, SpeechAsrResourceProvider {
    val model = SpeechViewModel(
        client = client,
        resolveAudioPath = { it },
        supportsFileInput = supportsFileInput,
        supportsMicrophoneInput = true,
        mainDispatcher = mainDispatcher,
        workDispatcher = workDispatcher,
    )
    private var closed = false
    private var foreground = true
    private var permissionGeneration = 0L
    private var pendingAudioPicker: ((String?, String?, Boolean) -> Unit)? = null

    val canManageAsrResources: Boolean
        get() = !closed && foreground && model.state.controlsEnabled

    fun onForeground() {
        if (!closed) {
            foreground = true
            model.refreshBackends(SpeechCapability.TTS)
            model.refreshBackends(SpeechCapability.ASR)
        }
    }

    fun onBackground() {
        foreground = false
        permissionGeneration++
        asrResources?.cancel()
        model.background()
    }

    fun close() {
        closed = true
        permissionGeneration++
        pendingAudioPicker = null
        model.close()
    }

    override fun ensureMicrophonePermission(onResult: (Boolean) -> Unit) {
        if (closed || !foreground) return
        if (hasPermission()) {
            onResult(true)
            return
        }
        val gen = permissionGeneration
        requestPermission { granted ->
            if (!closed && foreground && permissionGeneration == gen) onResult(granted)
        }
    }

    override fun selectAudioFile() {
        if (closed || pendingAudioPicker != null) return
        if (!foreground || asrResources?.state?.busy == true || !model.state.controlsEnabled) {
            model.inputFailed()
            return
        }
        val launch = launchAudioPicker ?: run {
            model.inputFailed()
            return
        }
        lateinit var reply: (String?, String?, Boolean) -> Unit
        reply = pickerReply@{ reference, displayName, failed ->
            if (pendingAudioPicker !== reply) return@pickerReply
            pendingAudioPicker = null
            if (failed) {
                model.inputFailed()
                return@pickerReply
            }
            if (reference == null) return@pickerReply
            if (closed || asrResources?.state?.busy == true || !model.state.controlsEnabled || !reference.startsWith("content://")) {
                model.inputFailed()
                return@pickerReply
            }
            model.selectAudio(reference, displayName)
        }
        pendingAudioPicker = reply
        try {
            launch(reply)
        } catch (_: Exception) {
            if (pendingAudioPicker === reply) pendingAudioPicker = null
            model.inputFailed()
        }
    }

    override fun clearAudioFile() {
        if (!closed) model.selectAudio(null, null)
    }

    override fun openSpeechSettings() {
        if (!closed) openSettings()
    }

    override fun leavePage() {
        permissionGeneration++
        pendingAudioPicker = null
        model.leavePage()
    }
}
