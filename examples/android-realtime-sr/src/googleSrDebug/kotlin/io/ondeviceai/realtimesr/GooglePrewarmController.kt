package io.ondeviceai.realtimesr

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.view.TextureView
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.api.Status
import com.google.android.gms.media.effect.enhancement.Enhancement
import com.google.android.gms.media.effect.enhancement.EnhancementCallback
import com.google.android.gms.media.effect.enhancement.EnhancementMode
import com.google.android.gms.media.effect.enhancement.EnhancementOptions
import com.google.android.gms.media.effect.enhancement.EnhancementSession
import com.google.android.gms.media.effect.enhancement.EnhancementSessionCallback
import com.google.android.gms.media.effect.enhancement.EnhancementStatusCode
import java.util.Collections
import java.util.IdentityHashMap
import java.util.LinkedHashSet
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Debug-only second AVC path. The original CodecPlayer remains the sole audio decoder and clock.
 */
internal class GooglePrewarmController(
    private val activity: Activity,
    private val onTargetCreated: (TextureView) -> Unit,
    private val onTargetRetired: (TextureView) -> Unit,
    private val onVisibility: (Boolean) -> Unit,
    private val onState: (String) -> Unit
) {
    private class Attempt(
        val request: Long,
        val sourceGeneration: Long,
        val uri: Uri,
        val sourceIsCurrent: () -> Boolean
    ) {
        var view: TextureView? = null
        var texture: SurfaceTexture? = null
        var session: EnhancementSession? = null
        var output: Surface? = null
        var input: Surface? = null
        var job: DecodeJob? = null
        var sessionStarting = false
        var resourcesRetired = false
        var retirementNotifyState = false
        var retiringTexture: SurfaceTexture? = null
        val submittedPts = LinkedHashSet<Long>()
        var firstSubmittedLogged = false
        var firstCallbackLogged = false
        var firstMatchedLogged = false
        var firstTextureLogged = false
        var lastTextureUpdateNs = 0L
        var lastContentProbeNs = 0L
        var lastContentValid = false
        var lastMatchedMediaUs = -1L
    }

    private class DecodeJob(
        val attempt: Attempt,
        val input: Surface
    ) {
        @Volatile var cancelled = false
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker: ExecutorService = Executors.newSingleThreadExecutor()
    private val gate = GooglePrewarmGate(MAX_DRIFT_US, MAX_OBSERVATION_AGE_NS)
    private val released = Collections.newSetFromMap(
        IdentityHashMap<EnhancementSession, Boolean>()
    )
    @Volatile private var currentMediaUs = 0L
    private var active: Attempt? = null
    private var retiring: Attempt? = null
    private var timeout: Runnable? = null
    private var closed = false

    fun updateClock(mediaUs: Long) {
        if (mediaUs >= 0L) currentMediaUs = mediaUs
    }

    fun start(uri: Uri, sourceGeneration: Long, sourceIsCurrent: () -> Boolean): Boolean {
        if (closed || active != null || retiring != null || !sourceIsCurrent()) return false
        val request = gate.begin()
        val attempt = Attempt(request, sourceGeneration, uri, sourceIsCurrent)
        val view = TextureView(activity).apply {
            contentDescription = "Google 预热预览"
            alpha = 1f
            isClickable = false
            surfaceTextureListener = TargetListener(attempt)
        }
        attempt.view = view
        active = attempt
        onTargetCreated(view)
        log(attempt, "request", currentMediaUs)
        armTimeout(attempt)
        onVisibility(false)
        onState("预热等待纹理；原画与原音保持运行")
        return true
    }

    fun cancel() {
        val attempt = active ?: return
        log(attempt, "switch-back", currentMediaUs)
        retire(attempt, notifyState = true)
    }

    fun close() {
        if (closed) return
        cancel()
        closed = true
        worker.shutdown()
    }

    private fun current(attempt: Attempt): Boolean =
        !closed && active === attempt &&
            active?.request == attempt.request &&
            active?.sourceGeneration == attempt.sourceGeneration &&
            attempt.sourceIsCurrent()

    private fun checkServices(attempt: Attempt) {
        if (!current(attempt)) return
        val availability = GoogleApiAvailability.getInstance()
        val code = availability.isGooglePlayServicesAvailable(activity)
        if (code != ConnectionResult.SUCCESS) {
            fail(attempt, "Google Play services 不可用：code=$code")
            return
        }
        try {
            val client = Enhancement.getClient(activity)
            client.isDeviceSupported().addOnCompleteListener { supported ->
                if (!current(attempt)) return@addOnCompleteListener
                if (!supported.isSuccessful || supported.result != true) {
                    fail(attempt, "设备不支持 Google 视频增强")
                    return@addOnCompleteListener
                }
                client.isModuleInstalled().addOnCompleteListener { module ->
                    if (!current(attempt)) return@addOnCompleteListener
                    if (!module.isSuccessful || module.result != true) {
                        fail(attempt, "Google 增强模块未安装或未就绪")
                        return@addOnCompleteListener
                    }
                    createSession(attempt, client)
                }
            }
        } catch (error: Exception) {
            fail(attempt, "Google 预热初始化失败：${error.message ?: "未知错误"}")
        }
    }

    private fun createSession(
        attempt: Attempt,
        client: com.google.android.gms.media.effect.enhancement.EnhancementClient
    ) {
        if (!current(attempt)) return
        val texture = attempt.texture
        if (texture == null || attempt.view?.isAvailable != true || attempt.sessionStarting) {
            return
        }
        attempt.sessionStarting = true
        val output = Surface(texture)
        attempt.output = output
        val options = EnhancementOptions(
            960, 540, EnhancementMode.SURFACE, false, false, false, false, true
        )
        val callbacks = object : EnhancementSessionCallback {
            override fun onSessionCreated(created: EnhancementSession) {
                main.post { acceptSession(attempt, created, options) }
            }

            override fun onSessionDisconnected(status: Status) {
                main.post {
                    if (current(attempt)) {
                        fail(attempt, "Google 会话已断开：${status.statusMessage ?: status.statusCode}")
                    }
                }
            }

            override fun onSessionCreationFailed(status: Status) {
                main.post {
                    if (current(attempt)) {
                        fail(attempt, "Google 会话创建失败：${status.statusMessage ?: status.statusCode}")
                    }
                }
            }

            override fun onSessionDestroyed() {
                main.post {
                    if (current(attempt)) fail(attempt, "Google 会话已销毁")
                }
            }
        }
        try {
            client.createSession(options, callbacks).addOnCompleteListener { task ->
                main.post {
                    if (!task.isSuccessful) {
                        if (current(attempt)) fail(attempt, "Google 会话创建任务失败")
                    } else {
                        val created = task.result
                        if (created == null) {
                            if (current(attempt)) fail(attempt, "Google 会话创建任务未返回会话")
                        } else {
                            acceptSession(attempt, created, options)
                        }
                    }
                }
            }
        } catch (error: Exception) {
            fail(attempt, "Google 会话创建失败：${error.message ?: "未知错误"}")
        }
    }

    private fun acceptSession(
        attempt: Attempt,
        created: EnhancementSession,
        options: EnhancementOptions
    ) {
        if (!current(attempt) || attempt.session != null) {
            if (attempt.session !== created) releaseOnce(created)
            return
        }
        attempt.session = created
        log(attempt, "session-available", currentMediaUs)
        onState("Google 会话可用；正在连接独立预览")
        try {
            val output = attempt.output ?: error("Missing Google output Surface")
            created.setOutputSurface(output, options, object : EnhancementCallback {
                override fun onSurfaceProcessed(timestamp: Long) {
                    main.post { onProcessed(attempt, timestamp) }
                }

                override fun onBitmapProcessed(bitmap: Bitmap) = Unit

                override fun onError(code: Int) {
                    main.post {
                        if (current(attempt)) {
                            fail(
                                attempt,
                                "Google 回调错误：${EnhancementStatusCode.getStatusCodeString(code)}"
                            )
                        }
                    }
                }

                override fun onCancelled(reason: Int) {
                    main.post {
                        if (current(attempt)) fail(attempt, "Google 会话取消：$reason")
                    }
                }
            })
            if (!current(attempt)) return
            val input = created.getInputSurface()
                ?: error("Google 未提供解码输入 Surface")
            attempt.input = input
            startDecoder(attempt, input)
        } catch (error: Exception) {
            fail(attempt, "Google 预热 Surface 连接失败：${error.message ?: "未知错误"}")
        }
    }

    private fun startDecoder(attempt: Attempt, input: Surface) {
        val job = DecodeJob(attempt, input)
        attempt.job = job
        worker.execute {
            var failure: String? = null
            try {
                decode(job)
            } catch (error: Exception) {
                if (!job.cancelled) failure = error.message ?: "Google AVC 解码失败"
            }
            main.post {
                if (attempt.job === job) attempt.job = null
                if (failure != null && current(attempt)) {
                    fail(attempt, "Google AVC 解码失败：$failure")
                } else if (active !== attempt) {
                    finishRetirement(attempt, attempt.retirementNotifyState)
                }
            }
        }
    }

    private fun decode(job: DecodeJob) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(activity, job.attempt.uri, null)
            var track = -1
            for (index in 0 until extractor.trackCount) {
                if (extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME) == "video/avc") {
                    track = index
                    break
                }
            }
            check(track >= 0) { "No H.264 video track" }
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val seekUs = (currentMediaUs - START_BEFORE_US).coerceAtLeast(0L)
            extractor.seekTo(seekUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            if (job.cancelled) return
            codec = MediaCodec.createDecoderByType("video/avc")
            codec.configure(format, job.input, null, 0)
            if (job.cancelled) return
            codec.start()

            val info = MediaCodec.BufferInfo()
            var inputEos = false
            var outputEos = false
            var heldIndex = -1
            var heldPtsUs = 0L
            var heldFlags = 0
            while (!job.cancelled && !outputEos) {
                val decoder = codec
                if (heldIndex < 0 && !inputEos) {
                    val inputIndex = decoder.dequeueInputBuffer(0L)
                    if (inputIndex >= 0) {
                        val buffer = decoder.getInputBuffer(inputIndex)
                            ?: error("Missing Google AVC input buffer")
                        buffer.clear()
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(
                                inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputEos = true
                        } else {
                            val pts = extractor.sampleTime
                            decoder.queueInputBuffer(inputIndex, 0, size, pts, 0)
                            extractor.advance()
                        }
                    }
                }

                if (heldIndex < 0) {
                    val outputIndex = decoder.dequeueOutputBuffer(info, 0L)
                    if (outputIndex >= 0) {
                        val isEos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        if (info.size <= 0 || info.presentationTimeUs < seekUs) {
                            decoder.releaseOutputBuffer(outputIndex, false)
                            if (isEos) outputEos = true
                        } else {
                            heldIndex = outputIndex
                            heldPtsUs = info.presentationTimeUs
                            heldFlags = info.flags
                        }
                    } else if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        Unit
                    } else if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        Thread.sleep(4L)
                        continue
                    }
                }

                if (heldIndex >= 0) {
                    val nowUs = currentMediaUs
                    when {
                        heldPtsUs < (nowUs - MAX_CLOCK_DRIFT_US).coerceAtLeast(0L) -> {
                            decoder.releaseOutputBuffer(heldIndex, false)
                            heldIndex = -1
                        }
                        heldPtsUs > nowUs + MAX_CLOCK_DRIFT_US -> Thread.sleep(4L)
                        else -> {
                            val pts = heldPtsUs
                            synchronized(job.attempt.submittedPts) {
                                job.attempt.submittedPts.add(pts)
                                while (job.attempt.submittedPts.size > MAX_TRACKED_PTS) {
                                    val iterator = job.attempt.submittedPts.iterator()
                                    iterator.next()
                                    iterator.remove()
                                }
                            }
                            if (!job.attempt.firstSubmittedLogged) {
                                job.attempt.firstSubmittedLogged = true
                                main.post {
                                    if (current(job.attempt)) {
                                        log(job.attempt, "first-submit", pts)
                                    }
                                }
                            }
                            decoder.releaseOutputBuffer(heldIndex, pts * 1_000L)
                            heldIndex = -1
                            if (heldFlags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                outputEos = true
                            }
                        }
                    }
                } else {
                    Thread.sleep(4L)
                }
            }

        } finally {
            try {
                codec?.stop()
            } catch (_: RuntimeException) {
                Unit
            }
            try {
                codec?.release()
            } catch (_: RuntimeException) {
                Unit
            }
            try {
                extractor.release()
            } catch (_: RuntimeException) {
                Unit
            }
        }
    }

    private fun onProcessed(attempt: Attempt, rawTimestampUs: Long) {
        if (!current(attempt) || gate.isGoogleVisible) return
        if (!attempt.firstCallbackLogged) {
            attempt.firstCallbackLogged = true
            log(
                attempt,
                "first-google-callback",
                currentMediaUs,
                "rawUs=$rawTimestampUs clockSkewUs=${currentMediaUs - rawTimestampUs}"
            )
        }
        val matched = synchronized(attempt.submittedPts) {
            attempt.submittedPts.contains(rawTimestampUs)
        }
        if (!matched) return
        attempt.lastMatchedMediaUs = rawTimestampUs
        val observedNs = SystemClock.elapsedRealtimeNanos()
        gate.onProcessed(attempt.request, rawTimestampUs, observedNs)
        if (!attempt.firstMatchedLogged) {
            attempt.firstMatchedLogged = true
            log(
                attempt,
                "matched-google-callback",
                rawTimestampUs,
                "rawUs=$rawTimestampUs clockSkewUs=${currentMediaUs - rawTimestampUs}"
            )
        }
    }

    private inner class TargetListener(private val attempt: Attempt) :
        TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(
            texture: SurfaceTexture,
            width: Int,
            height: Int
        ) {
            if (!current(attempt)) return
            attempt.texture = texture
            checkServices(attempt)
        }

        override fun onSurfaceTextureSizeChanged(
            texture: SurfaceTexture,
            width: Int,
            height: Int
        ) = Unit

        override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
            val view = attempt.view ?: return
            if (!current(attempt) || attempt.texture !== texture || gate.isGoogleVisible) return
            val nowNs = SystemClock.elapsedRealtimeNanos()
            attempt.lastTextureUpdateNs = nowNs
            if (!attempt.firstTextureLogged) {
                attempt.firstTextureLogged = true
                log(
                    attempt,
                    "first-target-texture-update",
                    currentMediaUs,
                    "textureTimestampNs=${texture.timestamp}"
                )
            }
            if (nowNs - attempt.lastContentProbeNs < CONTENT_PROBE_INTERVAL_NS) return
            attempt.lastContentProbeNs = nowNs
            attempt.lastContentValid = hasVisibleContent(view)
            if (!attempt.lastContentValid) return

            val nowUs = currentMediaUs
            if (gate.tryShow(
                    attempt.request,
                    attempt.lastTextureUpdateNs,
                    nowNs,
                    nowUs,
                    contentValid = texture.timestamp > 0L
                )
            ) {
                clearTimeout()
                log(
                    attempt,
                    "display-decision",
                    nowUs,
                    "matchedMediaUs=${attempt.lastMatchedMediaUs} " +
                        "clockSkewUs=${nowUs - attempt.lastMatchedMediaUs} " +
                        "textureTimestampNs=${texture.timestamp}"
                )
                onVisibility(true)
                onState("Google 正在显示预览；内容及匹配回调已观察，未验证源帧身份")
            }
        }

        override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
            if (attempt.texture === texture) {
                attempt.texture = null
                val deferRelease = attempt.job != null
                if (deferRelease) attempt.retiringTexture = texture
                if (current(attempt)) {
                    retire(attempt, notifyState = false)
                    onState("Google 预览纹理已销毁；原画与原音继续播放")
                }
                return !deferRelease
            }
            return true
        }
    }

    private fun hasVisibleContent(view: TextureView): Boolean {
        if (!view.isAvailable || view.width <= 0 || view.height <= 0) return false
        val bitmap = view.getBitmap(16, 9) ?: return false
        return try {
            val points = intArrayOf(0, 5, 8, 10, 14, 16 * 4 + 8, 16 * 8 + 15)
            var visible = false
            for (index in points) {
                val x = index % 16
                val y = index / 16
                val pixel = bitmap.getPixel(x, y)
                val alpha = pixel ushr 24
                val color = pixel and 0x00ffffff
                if (alpha > 0 && color != 0) {
                    visible = true
                    break
                }
            }
            visible
        } finally {
            bitmap.recycle()
        }
    }

    private fun fail(attempt: Attempt, detail: String) {
        if (!current(attempt)) return
        log(attempt, "prewarm-failed", currentMediaUs)
        retire(attempt, notifyState = false)
        onState("$detail；原画与原音继续播放")
    }

    private fun retire(attempt: Attempt, notifyState: Boolean) {
        if (active === attempt) {
            active = null
            gate.invalidate()
        }
        clearTimeout()
        onVisibility(false)
        val job = attempt.job
        if (job != null) {
            retiring = attempt
            attempt.retirementNotifyState = attempt.retirementNotifyState || notifyState
            job.cancelled = true
        } else {
            finishRetirement(attempt, notifyState)
        }
    }

    private fun finishRetirement(attempt: Attempt, notifyState: Boolean) {
        if (attempt.resourcesRetired) return
        attempt.resourcesRetired = true
        releaseResources(attempt)
        attempt.retiringTexture?.let {
            try {
                it.release()
            } catch (_: RuntimeException) {
                Unit
            }
        }
        attempt.retiringTexture = null
        attempt.view?.let(onTargetRetired)
        attempt.view = null
        if (retiring === attempt) retiring = null
        if (notifyState) onState("Google 预热已取消；原画与原音继续播放")
    }

    private fun releaseResources(attempt: Attempt) {
        attempt.session?.let(::releaseOnce)
        attempt.session = null
        attempt.output?.let {
            try {
                it.release()
            } catch (_: RuntimeException) {
                Unit
            }
        }
        attempt.output = null
        attempt.input = null
    }

    private fun releaseOnce(session: EnhancementSession) {
        if (!released.add(session)) return
        try {
            session.release()
        } catch (error: Exception) {
            Log.d(TAG, "session-release-failed message=${error.message ?: "unknown"}")
        }
    }

    private fun armTimeout(attempt: Attempt) {
        clearTimeout()
        timeout = Runnable {
            if (current(attempt) && !gate.isGoogleVisible) {
                fail(attempt, "Google 预热等待显示超时")
            }
        }.also { main.postDelayed(it, PREWARM_TIMEOUT_MS) }
    }

    private fun clearTimeout() {
        timeout?.let(main::removeCallbacks)
        timeout = null
    }

    private fun log(attempt: Attempt, event: String, mediaUs: Long, extra: String = "") {
        val suffix = if (extra.isEmpty()) "" else " $extra"
        Log.d(
            TAG,
            "event=$event appElapsedRealtimeNs=${SystemClock.elapsedRealtimeNanos()} " +
                "request=${attempt.request} sourceGeneration=${attempt.sourceGeneration} " +
                "mediaUs=$mediaUs$suffix"
        )
    }



    private companion object {
        const val TAG = "VSRPrewarm"
        const val PREWARM_TIMEOUT_MS = 10_000L
        const val MAX_DRIFT_US = 70_000L
        const val MAX_OBSERVATION_AGE_NS = 150_000_000L
        const val START_BEFORE_US = 1_000_000L
        const val MAX_CLOCK_DRIFT_US = 60_000L
        const val MAX_FUTURE_US = 50_000L
        const val MAX_TRACKED_PTS = 256
        const val CONTENT_PROBE_INTERVAL_NS = 100_000_000L
    }
}
