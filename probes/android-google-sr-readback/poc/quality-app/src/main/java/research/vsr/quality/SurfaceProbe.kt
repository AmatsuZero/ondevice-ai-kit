package research.vsr.quality

import android.app.Activity
import android.content.res.AssetFileDescriptor
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Status
import com.google.android.gms.media.effect.enhancement.Enhancement
import com.google.android.gms.media.effect.enhancement.EnhancementCallback
import com.google.android.gms.media.effect.enhancement.EnhancementMode
import com.google.android.gms.media.effect.enhancement.EnhancementOptions
import com.google.android.gms.media.effect.enhancement.EnhancementSession
import com.google.android.gms.media.effect.enhancement.EnhancementSessionCallback
import com.google.android.gms.media.effect.enhancement.EnhancementStatusCode
import com.google.android.gms.tasks.Tasks
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

public class SurfaceProbe : Activity() {

    private lateinit var rootLayout: FrameLayout
    private lateinit var textureView: TextureView
    private val mainHandler = Handler(Looper.getMainLooper())
    private val isDestroyedFlag = AtomicBoolean(false)
    private val pipelineStarted = AtomicBoolean(false)

    private val timestampLock = Any()
    private var lastTextureTimestampNs: Long = 0L
    private val textureTimestampsList = ArrayList<Long>()
    private val textureMonotonicList = ArrayList<Long>()

    private class AttemptResult(
        val attemptIndex: Int,
        val startTimeMonoNs: Long,
        val endTimeMonoNs: Long,
        val durationMs: Long,
        val viewWidth: Int,
        val viewHeight: Int,
        val isAttached: Boolean,
        val isAvailable: Boolean,
        val directTsBefore: Long,
        val directTsAfter: Long,
        val cachedTsBefore: Long,
        val cachedTsAfter: Long,
        val bitmap: Bitmap?,
        val nonZeroRgbPixels: Int,
        val nonZeroAlphaPixels: Int,
        val isValid: Boolean
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        )

        val rawRunId = intent?.getStringExtra("runId") ?: ""
        if (!rawRunId.matches(Regex("^[0-9a-f]{32}$"))) {
            finish()
            return
        }
        val runId = rawRunId
        val clip = intent?.getStringExtra("clip") ?: ""
        val targetMs = intent?.getIntExtra("targetMs", -1) ?: -1
        val requestedMode = intent?.getStringExtra("mode") ?: "original"
        if (clip !in setOf("face", "motion", "detail") ||
            (targetMs != 1000 && targetMs != 2000) ||
            (requestedMode != "original" && requestedMode != "upscale")
        ) {
            finish()
            return
        }

        rootLayout = FrameLayout(this)
        textureView = TextureView(this)

