/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.voiceeffects.VoiceEffectsClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Platform audio owner directly backed by [VoiceEffectsClient] (plus live voice & walkie tabs). */
internal class VoiceEffectsHost(private val activity: ComponentActivity) :
    VoiceEffectsDemoActions, LiveVoiceOwner, WalkieOwner {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val walkieLink = AndroidWalkieLink(activity)
    private val walkieAudio = AndroidWalkieAudio(activity)
    override val walkieController: WalkieController = WalkieController(walkieLink, walkieAudio)

    private val liveAudio: RealtimeVoiceAudio = RealtimeVoiceAudio(
        activity.applicationContext,
        Handler(Looper.getMainLooper()),
        object : RealtimeVoiceAudio.Events {
            override fun onBeforeStart(): Boolean =
                foreground && !destroyed && model.state.controlsEnabled &&
                    recorder == null && capture == null && player == null &&
                    exportReference == null && !copyingExport
            override fun onPermissionNeeded(id: Long) {
                livePermission.launch(Manifest.permission.RECORD_AUDIO)
            }
            override fun onReady(id: Long) { liveSession.ready(id) }
            override fun onEnded(id: Long, message: String) { liveSession.ended(id, message) }
            override fun onRouteLabel(label: String, headphonesAvailable: Boolean) {
                liveSession.route(if (headphonesAvailable) LiveDestination.HEADPHONES else LiveDestination.BUILTIN_SPEAKER)
            }
        },
    )
    override val liveSession: RealtimeVoiceSession = RealtimeVoiceSession(liveAudio)

    private val livePermission = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted && foreground && !destroyed) liveSession.refresh()
    }

    private val inputs = mutableMapOf<String, File>()
    val model: VoiceEffectsViewModel = VoiceEffectsViewModel(
        client = VoiceEffectsClient.create(
            context = OnDeviceAIContext(activity.applicationContext),
            outputDirPath = File(activity.cacheDir, "voice-output-${UUID.randomUUID()}").absolutePath,
        ),
        resolveInputPath = { ref -> inputs[ref]?.absolutePath },
    )

    private var destroyed = false
    private var foreground = false
    private var recorder: AudioRecord? = null
    private var capture: Job? = null
    private val capturing = AtomicBoolean(false)
    private var player: MediaPlayer? = null
    private var playingReference: String? = null
    private var playbackIsOutput = false
    private var focus: AudioFocusRequest? = null
    private var exportReference: String? = null
    private var copyingExport = false
    private var inputTicket = 0L
    private var pendingTicket: Long? = null
    private val audio by lazy { activity.getSystemService(android.content.Context.AUDIO_SERVICE) as AudioManager }

    private val picker = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val ticket = pendingTicket
        pendingTicket = null
        if (ticket == null || ticket != inputTicket) return@registerForActivityResult
        if (uri == null) { model.setImporting(false); return@registerForActivityResult }
        scope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    val bytes = activity.contentResolver.openInputStream(uri)?.use(VoiceEffectsWave::normalize) ?: error("input")
                    newInput(bytes)
                }
                if (destroyed || ticket != inputTicket) withContext(Dispatchers.IO) { file.delete() }
                else installInput(file, "导入 WAV")
            } catch (_: Exception) {
                if (!destroyed && ticket == inputTicket) model.inputFailed("unsupportedOrInvalidWav")
            } finally {
                if (ticket == inputTicket) model.setImporting(false)
            }
        }
    }

    private val permission = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val ticket = pendingTicket
        pendingTicket = null
        if (ticket == null || ticket != inputTicket) return@registerForActivityResult
        if (granted && foreground && !destroyed) beginCapture(ticket)
        else { model.setImporting(false); model.inputFailed("microphonePermissionDenied") }
    }

    private val exporter = activity.registerForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { uri ->
        val reference = exportReference ?: return@registerForActivityResult
        if (uri == null) { finishExport(reference); return@registerForActivityResult }
        val path = model.outputPath(reference) ?: run { finishExport(reference); return@registerForActivityResult }
        copyingExport = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    File(path).inputStream().use { src ->
                        checkNotNull(activity.contentResolver.openOutputStream(uri)).use { dst -> src.copyTo(dst) }
                    }
                }
            } catch (_: Exception) {
                if (!destroyed) model.inputFailed("audioExportFailed")
            } finally {
                copyingExport = false
                finishExport(reference)
            }
        }
    }

    init {
        walkieLink.controller = walkieController
        walkieAudio.controller = walkieController
        scope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    activity.assets.open("OpenVoice/original.wav").use { newInput(it.readBytes()) }
                }
                if (destroyed) file.delete() else model.setExample(registerInput(file))
            } catch (_: Exception) {
                // Example asset is optional for KMP preset demo.
            }
        }
    }

    fun foreground() {
        if (destroyed) return
        foreground = true
        liveAudio.attach()
        walkieController.resumeForForeground()
        if (model.state.inputReference == null && model.state.exampleReference != null) model.useExample()
    }

    fun background() {
        foreground = false
        stopPlayback()
        stopCapture()
        model.cancel()
        liveAudio.release()
        walkieController.suspendForBackground()
    }

    fun close() {
        destroyed = true
        inputTicket++
        liveAudio.close()
        walkieController.leave()
        stopPlayback()
        stopCapture()
        model.setRecording(false)
        if (!copyingExport) exportReference?.let(::finishExport)
        model.close()
        inputs.values.toList().forEach { runCatching { it.delete() } }
        inputs.clear()
    }

    override fun useExample() = model.useExample()

    override fun selectAudioFile() {
        if (!model.state.controlsEnabled || pendingTicket != null || capture != null) return
        val ticket = ++inputTicket
        pendingTicket = ticket
        model.setImporting(true)
        try { picker.launch(arrayOf("audio/wav", "audio/x-wav", "audio/wave")) }
        catch (_: Exception) { pendingTicket = null; model.setImporting(false); model.inputFailed("audioPickerUnavailable") }
    }

    override fun startRecording() {
        if (!foreground || !model.state.controlsEnabled || pendingTicket != null || capture != null) return
        val ticket = ++inputTicket
        pendingTicket = ticket
        model.setImporting(true)
        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            pendingTicket = null
            beginCapture(ticket)
        } else {
            try { permission.launch(Manifest.permission.RECORD_AUDIO) }
            catch (_: Exception) { pendingTicket = null; model.setImporting(false); model.inputFailed("microphonePermissionDenied") }
        }
    }

    @Suppress("MissingPermission")
    private fun beginCapture(ticket: Long) {
        model.setImporting(false)
        if (!foreground || destroyed || ticket != inputTicket || capture != null) return
        stopPlayback()
        if (!takeFocus()) { model.inputFailed("audioInUse"); return }
        try {
            val minBuf = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = AudioRecord(MediaRecorder.AudioSource.MIC, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, 4096))
            recorder = rec
            check(rec.state == AudioRecord.STATE_INITIALIZED)
            rec.startRecording()
            capturing.set(true)
            model.setRecording(true)
            capture = scope.launch {
                try {
                    val file = withContext(Dispatchers.IO) {
                        val pcm = ByteArrayOutputStream()
                        val buf = ShortArray(2048)
                        val limit = 16000 * 2 * 30
                        while (capturing.get() && pcm.size() < limit) {
                            val count = rec.read(buf, 0, minOf(buf.size, (limit - pcm.size()) / 2), AudioRecord.READ_BLOCKING)
                            if (count <= 0) break
                            for (i in 0 until count) {
                                val s = buf[i].toInt()
                                pcm.write(s and 0xff)
                                pcm.write((s shr 8) and 0xff)
                            }
                        }
                        newInput(pcm16ToWav(16000, pcm.toByteArray()))
                    }
                    if (!destroyed && ticket == inputTicket) installInput(file, "录音")
                    else file.delete()
                } catch (_: Exception) {
                    if (!destroyed) model.inputFailed("audioRecordFailed")
                } finally {
                    capturing.set(false)
                    runCatching { rec.stop() }
                    runCatching { rec.release() }
                    recorder = null
                    capture = null
                    model.setRecording(false)
                    if (player == null) releaseFocus()
                }
            }
        } catch (_: Exception) {
            stopCapture()
            model.inputFailed("audioRecordFailed")
        }
    }

    override fun stopRecording() {
        capturing.set(false)
    }

    private fun stopCapture() {
        capturing.set(false)
        capture?.cancel()
    }

    override fun playOriginal() {
        val ref = model.state.inputReference ?: return
        val path = inputs[ref]?.absolutePath ?: return
        playFile(path, ref, isOutput = false)
    }

    override fun playResult(reference: String) {
        val path = model.outputPath(reference) ?: return
        if (!model.holdOutput(reference)) return
        playFile(path, reference, isOutput = true)
    }

    private fun playFile(path: String, reference: String, isOutput: Boolean) {
        if (!foreground || destroyed) {
            if (isOutput) model.endOutputUse(reference)
            return
        }
        stopPlayback()
        if (!takeFocus()) {
            if (isOutput) model.endOutputUse(reference)
            model.inputFailed("audioInUse")
            return
        }
        playingReference = reference
        playbackIsOutput = isOutput
        model.setMediaBusy(true)
        try {
            player = MediaPlayer().apply {
                setDataSource(path)
                setOnPreparedListener { if (player === it) it.start() }
                setOnCompletionListener { if (player === it) stopPlayback() }
                setOnErrorListener { failed, _, _ ->
                    if (player === failed) { stopPlayback(); model.inputFailed("audioPlaybackFailed") }
                    true
                }
                prepareAsync()
            }
        } catch (_: Exception) {
            stopPlayback()
            model.inputFailed("audioPlaybackFailed")
        }
    }

    override fun stopPlayback() {
        player?.let { active -> player = null; runCatching { active.release() } }
        if (playbackIsOutput) {
            playingReference?.let(model::endOutputUse)
            playbackIsOutput = false
        }
        playingReference = null
        if (exportReference == null) model.setMediaBusy(false)
        if (capture == null) releaseFocus()
    }

    override fun exportAudio(reference: String) {
        if (!model.state.controlsEnabled || !model.holdOutput(reference)) return
        stopPlayback()
        exportReference = reference
        model.setMediaBusy(true)
        try { exporter.launch("voice-effect.wav") }
        catch (_: Exception) { finishExport(reference); model.inputFailed("audioExportFailed") }
    }

    private fun finishExport(reference: String) {
        model.endOutputUse(reference)
        if (exportReference == reference) exportReference = null
        model.setMediaBusy(false)
    }

    override fun clearVoiceInput() {
        val old = model.state.inputReference
        model.clearInput()
        if (old != null && old != model.state.exampleReference) {
            inputs.remove(old)?.delete()
        }
    }

    override fun readVoiceWave(reference: String, reply: VoiceWaveReply) {
        reply.ready(null)
    }

    override fun playVoiceAt(reference: String, fraction: Float) = Unit
    override fun playbackFraction(reference: String): Float = 0f

    override fun leavePage() {
        foreground = false
        inputTicket++
        liveAudio.release()
        walkieController.leave()
        stopPlayback()
        stopCapture()
        model.setRecording(false)
        model.setImporting(false)
        releaseFocus()
        model.leavePage()
    }

    val idle: Boolean get() = model.state.controlsEnabled && model.state.pendingReleases == 0 && capture == null && !copyingExport && !liveSession.busy

    private fun takeFocus(): Boolean {
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setOnAudioFocusChangeListener { if (it < 0) { stopPlayback(); stopCapture() } }
            .build()
        val granted = audio.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (granted) focus = req else audio.abandonAudioFocusRequest(req)
        return granted
    }

    private fun releaseFocus() {
        focus?.let { audio.abandonAudioFocusRequest(it) }
        focus = null
    }

    private fun pcm16ToWav(sampleRate: Int, pcm: ByteArray): ByteArray {
        val header = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + pcm.size)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1)
        header.putShort(1)
        header.putInt(sampleRate)
        header.putInt(sampleRate * 2)
        header.putShort(2)
        header.putShort(16)
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(pcm.size)
        return header.array() + pcm
    }

    private fun newInput(bytes: ByteArray): File {
        val dir = File(activity.cacheDir, "voice-input")
        check(dir.isDirectory || dir.mkdirs())
        val file = File.createTempFile("input-", ".wav", dir)
        file.outputStream().use { it.write(bytes) }
        return file
    }

    private fun installInput(file: File, name: String) {
        val old = model.state.inputReference
        model.selectInput(registerInput(file), name)
        if (old != null && old != model.state.exampleReference) inputs.remove(old)?.delete()
    }

    private fun registerInput(file: File): String {
        val ref = "input-${UUID.randomUUID()}"
        inputs[ref] = file
        return ref
    }
}
