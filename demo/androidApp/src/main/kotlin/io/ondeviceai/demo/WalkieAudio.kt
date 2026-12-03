package io.ondeviceai.demo

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

class AndroidWalkieAudio(val activity: ComponentActivity) : WalkieAudioPort {

    lateinit var controller: WalkieController

    private val main = Handler(Looper.getMainLooper())
    private val audioManager = activity.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val aiExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "WalkieAiWorker").apply { isDaemon = true }
    }

    private val sessionGen = AtomicLong(0L)
    private val txGen = AtomicLong(0L)
    private val rxGen = AtomicLong(0L)

    private var activeTx: TxSession? = null
    private var activeRx: RxSession? = null
    private var focusRequest: AudioFocusRequest? = null
    private var deviceCallbackRegistered = false

    // Accessed exclusively on aiExecutor.
    private var aiHandle: Long = 0L

    private val recordPermissionLauncher = activity.registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (::controller.isInitialized) {
            controller.permissionResult(granted)
        }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (removedDevices.isEmpty()) return
            if (activeTx == null && activeRx == null) return
            val relevantRemoved = removedDevices.any { dev ->
                when (dev.type) {
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_USB_HEADSET,
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    AudioDeviceInfo.TYPE_BLE_HEADSET -> true
                    else -> false
                }
            }
            if (relevantRemoved) {
                failActiveSessions("Audio route lost")
            }
        }
    }

    override fun canRecord(): Boolean {
        return activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    override fun requestRecord() {
        recordPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    override fun prepareAi() {
        val gen = sessionGen.get()
        aiExecutor.execute {
            if (sessionGen.get() != gen) return@execute
            if (aiHandle != 0L) {
                postAiPrepared(gen, true, "")
                return@execute
            }
            var handle = 0L
            var errorReason = "AI voice engine unavailable"
            try {
                val assetsPath = OpenVoiceAudio.assets(activity.applicationContext).path
                handle = WalkieOpenVoice.create(assetsPath)
                if (handle == 0L) {
                    errorReason = "Failed to initialize AI voice engine"
                }
            } catch (t: Throwable) {
                errorReason = t.message ?: "Failed to initialize AI voice engine"
                handle = 0L
            }
            if (sessionGen.get() != gen) {
                if (handle != 0L) {
                    runCatching { WalkieOpenVoice.destroy(handle) }
                }
                return@execute
            }
            if (handle != 0L) {
                aiHandle = handle
                postAiPrepared(gen, true, "")
            } else {
                postAiPrepared(gen, false, errorReason)
            }
        }
    }

    override fun startTx(epoch: Long, turn: Long, voice: WalkieVoice) {
        cancelActiveTx()
        if (!canRecord()) {
            postAudioFailed(sessionGen.get(), epoch, turn, "Microphone permission required")
            return
        }
        if (!ensureFocus()) {
            postAudioFailed(sessionGen.get(), epoch, turn, "Audio focus denied")
            return
        }
        ensureDeviceCallback()

        val gen = sessionGen.get()
        val id = txGen.incrementAndGet()
        val useAi = openVoiceKey(voice) != null
        val tx = TxSession(gen, id, epoch, turn, voice, useAi)
        activeTx = tx

        if (useAi) {
            startAiTxWorker(tx)
        } else {
            startDspTxWorker(tx)
        }
        startCaptureThread(tx)
    }

    override fun finishTx(epoch: Long, turn: Long) {
        val tx = activeTx ?: return
        if (tx.epoch != epoch || tx.turn != turn) return
        tx.stopRequested.set(true)
    }

    override fun play(epoch: Long, turn: Long, rate: Int, pcm: ByteArray) {
        val current = activeRx
        if (current != null && (current.epoch != epoch || current.turn != turn)) {
            cancelActiveRx()
        }
        if (pcm.isEmpty()) return
        if (rate <= 0) {
            postAudioFailed(sessionGen.get(), epoch, turn, "Invalid sample rate")
            return
        }

        var rx = activeRx
        if (rx == null) {
            if (!ensureFocus()) {
                postAudioFailed(sessionGen.get(), epoch, turn, "Audio focus denied")
                return
            }
            ensureDeviceCallback()
            val gen = sessionGen.get()
            val id = rxGen.incrementAndGet()
            rx = RxSession(gen, id, epoch, turn, rate)
            activeRx = rx
            startRxWorker(rx)
        }

        if (!rx.queue.offer(pcm.copyOf())) {
            rx.aborted.set(true)
            if (activeRx === rx) {
                activeRx = null
                abandonFocusAndCallbackIfIdle()
            }
            if (rx.terminalSent.compareAndSet(false, true)) {
                postAudioFailed(rx.gen, epoch, turn, "Playback queue overloaded")
            }
        }
    }

    override fun drain(epoch: Long, turn: Long) {
        val rx = activeRx
        if (rx == null || rx.epoch != epoch || rx.turn != turn) {
            val gen = sessionGen.get()
            main.post {
                if (sessionGen.get() == gen && ::controller.isInitialized) {
                    controller.played(epoch, turn)
                }
                abandonFocusAndCallbackIfIdle()
            }
            return
        }
        rx.drainRequested.set(true)
        rx.queue.offer(EMPTY_PCM)
    }

    override fun abort(epoch: Long, turn: Long) {
        val tx = activeTx
        if (tx != null && tx.epoch == epoch && tx.turn == turn) {
            cancelActiveTx()
        }
        val rx = activeRx
        if (rx != null && rx.epoch == epoch && rx.turn == turn) {
            cancelActiveRx()
        }
        abandonFocusAndCallbackIfIdle()
    }

    override fun stop() {
        sessionGen.incrementAndGet()
        cancelActiveTx()
        cancelActiveRx()
        unregisterDeviceCallback()
        abandonFocus()
        aiExecutor.execute {
            if (aiHandle != 0L) {
                runCatching { WalkieOpenVoice.abort(aiHandle) }
                runCatching { WalkieOpenVoice.destroy(aiHandle) }
                aiHandle = 0L
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startCaptureThread(tx: TxSession) {
        Thread({
            var record: AudioRecord? = null
            try {
                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                if (minBuf <= 0) {
                    failTx(tx, "Microphone buffer unsupported")
                    return@Thread
                }
                val bufSize = max(minBuf, CAPTURE_FRAMES * 2 * 4)
                val rec = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize
                )
                record = rec
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    failTx(tx, "Microphone initialization failed")
                    return@Thread
                }
                rec.startRecording()
                if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    failTx(tx, "Microphone failed to start")
                    return@Thread
                }
                tx.recordStarted.set(true)

                val buf = ShortArray(CAPTURE_FRAMES)
                while (!tx.aborted.get() && sessionGen.get() == tx.gen && txGen.get() == tx.id) {
                    if (tx.stopRequested.get()) break
                    val read = rec.read(buf, 0, CAPTURE_FRAMES)
                    if (read < 0) {
                        failTx(tx, "Microphone read failed")
                        return@Thread
                    }
                    if (read > 0) {
                        val copy = buf.copyOf(read)
                        if (!tx.queue.offer(copy)) {
                            failTx(tx, "Audio capture overloaded")
                            return@Thread
                        }
                    }
                }
            } catch (t: Throwable) {
                failTx(tx, t.message ?: "Microphone capture error")
            } finally {
                record?.let {
                    runCatching { it.stop() }
                    runCatching { it.release() }
                }
                tx.captureDone.set(true)
            }
        }, "WalkieCapture-${tx.id}").apply { isDaemon = true }.start()
    }

    private fun startAiTxWorker(tx: TxSession) {
        aiExecutor.execute {
            if (tx.isCancelled()) return@execute
            var begun = false
            try {
                if (aiHandle == 0L) {
                    val assetsPath = OpenVoiceAudio.assets(activity.applicationContext).path
                    aiHandle = WalkieOpenVoice.create(assetsPath)
                }
                if (aiHandle == 0L) {
                    failTx(tx, "AI voice engine unavailable")
                    return@execute
                }
                if (!awaitCaptureStart(tx)) {
                    if (!tx.isCancelled()) failTx(tx, "Microphone startup timed out")
                    return@execute
                }
                val voiceKey = openVoiceKey(tx.voice)
                if (voiceKey == null) {
                    failTx(tx, "AI voice unavailable for selected voice")
                    return@execute
                }
                if (!WalkieOpenVoice.begin(aiHandle, voiceKey, SAMPLE_RATE)) {
                    failTx(tx, "AI voice session failed to begin")
                    return@execute
                }
                begun = true
                postTxReady(tx, AI_OUTPUT_RATE)

                while (!tx.isCancelled()) {
                    val chunk = tx.queue.poll(20, TimeUnit.MILLISECONDS)
                    if (tx.isCancelled()) break
                    if (chunk != null) {
                        val out = WalkieOpenVoice.push(aiHandle, chunk, chunk.size)
                        if (out == null) {
                            failTx(tx, "AI voice processing failed")
                            return@execute
                        }
                        if (out.isNotEmpty()) {
                            emitCapturedChunks(tx, out)
                        }
                    } else if (tx.captureDone.get() && tx.queue.isEmpty()) {
                        break
                    }
                }

                if (tx.isCancelled()) {
                    runCatching { WalkieOpenVoice.abort(aiHandle) }
                    return@execute
                }

                val tail = WalkieOpenVoice.finish(aiHandle)
                begun = false
                if (tail == null) {
                    failTx(tx, "AI voice finish failed")
                    return@execute
                }
                if (tail.isNotEmpty()) {
                    emitCapturedChunks(tx, tail)
                }
                finishTxCleanly(tx)
            } catch (t: Throwable) {
                if (begun && aiHandle != 0L) {
                    runCatching { WalkieOpenVoice.abort(aiHandle) }
                }
                failTx(tx, t.message ?: "AI voice error")
            }
        }
    }

    private fun startDspTxWorker(tx: TxSession) {
        Thread({
            var handle = 0L
            try {
                val dspRole = when (tx.voice) {
                    WalkieVoice.UNCLE -> 0
                    WalkieVoice.GIRL -> 1
                    WalkieVoice.ANNOUNCER -> 2
                    WalkieVoice.VOICE_A,
                    WalkieVoice.VOICE_B,
                    WalkieVoice.VOICE_C -> {
                        failTx(tx, "DSP voice unavailable for selected voice")
                        return@Thread
                    }
                }
                handle = LiveVoiceNative.create(SAMPLE_RATE, dspRole)
                if (handle == 0L) {
                    failTx(tx, "DSP voice engine unavailable")
                    return@Thread
                }
                if (!awaitCaptureStart(tx)) {
                    if (!tx.isCancelled()) failTx(tx, "Microphone startup timed out")
                    return@Thread
                }
                postTxReady(tx, SAMPLE_RATE)

                val inFloat = FloatArray(CAPTURE_FRAMES)
                val outFloat = FloatArray(CAPTURE_FRAMES)
                while (!tx.isCancelled()) {
                    val chunk = tx.queue.poll(20, TimeUnit.MILLISECONDS)
                    if (tx.isCancelled()) break
                    if (chunk != null) {
                        val count = chunk.size
                        val input = if (count <= inFloat.size) inFloat else FloatArray(count)
                        val output = if (count <= outFloat.size) outFloat else FloatArray(count)
                        for (i in 0 until count) {
                            input[i] = chunk[i] / 32768f
                        }
                        LiveVoiceNative.render(handle, input, output, count, false)
                        val pcmBytes = ByteArray(count * 2)
                        for (i in 0 until count) {
                            val clamped = min(1f, max(-1f, output[i]))
                            val sample = (clamped * 32767f).toInt().toShort().toInt()
                            pcmBytes[i * 2] = (sample and 0xFF).toByte()
                            pcmBytes[i * 2 + 1] = ((sample ushr 8) and 0xFF).toByte()
                        }
                        emitCapturedChunks(tx, pcmBytes)
                    } else if (tx.captureDone.get() && tx.queue.isEmpty()) {
                        break
                    }
                }
                if (!tx.isCancelled()) {
                    finishTxCleanly(tx)
                }
            } catch (t: Throwable) {
                failTx(tx, t.message ?: "DSP voice error")
            } finally {
                if (handle != 0L) {
                    runCatching { LiveVoiceNative.destroy(handle) }
                }
            }
        }, "WalkieDsp-${tx.id}").apply { isDaemon = true }.start()
    }

    private fun startRxWorker(rx: RxSession) {
        Thread({
            var track: AudioTrack? = null
            var totalWrittenFrames = 0L
            try {
                val minBuf = AudioTrack.getMinBufferSize(
                    rx.rate,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                if (minBuf <= 0) {
                    failRx(rx, "Audio playback buffer unsupported")
                    return@Thread
                }
                val bufferSize = max(minBuf, rx.rate * 2 / 5)
                val built = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rx.rate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(bufferSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                track = built
                if (built.state != AudioTrack.STATE_INITIALIZED) {
                    failRx(rx, "Audio playback initialization failed")
                    return@Thread
                }
                rx.track = built
                built.play()

                while (!rx.isCancelled()) {
                    val chunk = rx.queue.poll(20, TimeUnit.MILLISECONDS)
                    if (rx.isCancelled()) break
                    if (chunk != null && chunk.isNotEmpty()) {
                        val usableBytes = chunk.size and 1.inv()
                        if (usableBytes > 0) {
                            if (!writeChunk(rx, built, chunk, usableBytes)) {
                                if (!rx.isCancelled()) {
                                    failRx(rx, "Audio playback write failed")
                                }
                                return@Thread
                            }
                            totalWrittenFrames += (usableBytes / 2).toLong()
                        }
                    } else if (rx.drainRequested.get() && rx.queue.isEmpty()) {
                        break
                    }
                }

                if (rx.isCancelled()) return@Thread

                if (totalWrittenFrames > 0L) {
                    if (!awaitPlaybackDrain(rx, built, totalWrittenFrames)) {
                        if (!rx.isCancelled()) {
                            failRx(rx, "Audio playback drain timed out")
                        }
                        return@Thread
                    }
                }

                if (!rx.isCancelled() && rx.terminalSent.compareAndSet(false, true)) {
                    main.post {
                        if (sessionGen.get() == rx.gen && rxGen.get() == rx.id) {
                            if (activeRx === rx) activeRx = null
                            if (::controller.isInitialized) {
                                controller.played(rx.epoch, rx.turn)
                            }
                            abandonFocusAndCallbackIfIdle()
                        }
                    }
                }
            } catch (t: Throwable) {
                failRx(rx, t.message ?: "Audio playback error")
            } finally {
                track?.let {
                    runCatching { it.pause() }
                    runCatching { it.flush() }
                    runCatching { it.stop() }
                    runCatching { it.release() }
                }
            }
        }, "WalkiePlayback-${rx.id}").apply { isDaemon = true }.start()
    }

    private fun writeChunk(rx: RxSession, track: AudioTrack, data: ByteArray, length: Int): Boolean {
        var offset = 0
        val chunkDurationMs = (length.toLong() * 1000L) / (rx.rate.toLong() * 2L)
        val deadlineMs = SystemClock.elapsedRealtime() + max(2000L, chunkDurationMs + 2000L)
        while (offset < length && !rx.isCancelled()) {
            val written = track.write(data, offset, length - offset, AudioTrack.WRITE_NON_BLOCKING)
            if (written < 0) return false
            if (written == 0) {
                if (SystemClock.elapsedRealtime() >= deadlineMs) return false
                try {
                    Thread.sleep(2)
                } catch (_: InterruptedException) {
                    return false
                }
                continue
            }
            offset += written
        }
        return offset >= length
    }

    private fun awaitPlaybackDrain(rx: RxSession, track: AudioTrack, totalFrames: Long): Boolean {
        val timestamp = AudioTimestamp()
        var lastPlayed = currentPlayedFrames(track, timestamp)
        var lastProgressMs = SystemClock.elapsedRealtime()
        val remainingInitial = max(0L, totalFrames - lastPlayed)
        val expectedRemainingMs = (remainingInitial * 1000L) / rx.rate.toLong()
        val overallDeadlineMs = lastProgressMs + expectedRemainingMs + DRAIN_GRACE_MS

        while (!rx.isCancelled()) {
            val played = currentPlayedFrames(track, timestamp)
            if (played >= totalFrames) {
                return true
            }
            val now = SystemClock.elapsedRealtime()
            if (played > lastPlayed) {
                lastPlayed = played
                lastProgressMs = now
            } else if (now - lastProgressMs >= DRAIN_STALL_MS) {
                return false
            }
            if (now >= overallDeadlineMs) {
                return false
            }
            try {
                Thread.sleep(10)
            } catch (_: InterruptedException) {
                return false
            }
        }
        return false
    }

    private fun currentPlayedFrames(track: AudioTrack, timestamp: AudioTimestamp): Long {
        val head = track.playbackHeadPosition.toLong() and 0xFFFF_FFFFL
        return if (track.getTimestamp(timestamp)) {
            max(head, timestamp.framePosition)
        } else {
            head
        }
    }

    private fun awaitCaptureStart(tx: TxSession): Boolean {
        val deadlineMs = SystemClock.elapsedRealtime() + STARTUP_TIMEOUT_MS
        while (!tx.isCancelled() && !tx.recordStarted.get() && !tx.captureDone.get()) {
            if (SystemClock.elapsedRealtime() >= deadlineMs) return false
            try {
                Thread.sleep(5)
            } catch (_: InterruptedException) {
                return false
            }
        }
        return tx.recordStarted.get() && !tx.isCancelled()
    }

    private fun emitCapturedChunks(tx: TxSession, pcm: ByteArray) {
        var offset = 0
        while (offset < pcm.size && !tx.isCancelled()) {
            val len = min(MAX_PCM_CHUNK_BYTES, pcm.size - offset)
            val slice = pcm.copyOfRange(offset, offset + len)
            main.post {
                if (!tx.isCancelled() && ::controller.isInitialized) {
                    controller.captured(tx.epoch, tx.turn, slice)
                }
            }
            offset += len
        }
    }

    private fun postTxReady(tx: TxSession, rate: Int) {
        if (tx.readySent.compareAndSet(false, true)) {
            main.post {
                if (!tx.isCancelled() && ::controller.isInitialized) {
                    controller.audioReady(tx.epoch, tx.turn, rate)
                }
            }
        }
    }

    private fun finishTxCleanly(tx: TxSession) {
        if (tx.isCancelled()) return
        if (tx.terminalSent.compareAndSet(false, true)) {
            main.post {
                if (sessionGen.get() == tx.gen && txGen.get() == tx.id) {
                    if (activeTx === tx) activeTx = null
                    if (::controller.isInitialized) {
                        controller.finished(tx.epoch, tx.turn)
                    }
                    abandonFocusAndCallbackIfIdle()
                }
            }
        }
    }

    private fun failTx(tx: TxSession, reason: String) {
        tx.aborted.set(true)
        tx.queue.clear()
        if (tx.terminalSent.compareAndSet(false, true)) {
            main.post {
                if (sessionGen.get() == tx.gen && txGen.get() == tx.id) {
                    if (activeTx === tx) activeTx = null
                    if (::controller.isInitialized) {
                        controller.audioFailed(tx.epoch, tx.turn, reason)
                    }
                    abandonFocusAndCallbackIfIdle()
                }
            }
        }
    }

    private fun failRx(rx: RxSession, reason: String) {
        rx.aborted.set(true)
        rx.queue.clear()
        if (rx.terminalSent.compareAndSet(false, true)) {
            main.post {
                if (sessionGen.get() == rx.gen && rxGen.get() == rx.id) {
                    if (activeRx === rx) activeRx = null
                    if (::controller.isInitialized) {
                        controller.audioFailed(rx.epoch, rx.turn, reason)
                    }
                    abandonFocusAndCallbackIfIdle()
                }
            }
        }
    }

    private fun cancelActiveTx() {
        txGen.incrementAndGet()
        val tx = activeTx ?: return
        activeTx = null
        tx.aborted.set(true)
        tx.queue.clear()
    }

    private fun cancelActiveRx() {
        rxGen.incrementAndGet()
        val rx = activeRx ?: return
        activeRx = null
        rx.aborted.set(true)
        rx.queue.clear()
        rx.track?.let {
            runCatching { it.pause() }
            runCatching { it.flush() }
        }
    }

    private fun failActiveSessions(reason: String) {
        activeTx?.let { failTx(it, reason) }
        activeRx?.let { failRx(it, reason) }
        abandonFocusAndCallbackIfIdle()
    }

    private fun ensureFocus(): Boolean {
        if (focusRequest != null) return true
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setOnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS ||
                    change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                ) {
                    main.post {
                        failActiveSessions("Audio focus lost")
                    }
                }
            }
            .build()
        return if (audioManager.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            focusRequest = req
            true
        } else {
            audioManager.abandonAudioFocusRequest(req)
            false
        }
    }

    private fun abandonFocus() {
        focusRequest?.let { req ->
            runCatching { audioManager.abandonAudioFocusRequest(req) }
        }
        focusRequest = null
    }

    private fun ensureDeviceCallback() {
        if (!deviceCallbackRegistered) {
            audioManager.registerAudioDeviceCallback(deviceCallback, main)
            deviceCallbackRegistered = true
        }
    }

    private fun unregisterDeviceCallback() {
        if (deviceCallbackRegistered) {
            runCatching { audioManager.unregisterAudioDeviceCallback(deviceCallback) }
            deviceCallbackRegistered = false
        }
    }

    private fun abandonFocusAndCallbackIfIdle() {
        if (activeTx == null && activeRx == null) {
            abandonFocus()
            unregisterDeviceCallback()
        }
    }

    private fun postAiPrepared(gen: Long, available: Boolean, reason: String) {
        main.post {
            if (sessionGen.get() == gen && ::controller.isInitialized) {
                controller.aiPrepared(available, reason)
            }
        }
    }

    private fun postAudioFailed(gen: Long, epoch: Long, turn: Long, reason: String) {
        main.post {
            if (sessionGen.get() == gen && ::controller.isInitialized) {
                controller.audioFailed(epoch, turn, reason)
            }
        }
    }

    private fun openVoiceKey(voice: WalkieVoice): String? = when (voice) {
        WalkieVoice.UNCLE -> null
        WalkieVoice.GIRL -> null
        WalkieVoice.ANNOUNCER -> null
        WalkieVoice.VOICE_A -> "voiceA"
        WalkieVoice.VOICE_B -> "voiceB"
        WalkieVoice.VOICE_C -> "voiceC"
    }

    private inner class TxSession(
        val gen: Long,
        val id: Long,
        val epoch: Long,
        val turn: Long,
        val voice: WalkieVoice,
        val useAi: Boolean,
    ) {
        val queue = LinkedBlockingQueue<ShortArray>(MAX_TX_QUEUE_FRAMES)
        val stopRequested = AtomicBoolean(false)
        val captureDone = AtomicBoolean(false)
        val recordStarted = AtomicBoolean(false)
        val aborted = AtomicBoolean(false)
        val readySent = AtomicBoolean(false)
        val terminalSent = AtomicBoolean(false)

        fun isCancelled(): Boolean =
            aborted.get() || sessionGen.get() != gen || txGen.get() != id
    }

    private inner class RxSession(
        val gen: Long,
        val id: Long,
        val epoch: Long,
        val turn: Long,
        val rate: Int,
    ) {
        val queue = LinkedBlockingQueue<ByteArray>(MAX_RX_QUEUE_CHUNKS)
        val drainRequested = AtomicBoolean(false)
        val aborted = AtomicBoolean(false)
        val terminalSent = AtomicBoolean(false)
        @Volatile var track: AudioTrack? = null

        fun isCancelled(): Boolean =
            aborted.get() || sessionGen.get() != gen || rxGen.get() != id
    }

    companion object {
        private const val SAMPLE_RATE = 48000
        private const val AI_OUTPUT_RATE = 22050
        private const val CAPTURE_FRAMES = 480
        private const val MAX_TX_QUEUE_FRAMES = 150
        private const val MAX_RX_QUEUE_CHUNKS = 128
        private const val MAX_PCM_CHUNK_BYTES = 8192
        private const val STARTUP_TIMEOUT_MS = 1500L
        private const val DRAIN_GRACE_MS = 1500L
        private const val DRAIN_STALL_MS = 1500L
        private val EMPTY_PCM = ByteArray(0)
    }
}