        val initialParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
            Gravity.CENTER
        )
        rootLayout.addView(textureView, initialParams)
        setContentView(rootLayout)

        // Strict 16:9 centering inside fullscreen container
        rootLayout.viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                val containerW = rootLayout.width
                val containerH = rootLayout.height
                if (containerW <= 0 || containerH <= 0) return
                rootLayout.viewTreeObserver.removeOnGlobalLayoutListener(this)

                val targetAspect = 16.0 / 9.0
                val containerAspect = containerW.toDouble() / containerH.toDouble()

                val viewW: Int
                val viewH: Int
                if (containerAspect > targetAspect) {
                    viewH = containerH
                    viewW = ((containerH * targetAspect).toInt())
                } else {
                    viewW = containerW
                    viewH = ((containerW / targetAspect).toInt())
                }

                val layoutParams = FrameLayout.LayoutParams(viewW, viewH, Gravity.CENTER)
                textureView.layoutParams = layoutParams
            }
        })

        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                st.setDefaultBufferSize(1920, 1080)
                if (pipelineStarted.compareAndSet(false, true)) {
                    Thread({
                        runPipeline(runId, requestedMode, clip, targetMs, st, width, height)
                    }, "SurfaceProbeWorker").start()
                }
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                st.setDefaultBufferSize(1920, 1080)
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                val ts = st.timestamp
                val monoNs = SystemClock.elapsedRealtimeNanos()
                synchronized(timestampLock) {
                    lastTextureTimestampNs = ts
                    textureTimestampsList.add(ts)
                    textureMonotonicList.add(monoNs)
                }
            }
        }
    }

    override fun onDestroy() {
        isDestroyedFlag.set(true)
        super.onDestroy()
    }

    private fun runPipeline(
        runId: String,
        requestedMode: String,
        clip: String,
        targetMs: Int,
        surfaceTexture: SurfaceTexture,
        viewWidth: Int,
        viewHeight: Int
    ) {
        val stageErrors = Collections.synchronizedMap(LinkedHashMap<String, String>())
        val readinessInfo = Collections.synchronizedMap(LinkedHashMap<String, Any>())
        val creation = SessionCreationTrace<EnhancementSession>(SystemClock::elapsedRealtimeNanos,
            if (requestedMode == "original") "original_mode" else "before_readiness")
        fun apiCode(error: Throwable?): Int? =
            ((error as? ApiException) ?: (error?.cause as? ApiException))?.statusCode
        fun releaseLate(session: EnhancementSession?) {
            if (session != null) mainHandler.post { runCatching { session.release() } }
        }
        val sourcePtsList = ArrayList<Long>()
        val callbackTimestamps = ArrayList<Long>()
        val callbackMonotonicList = ArrayList<Long>()
        val lateCallbackTimestamps = ArrayList<Long>()
        val renderedFramesList = Collections.synchronizedList(ArrayList<JSONObject>())
        val samplingActive = AtomicBoolean(true)
        var samplingEndMonoNs = 0L
        val attemptsDiagnostics = ArrayList<JSONObject>()
        var chosenAttempt: AttemptResult? = null

        var actualRoute = "uninitialized"
        var decoderName = "unknown"
        var isHardwareDecoder = false
        var firstTimerBoundaryNs = 0L
        var lastTimerBoundaryNs = 0L
        var lastSubmittedPtsUs = -1L
        val targetRenderPtsUs = targetMs * 1000L

        var prePrimeDirectTs = 0L
        var postPrimeDirectTs = 0L
        var tsBeforeDirect = 0L
        var tsAfterDirect = 0L
        var currentViewWidth = 0
        var currentViewHeight = 0

        var capturedBitmap: Bitmap? = null
        var isBitmapNull = true
        var isBitmapBlack = true
        var nonZeroPixels = 0
        var tsBeforeBmp = 0L
        var tsAfterBmp = 0L
        var pairedCapturePotentiallyUsable = false
        var captureStatusDescription = "unsettled"

        var viewSurface: Surface? = null
        var renderTargetSurface: Surface? = null
        var enhancementSession: EnhancementSession? = null
        var codec: MediaCodec? = null
        var extractor: MediaExtractor? = null
        var afd: AssetFileDescriptor? = null

        try {
            if (requestedMode != "original" && requestedMode != "upscale") {
                stageErrors["mode_validation"] = "Unsupported or invalid requested mode: $requestedMode"
                actualRoute = "invalid_mode_rejected"
                return
            }

            viewSurface = Surface(surfaceTexture)

            if (requestedMode == "upscale") {
                val gmsCheck = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(this)
                val gmsOk = (gmsCheck == ConnectionResult.SUCCESS)
                readinessInfo["gms_available"] = gmsOk
                readinessInfo["gms_status_code"] = gmsCheck

                if (!gmsOk) {
                    creation.skip("gms_unavailable")
                    stageErrors["gms_readiness"] = "Google Play Services unavailable (code $gmsCheck)"
                    actualRoute = "original_fallback"
                    renderTargetSurface = viewSurface
                } else {
                    val client = Enhancement.getClient(this)
                    val deviceSupported = try {
                        Tasks.await(client.isDeviceSupported(), 5, TimeUnit.SECONDS)
                    } catch (e: Exception) {
                        val statusCode = (e as? ApiException)?.statusCode ?: -1
                        stageErrors["device_support_check"] = "Error $statusCode: ${e.message}"
                        false
                    }
                    readinessInfo["device_supported"] = deviceSupported

                    val moduleInstalled = try {
                        Tasks.await(client.isModuleInstalled(), 5, TimeUnit.SECONDS)
                    } catch (e: Exception) {
                        val statusCode = (e as? ApiException)?.statusCode ?: -1
                        stageErrors["module_installed_check"] = "Error $statusCode: ${e.message}"
                        false
                    }
                    readinessInfo["module_installed"] = moduleInstalled

                    if (!deviceSupported || !moduleInstalled) {
                        creation.skip("readiness_blocker")
                        stageErrors["readiness_blocker"] = "Upscale unsupported/uninstalled: supported=$deviceSupported, installed=$moduleInstalled"
                        actualRoute = "original_fallback"
                        renderTargetSurface = viewSurface
                    } else {
                        val optionFlags = listOf(false, false, false, false, true)
                        readinessInfo["option_flags"] = optionFlags
                        readinessInfo["create_options"] = mapOf(
                            "width" to 960, "height" to 540, "mode" to "SURFACE", "flags" to optionFlags
                        )
                        val createOptions = EnhancementOptions(
                            960, 540, EnhancementMode.SURFACE,
                            false, false, false, false, true
                        )
                        val sessionLatch = CountDownLatch(1)

                        val sessionCallback = object : EnhancementSessionCallback {
                            override fun onSessionCreated(session: EnhancementSession) {
                                releaseLate(creation.arrived("callback_session_created", session))
                                sessionLatch.countDown()
                            }
                            override fun onSessionDisconnected(status: Status) {
                                creation.event("callback_session_disconnected", "status_code" to status.statusCode)
                                stageErrors["session_disconnected"] = status.statusMessage ?: "Disconnected (${status.statusCode})"
                            }
                            override fun onSessionCreationFailed(status: Status) {
                                creation.event("callback_session_creation_failed", "status_code" to status.statusCode)
                                stageErrors["session_creation_failed"] = status.statusMessage ?: "Failed (${status.statusCode})"
                                sessionLatch.countDown()
                            }
                            override fun onSessionDestroyed() { creation.event("callback_session_destroyed") }
                        }

                        creation.submit()
                        val createSessionTask = try {
                            client.createSession(createOptions, sessionCallback)
                        } catch (e: Exception) {
                            creation.event("submit_threw", "exception" to e.javaClass.name, "status_code" to apiCode(e))
                            throw e // preserve the historical pipeline error on a synchronous throw
                        }
                        createSessionTask.addOnCompleteListener(Executor { it.run() }) { task ->
                            val state = when {
                                task.isCanceled -> "cancelled"
                                task.isSuccessful -> "success"
                                else -> "failed"
                            }
                            releaseLate(creation.arrived("task_complete", if (task.isSuccessful) task.result else null,
                                "outcome" to state, "exception" to task.exception?.javaClass?.name,
                                "status_code" to apiCode(task.exception)))
                        }
                        var waitTimedOut = false
                        creation.event("await_start", "limit_ms" to 10_000)
                        val taskSession = try {
                            Tasks.await(createSessionTask, 10, TimeUnit.SECONDS).also {
                                creation.event("await_end", "outcome" to "success")
                            }
                        } catch (e: Exception) {
                            waitTimedOut = e is TimeoutException
                            creation.event("await_end", "outcome" to when {
                                waitTimedOut -> "timeout"
                                e is java.util.concurrent.CancellationException -> "cancelled"
                                else -> "failed"
                            }, "exception" to e.javaClass.name, "status_code" to apiCode(e))
                            val code = apiCode(e) ?: -1
                            stageErrors["create_session_task"] = "Task failed: code $code, ${e.message}"
                            null
                        }
                        creation.event("callback_wait_start", "limit_ms" to 2_000)
                        val signalled = sessionLatch.await(2, TimeUnit.SECONDS)
                        creation.event("callback_wait_end", "signalled" to signalled)

                        enhancementSession = creation.select(taskSession, waitTimedOut)
                        if (enhancementSession == null) {
                            stageErrors["session_setup"] = "Session creation failed to produce a valid session"
                            actualRoute = "original_fallback"
                            renderTargetSurface = viewSurface
                        } else {
                            val enhancementCallback = object : EnhancementCallback {
                                override fun onSurfaceProcessed(timestamp: Long) {
                                    val monoNs = SystemClock.elapsedRealtimeNanos()
                                    synchronized(callbackTimestamps) {
                                        callbackTimestamps.add(timestamp)
                                        callbackMonotonicList.add(monoNs)
                                    }
                                }
                                override fun onBitmapProcessed(bitmap: Bitmap) {}
                                override fun onError(code: Int) {
                                    val desc = EnhancementStatusCode.getStatusCodeString(code)
                                    stageErrors["enhancement_callback_error"] = "Code $code ($desc)"
                                }
                                override fun onCancelled(reason: Int) {
                                    stageErrors["enhancement_callback_cancelled"] = "Reason: $reason"
                                }
                            }

                            enhancementSession?.setOutputSurface(viewSurface, createOptions, enhancementCallback)
                            renderTargetSurface = enhancementSession?.getInputSurface()
                            if (renderTargetSurface == null) {
                                stageErrors["session_input_surface"] = "EnhancementSession returned null input surface"
                                actualRoute = "original_fallback"
                                renderTargetSurface = viewSurface
                            } else {
                                actualRoute = "upscale"
                            }
                        }
                    }
                }
            } else {
                actualRoute = "original"
                renderTargetSurface = viewSurface
            }

            if (renderTargetSurface == null) {
                stageErrors["render_target"] = "No valid surface available for decoder configuration"
                return
            }

            afd = assets.openFd("$clip.mp4")
            extractor = MediaExtractor().apply {
                setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            }

            var videoTrackIndex = -1
            var videoFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("video/")) {
                    videoTrackIndex = i
                    videoFormat = format
                    break
                }
            }

            if (videoTrackIndex < 0 || videoFormat == null) {
                stageErrors["extractor"] = "No video track found in $clip.mp4"
                return
            }

            extractor.selectTrack(videoTrackIndex)
            val mime = videoFormat.getString(MediaFormat.KEY_MIME) ?: "video/avc"
            val decoder = MediaCodec.createDecoderByType(mime)
            codec = decoder
            decoderName = decoder.name
            isHardwareDecoder = !decoderName.startsWith("c2.android.") &&
                    !decoderName.startsWith("OMX.google.") &&
                    !decoderName.contains("sw", ignoreCase = true)

            readinessInfo["selected_path"] = actualRoute
            decoder.setOnFrameRenderedListener(object : MediaCodec.OnFrameRenderedListener {
                override fun onFrameRendered(codec: MediaCodec, presentationTimeUs: Long, renderTimeNs: Long) {
                    val frameObj = JSONObject().apply {
                        put("pts_us", presentationTimeUs)
                        put("render_time_ns", renderTimeNs)
                    }
                    renderedFramesList.add(frameObj)
                }
            }, mainHandler)

            decoder.configure(videoFormat, renderTargetSurface, null, 0)
            decoder.start()

            val loopDeadlineMs = SystemClock.elapsedRealtime() + 15000L
            val info = MediaCodec.BufferInfo()
            var isInputEos = false
            var renderedFrameCount = 0
            var streamStartNs = 0L

            while (!isDestroyedFlag.get() && SystemClock.elapsedRealtime() < loopDeadlineMs) {
                if (!isInputEos) {
                    val inIdx = decoder.dequeueInputBuffer(5000L)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                isInputEos = true
                            } else {
                                val ptsUs = extractor.sampleTime
                                decoder.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = decoder.dequeueOutputBuffer(info, 5000L)
                if (outIdx >= 0) {
                    val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    val ptsUs = info.presentationTimeUs

                    if (ptsUs > targetRenderPtsUs) {
                        decoder.releaseOutputBuffer(outIdx, false)
                        if (isEos) break
                        continue
                    }

                    if (info.size > 0) {
                        val nowNs = System.nanoTime()
                        if (firstTimerBoundaryNs == 0L) {
                            firstTimerBoundaryNs = nowNs
                            streamStartNs = nowNs
                        }
                        lastTimerBoundaryNs = nowNs

                        val targetWallNs = streamStartNs + (ptsUs * 1000L)
                        val delayNs = targetWallNs - nowNs
                        if (delayNs > 0L) {
                            Thread.sleep(delayNs / 1_000_000L, (delayNs % 1_000_000L).toInt())
                        }

                        sourcePtsList.add(ptsUs)
                        lastSubmittedPtsUs = ptsUs
                        decoder.releaseOutputBuffer(outIdx, ptsUs * 1000L)
                        renderedFrameCount++

                        if (ptsUs == targetRenderPtsUs) {
                            val drainDeadlineMs = SystemClock.elapsedRealtime() + 350L
                            while (!isDestroyedFlag.get() && SystemClock.elapsedRealtime() < drainDeadlineMs) {
                                val drainOutIdx = decoder.dequeueOutputBuffer(info, 5000L)
                                if (drainOutIdx >= 0) {
                                    decoder.releaseOutputBuffer(drainOutIdx, false)
                                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                        break
                                    }
                                } else if (drainOutIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                                    Thread.sleep(10)
                                }
                            }
                            break
                        }
                    } else {
                        decoder.releaseOutputBuffer(outIdx, false)
                        if (isEos) break
                    }
                }
            }

            val targetTimestampNs = targetRenderPtsUs * 1000L
            val maxAttempts = 6
            val samplingTimeoutMs = 6000L
            val samplingStartMs = SystemClock.elapsedRealtime()

            var selectedAttempt: AttemptResult? = null
            var lastInvalidAttempt: AttemptResult? = null
            var lastInvalidBitmap: Bitmap? = null

            var attemptIndex = 0
            while (attemptIndex < maxAttempts &&
                (SystemClock.elapsedRealtime() - samplingStartMs) < samplingTimeoutMs &&
                !isDestroyedFlag.get()
            ) {
                try {
                    Thread.sleep(550L)
                } catch (_: InterruptedException) {}

                val currentAttemptIndex = attemptIndex
                val attemptState = java.util.concurrent.atomic.AtomicInteger(0) // 0: queued, 1: started, 2: cancelled
                val attemptLatch = CountDownLatch(1)
                var currentAttemptResult: AttemptResult? = null

                mainHandler.post {
                    if (!attemptState.compareAndSet(0, 1)) {
                        return@post
                    }
                    try {
                        if (isDestroyedFlag.get() || !samplingActive.get()) {
                            return@post
                        }
                        val t0 = SystemClock.elapsedRealtimeNanos()
                        val vw = textureView.width
                        val vh = textureView.height
                        val isAttached = textureView.isAttachedToWindow
                        val isAvail = textureView.isAvailable

                        val cachedBefore = synchronized(timestampLock) { lastTextureTimestampNs }
                        val directBefore = textureView.surfaceTexture?.timestamp ?: 0L

                        textureView.postInvalidateOnAnimation()

                        // Platform getBitmap call itself is not preemptible
                        val bmp = if (isAvail && vw > 0 && vh > 0) {
                            try {
                                textureView.getBitmap(1920, 1080)
                            } catch (t: Throwable) {
                                stageErrors["get_bitmap_error"] = t.message ?: t.toString()
                                null
                            }
                        } else {
                            null
                        }

                        val directAfter = textureView.surfaceTexture?.timestamp ?: 0L
                        val cachedAfter = synchronized(timestampLock) { lastTextureTimestampNs }
                        val t1 = SystemClock.elapsedRealtimeNanos()
                        val durationMs = (t1 - t0) / 1_000_000L

                        var nonZeroRgb = 0
                        var nonZeroAlpha = 0
                        if (bmp != null) {
                            val step = 16
                            val w = bmp.width
                            val h = bmp.height
                            for (y in 0 until h step step) {
                                for (x in 0 until w step step) {
                                    val color = bmp.getPixel(x, y)
                                    val a = (color ushr 24) and 0xFF
                                    val r = (color shr 16) and 0xFF
                                    val g = (color shr 8) and 0xFF
                                    val b = color and 0xFF
                                    if (a > 0) {
                                        nonZeroAlpha++
                                    }
                                    if (r > 10 || g > 10 || b > 10) {
                                        nonZeroRgb++
                                    }
                                }
                            }
                        }

                        val isNonEmpty = (bmp != null && nonZeroAlpha > 0 && nonZeroRgb > 0)
                        val isValid = if (actualRoute == "upscale") {
                            val hasTargetCallbackBeforeT0 = synchronized(callbackTimestamps) {
                                var found = false
                                for (i in 0 until callbackTimestamps.size) {
                                    if (callbackTimestamps[i] == targetRenderPtsUs && callbackMonotonicList[i] <= t0) {
                                        found = true
                                        break
                                    }
                                }
                                found
                            }
                            isNonEmpty && directBefore != 0L && directBefore == directAfter && hasTargetCallbackBeforeT0
                        } else {
                            isNonEmpty && directBefore == targetTimestampNs && directAfter == targetTimestampNs
                        }

                        currentAttemptResult = AttemptResult(
                            attemptIndex = currentAttemptIndex,
                            startTimeMonoNs = t0,
                            endTimeMonoNs = t1,
                            durationMs = durationMs,
                            viewWidth = vw,
                            viewHeight = vh,
                            isAttached = isAttached,
                            isAvailable = isAvail,
                            directTsBefore = directBefore,
                            directTsAfter = directAfter,
                            cachedTsBefore = cachedBefore,
                            cachedTsAfter = cachedAfter,
                            bitmap = bmp,
                            nonZeroRgbPixels = nonZeroRgb,
                            nonZeroAlphaPixels = nonZeroAlpha,
                            isValid = isValid
                        )
                    } catch (t: Throwable) {
                        stageErrors["sampling_attempt_error"] = t.message ?: t.toString()
                    } finally {
                        attemptLatch.countDown()
                    }
                }

                val completed = try {
                    attemptLatch.await(1000, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    false
                }

                if (!completed) {
                    if (attemptState.compareAndSet(0, 2)) {
                        // Cancelled pending runnable before it started
                    } else {
                        // Platform getBitmap call itself is not preemptible; let this actual UI call finish before releasing any owned resource
                        while (attemptLatch.count > 0) {
                            try {
                                attemptLatch.await()
                            } catch (_: InterruptedException) {}
                        }
                        currentAttemptResult?.bitmap?.recycle()
                    }
                    stageErrors["capture_timeout"] = "UI sampling attempt timed out"
                    break
                }

                val result = currentAttemptResult
                if (result != null) {
                    val attemptDiag = JSONObject().apply {
                        put("attempt_index", result.attemptIndex)
                        put("start_mono_ns", result.startTimeMonoNs)
                        put("end_mono_ns", result.endTimeMonoNs)
                        put("duration_ms", result.durationMs)
                        put("ui_lifecycle", JSONObject().apply {
                            put("width", result.viewWidth)
                            put("height", result.viewHeight)
                            put("is_attached", result.isAttached)
                            put("is_available", result.isAvailable)
                        })
                        put("direct_timestamp_before_ns", result.directTsBefore)
                        put("direct_timestamp_after_ns", result.directTsAfter)
                        put("cached_timestamp_before_ns", result.cachedTsBefore)
                        put("cached_timestamp_after_ns", result.cachedTsAfter)
                        put("nonzero_rgb_pixels", result.nonZeroRgbPixels)
                        put("nonzero_alpha_pixels", result.nonZeroAlphaPixels)
                        put("is_valid", result.isValid)
                    }
                    attemptsDiagnostics.add(attemptDiag)

                    if (result.isValid) {
                        if (lastInvalidBitmap != null && lastInvalidBitmap != result.bitmap) {
                            lastInvalidBitmap?.recycle()
                            lastInvalidBitmap = null
                        }
                        selectedAttempt = result
                        break
                    } else {
                        if (lastInvalidBitmap != null && lastInvalidBitmap != result.bitmap) {
                            lastInvalidBitmap?.recycle()
                        }
                        lastInvalidBitmap = result.bitmap
                        lastInvalidAttempt = result
                    }
                }

                attemptIndex++
            }

            samplingActive.set(false)
            samplingEndMonoNs = SystemClock.elapsedRealtimeNanos()

            chosenAttempt = selectedAttempt ?: lastInvalidAttempt
            capturedBitmap = chosenAttempt?.bitmap

            if (chosenAttempt != null) {
                currentViewWidth = chosenAttempt.viewWidth
                currentViewHeight = chosenAttempt.viewHeight
                tsBeforeDirect = chosenAttempt.directTsBefore
                tsAfterDirect = chosenAttempt.directTsAfter
                tsBeforeBmp = chosenAttempt.cachedTsBefore
                tsAfterBmp = chosenAttempt.cachedTsAfter
                nonZeroPixels = chosenAttempt.nonZeroRgbPixels
                isBitmapNull = (chosenAttempt.bitmap == null)
                isBitmapBlack = (chosenAttempt.nonZeroRgbPixels == 0)
            } else {
                isBitmapNull = true
                isBitmapBlack = true
            }

            val firstAttempt = attemptsDiagnostics.firstOrNull()
            prePrimeDirectTs = firstAttempt?.optLong("direct_timestamp_before_ns", 0L) ?: 0L
            postPrimeDirectTs = firstAttempt?.optLong("direct_timestamp_after_ns", 0L) ?: 0L

            val isSubmittedTarget = (lastSubmittedPtsUs == targetRenderPtsUs)
            val isStableRoute = (actualRoute == requestedMode)
            val hasNoErrors = synchronized(stageErrors) { stageErrors.isEmpty() }
            val isAttemptValid = chosenAttempt?.isValid == true

            if (actualRoute == "original") {
                if (isAttemptValid && isSubmittedTarget && isStableRoute && hasNoErrors) {
                    pairedCapturePotentiallyUsable = true
                    captureStatusDescription = "usable_paired_capture"
                } else if (!isBitmapNull && !isBitmapBlack) {
                    captureStatusDescription = if (!isAttemptValid || !isSubmittedTarget) {
                        "inconclusive_nonblack_timestamp_mismatch"
                    } else if (!isStableRoute) {
                        "inconclusive_route_mismatch"
                    } else {
                        "inconclusive_stage_errors"
                    }
                } else {
                    captureStatusDescription = "invalid_capture"
                }
            } else if (actualRoute == "upscale") {
                if (isAttemptValid && isSubmittedTarget && isStableRoute && hasNoErrors) {
                    pairedCapturePotentiallyUsable = false
                    captureStatusDescription = "candidate_only"
                } else if (!isBitmapNull && !isBitmapBlack) {
                    captureStatusDescription = if (!isAttemptValid || !isSubmittedTarget) {
                        "inconclusive_nonblack_timestamp_mismatch"
                    } else if (!isStableRoute) {
                        "inconclusive_route_mismatch"
                    } else {
                        "inconclusive_stage_errors"
                    }
                } else {
                    captureStatusDescription = "invalid_capture"
                }
            } else {
                pairedCapturePotentiallyUsable = false
                captureStatusDescription = if (actualRoute == "original_fallback") "fallback" else "invalid_capture"
            }

            if (capturedBitmap != null) {
                val pngFile = File(filesDir, "$runId.png")
                val tmpPng = File(filesDir, "$runId.png.tmp")
                try {
                    FileOutputStream(tmpPng).use { fos ->
                        capturedBitmap?.compress(Bitmap.CompressFormat.PNG, 100, fos)
                        fos.fd.sync()
                    }
                    if (!tmpPng.renameTo(pngFile)) {
                        stageErrors["png_rename"] = "Atomic rename to final PNG failed"
                    }
                } catch (e: Exception) {
                    stageErrors["png_write"] = e.message ?: e.toString()
                }
            }
        } catch (t: Throwable) {
            stageErrors["pipeline_unhandled"] = t.message ?: t.toString()
        } finally {
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            // Fallback playback has already run; observe late creation without delaying the route decision.
            creation.deadline()?.let { deadline ->
                while (!isDestroyedFlag.get()) {
                    val remaining = deadline - SystemClock.elapsedRealtimeNanos()
                    if (remaining <= 0L) break
                    try { TimeUnit.NANOSECONDS.sleep(minOf(remaining, 100_000_000L)) }
                    catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
                }
            }
            val (creationReceipt, sessionHandles) = creation.finish()
            sessionHandles.forEach { try { it.release() } catch (_: Throwable) {} }
            try { extractor?.release() } catch (_: Throwable) {}
            try { afd?.close() } catch (_: Throwable) {}
            try { viewSurface?.release() } catch (_: Throwable) {}

            val jsonFile = File(filesDir, "$runId.json")
            val tmpJson = File(filesDir, "$runId.json.tmp")
            try {
                val (synchronizedTimestamps, synchronizedTextureMono) = synchronized(timestampLock) {
                    Pair(ArrayList(textureTimestampsList), ArrayList(textureMonotonicList))
                }
                val (synchronizedCallbacks, synchronizedCallbackMono) = synchronized(callbackTimestamps) {
                    Pair(ArrayList(callbackTimestamps), ArrayList(callbackMonotonicList))
                }
                val synchronizedRenderedFrames = synchronized(renderedFramesList) { ArrayList(renderedFramesList) }
                val stageErrorsSnapshot = synchronized(stageErrors) { LinkedHashMap(stageErrors) }
                val readinessInfoSnapshot = synchronized(readinessInfo) { LinkedHashMap(readinessInfo) }

                val textureEventsJson = JSONArray()
                for (i in 0 until synchronizedTimestamps.size) {
                    textureEventsJson.put(JSONObject().apply {
                        put("timestamp_ns", synchronizedTimestamps[i])
                        put("elapsed_realtime_ns", synchronizedTextureMono[i])
                    })
                }

                val callbackEventsJson = JSONArray()
                for (i in 0 until synchronizedCallbacks.size) {
                    callbackEventsJson.put(JSONObject().apply {
                        put("pts_us", synchronizedCallbacks[i])
                        put("elapsed_realtime_ns", synchronizedCallbackMono[i])
                    })
                }

                val selectedIndex = if (chosenAttempt?.isValid == true) chosenAttempt.attemptIndex else -1
                val cleanupCutoffNs = chosenAttempt?.endTimeMonoNs ?: samplingEndMonoNs

                val lateCallbacksList = ArrayList<Long>()
                val lateCallbackEventsJson = JSONArray()
                for (i in 0 until synchronizedCallbacks.size) {
                    if (synchronizedCallbackMono[i] > cleanupCutoffNs) {
                        lateCallbacksList.add(synchronizedCallbacks[i])
                        lateCallbackEventsJson.put(JSONObject().apply {
                            put("pts_us", synchronizedCallbacks[i])
                            put("elapsed_realtime_ns", synchronizedCallbackMono[i])
                        })
                    }
                }

                val isCandidateOnly = (actualRoute == "upscale" && captureStatusDescription == "candidate_only" && stageErrorsSnapshot.isEmpty())
                val isTransparent = (chosenAttempt?.nonZeroAlphaPixels ?: 0) == 0
                val isFallback = (actualRoute == "original_fallback")

                val rootJson = JSONObject().apply {
                    put("runId", runId)
                    put("sdk_config", JSONObject().apply {
                        put("compileSdk", 36)
                        put("targetSdk", 35)
                        put("minSdk", 30)
                        put("device_sdk", Build.VERSION.SDK_INT)
                    })
                    put("request", JSONObject().apply {
                        put("requested_mode", requestedMode)
                        put("clip", clip)
                        put("target", targetMs)
                        put("target_pts_us", targetRenderPtsUs)
                        put("is_crypto_content", false)
                    })
                    put("actual_route", actualRoute)
                    put("selected_path", actualRoute)
                    put("is_fallback", isFallback)
                    put("fallback", isFallback)
                    put("selected_attempt_index", selectedIndex)
                    put("decoder", JSONObject().apply {
                        put("name", decoderName)
                        put("is_hardware", isHardwareDecoder)
                    })
                    put("last_submitted_pts_us", lastSubmittedPtsUs)
                    put("timer_boundaries_ns", JSONObject().apply {
                        put("first", firstTimerBoundaryNs)
                        put("last", lastTimerBoundaryNs)
                    })
                    put("requested_queue_size", JSONObject().apply {
                        put("width", 1920)
                        put("height", 1080)
                    })
                    put("layout_view_dims", JSONObject().apply {
                        put("initial_width", viewWidth)
                        put("initial_height", viewHeight)
                        put("current_width", currentViewWidth)
                        put("current_height", currentViewHeight)
                        put("width", currentViewWidth)
                        put("height", currentViewHeight)
                    })
                    put("png_dimensions", JSONObject().apply {
                        put("width", capturedBitmap?.width ?: 0)
                        put("height", capturedBitmap?.height ?: 0)
                    })
                    put("bitmap_sampling", JSONObject().apply {
                        put("is_null", isBitmapNull)
                        put("is_black", isBitmapBlack)
                        put("sampled_non_zero_pixels", nonZeroPixels)
                        put("sampled_non_zero_rgb_pixels", chosenAttempt?.nonZeroRgbPixels ?: 0)
                        put("sampled_non_zero_alpha_pixels", chosenAttempt?.nonZeroAlphaPixels ?: 0)
                        put("is_transparent", isTransparent)
                        put("transparency_status", if (isTransparent) "transparent" else "opaque")
                        put("timestamp_before_ns", tsBeforeBmp)
                        put("timestamp_after_ns", tsAfterBmp)
                        put("direct_timestamp_pre_prime_ns", prePrimeDirectTs)
                        put("direct_timestamp_post_prime_ns", postPrimeDirectTs)
                        put("direct_timestamp_before_ns", tsBeforeDirect)
                        put("direct_timestamp_after_ns", tsAfterDirect)
                        put("paired_capture_potentially_usable", pairedCapturePotentiallyUsable)
                        put("capture_status", captureStatusDescription)
                        put("candidate_only", isCandidateOnly)
                        put("is_fallback", isFallback)
                        put("fallback", isFallback)
                        put("selected_attempt_index", selectedIndex)
                        put("attempts", JSONArray(attemptsDiagnostics))
                    })
                    put("source_pts_us", JSONArray(sourcePtsList))
                    put("callback_timestamps", JSONArray(synchronizedCallbacks))
                    put("callback_monotonic_ns", JSONArray(synchronizedCallbackMono))
                    put("callback_events", callbackEventsJson)
                    put("observed_texture_timestamps", JSONArray(synchronizedTimestamps))
                    put("observed_texture_monotonic_ns", JSONArray(synchronizedTextureMono))
                    put("observed_texture_events", textureEventsJson)
                    put("late_callback_timestamps", JSONArray(lateCallbacksList))
                    put("late_callback_events", lateCallbackEventsJson)
                    put("sampling_timing_ns", JSONObject().apply {
                        put("sampling_end_mono_ns", samplingEndMonoNs)
                    })
                    put("frame_rendered_events", JSONArray(synchronizedRenderedFrames))
                    put("stage_errors", JSONObject(stageErrorsSnapshot as Map<*, *>))
                    put("readiness_info", JSONObject(readinessInfoSnapshot as Map<*, *>))
                    put("session_creation_observation", creationReceipt)
                }
                FileOutputStream(tmpJson).use { fos ->
                    fos.write(rootJson.toString(2).toByteArray(Charsets.UTF_8))
                    fos.fd.sync()
                }
                if (!tmpJson.renameTo(jsonFile)) {
                    // Fallback copy if rename fails across partitions
                    tmpJson.copyTo(jsonFile, overwrite = true)
                    tmpJson.delete()
                }
            } catch (_: Exception) {}
        }
    }
}
