package research.vsr.surface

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
import java.util.concurrent.TimeUnit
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
        val requestedMode = intent?.getStringExtra("mode") ?: "original"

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
                        runPipeline(runId, requestedMode, st, width, height)
                    }, "SurfaceProbeWorker").start()
                }
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                st.setDefaultBufferSize(1920, 1080)
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                val ts = st.timestamp
                synchronized(timestampLock) {
                    lastTextureTimestampNs = ts
                    textureTimestampsList.add(ts)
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
        surfaceTexture: SurfaceTexture,
        viewWidth: Int,
        viewHeight: Int
    ) {
        val stageErrors = Collections.synchronizedMap(LinkedHashMap<String, String>())
        val readinessInfo = Collections.synchronizedMap(LinkedHashMap<String, Any>())
        val sourcePtsList = ArrayList<Long>()
        val callbackTimestamps = ArrayList<Long>()
        val renderedFramesList = Collections.synchronizedList(ArrayList<JSONObject>())

        var actualRoute = "uninitialized"
        var decoderName = "unknown"
        var isHardwareDecoder = false
        var firstTimerBoundaryNs = 0L
        var lastTimerBoundaryNs = 0L
        var lastSubmittedPtsUs = -1L
        val targetRenderPtsUs = 2000000L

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
                        var sessionFromCallback: EnhancementSession? = null

                        val sessionCallback = object : EnhancementSessionCallback {
                            override fun onSessionCreated(session: EnhancementSession) {
                                sessionFromCallback = session
                                sessionLatch.countDown()
                            }
                            override fun onSessionDisconnected(status: Status) {
                                stageErrors["session_disconnected"] = status.statusMessage ?: "Disconnected (${status.statusCode})"
                            }
                            override fun onSessionCreationFailed(status: Status) {
                                stageErrors["session_creation_failed"] = status.statusMessage ?: "Failed (${status.statusCode})"
                                sessionLatch.countDown()
                            }
                            override fun onSessionDestroyed() {}
                        }

                        val createSessionTask = client.createSession(createOptions, sessionCallback)
                        val taskSession = try {
                            Tasks.await(createSessionTask, 10, TimeUnit.SECONDS)
                        } catch (e: Exception) {
                            val code = (e as? ApiException)?.statusCode ?: -1
                            stageErrors["create_session_task"] = "Task failed: code $code, ${e.message}"
                            null
                        }
                        sessionLatch.await(2, TimeUnit.SECONDS)

                        enhancementSession = taskSession ?: sessionFromCallback
                        if (enhancementSession == null) {
                            stageErrors["session_setup"] = "Session creation failed to produce a valid session"
                            actualRoute = "original_fallback"
                            renderTargetSurface = viewSurface
                        } else {
                            val enhancementCallback = object : EnhancementCallback {
                                override fun onSurfaceProcessed(timestamp: Long) {
                                    synchronized(callbackTimestamps) {
                                        callbackTimestamps.add(timestamp)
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

            afd = assets.openFd("fixture540.mp4")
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
                stageErrors["extractor"] = "No video track found in fixture540.mp4"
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

                        if (ptsUs == targetRenderPtsUs || renderedFrameCount >= 61) {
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

            val settleDeadlineMs = SystemClock.elapsedRealtime() + 1000L
            val targetTimestampNs = targetRenderPtsUs * 1000L
            while (SystemClock.elapsedRealtime() < settleDeadlineMs) {
                var matched = false
                synchronized(timestampLock) {
                    matched = (lastTextureTimestampNs == targetTimestampNs)
                }
                if (matched) break
                Thread.sleep(25)
            }

            val captureLatch = CountDownLatch(1)
            mainHandler.post {
                try {
                    currentViewWidth = textureView.width
                    currentViewHeight = textureView.height

                    prePrimeDirectTs = textureView.surfaceTexture?.timestamp ?: 0L
                    textureView.postInvalidateOnAnimation()
                    try {
                        val probe = textureView.getBitmap(1, 1)
                        probe?.recycle()
                    } catch (_: Throwable) {}
                    postPrimeDirectTs = textureView.surfaceTexture?.timestamp ?: 0L

                    var probeAttempts = 0
                    while (probeAttempts < 10 && (textureView.surfaceTexture?.timestamp ?: 0L) != targetTimestampNs) {
                        probeAttempts++
                        try {
                            val probe = textureView.getBitmap(1, 1)
                            probe?.recycle()
                        } catch (_: Throwable) {}
                        postPrimeDirectTs = textureView.surfaceTexture?.timestamp ?: 0L
                        SystemClock.sleep(20)
                    }

                    tsBeforeDirect = textureView.surfaceTexture?.timestamp ?: 0L
                    synchronized(timestampLock) {
                        tsBeforeBmp = lastTextureTimestampNs
                    }

                    if (textureView.isAvailable) {
                        capturedBitmap = textureView.getBitmap(1920, 1080)
                    } else {
                        stageErrors["capture_view"] = "TextureView unavailable during capture"
                    }

                    tsAfterDirect = textureView.surfaceTexture?.timestamp ?: 0L
                    synchronized(timestampLock) {
                        tsAfterBmp = lastTextureTimestampNs
                    }
                } catch (t: Throwable) {
                    stageErrors["capture_exception"] = t.message ?: t.toString()
                } finally {
                    captureLatch.countDown()
                }
            }
            captureLatch.await(5, TimeUnit.SECONDS)

            isBitmapNull = (capturedBitmap == null)
            capturedBitmap?.let { bmp ->
                val step = 16
                for (y in 0 until bmp.height step step) {
                    for (x in 0 until bmp.width step step)	{
                        val color = bmp.getPixel(x, y)
                        val r = (color shr 16) and 0xFF
                        val g = (color shr 8) and 0xFF
                        val b = color and 0xFF
                        if (r > 10 || g > 10 || b > 10) {
                            nonZeroPixels++
                        }
                    }
                }
                if (nonZeroPixels > 0) {
                    isBitmapBlack = false
                }
            }

            val isSubmittedTarget = (lastSubmittedPtsUs == targetRenderPtsUs)
            val directTimestampsMatchTarget = (tsBeforeDirect == targetTimestampNs && tsAfterDirect == targetTimestampNs)
            val isStableRoute = (actualRoute == requestedMode)
            val hasNoErrors = synchronized(stageErrors) { stageErrors.isEmpty() }

            if (!isBitmapNull && !isBitmapBlack && isSubmittedTarget && directTimestampsMatchTarget && isStableRoute && hasNoErrors) {
                pairedCapturePotentiallyUsable = true
                captureStatusDescription = "usable_paired_capture"
            } else if (!isBitmapNull && !isBitmapBlack) {
                captureStatusDescription = if (!directTimestampsMatchTarget || !isSubmittedTarget) {
                    "inconclusive_nonblack_timestamp_mismatch"
                } else if (!isStableRoute) {
                    "inconclusive_route_mismatch"
                } else {
                    "inconclusive_stage_errors"
                }
            } else {
                captureStatusDescription = "invalid_capture"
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
            try { enhancementSession?.release() } catch (_: Throwable) {}
            try { extractor?.release() } catch (_: Throwable) {}
            try { afd?.close() } catch (_: Throwable) {}
            try { viewSurface?.release() } catch (_: Throwable) {}

            val jsonFile = File(filesDir, "$runId.json")
            val tmpJson = File(filesDir, "$runId.json.tmp")
            try {
                val synchronizedTimestamps = synchronized(timestampLock) { ArrayList(textureTimestampsList) }
                val synchronizedCallbacks = synchronized(callbackTimestamps) { ArrayList(callbackTimestamps) }
                val synchronizedRenderedFrames = synchronized(renderedFramesList) { ArrayList(renderedFramesList) }
                val stageErrorsSnapshot = synchronized(stageErrors) { LinkedHashMap(stageErrors) }
                val readinessInfoSnapshot = synchronized(readinessInfo) { LinkedHashMap(readinessInfo) }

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
                        put("target_pts_us", targetRenderPtsUs)
                        put("is_crypto_content", false)
                    })
                    put("actual_route", actualRoute)
                    put("selected_path", actualRoute)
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
                        put("timestamp_before_ns", tsBeforeBmp)
                        put("timestamp_after_ns", tsAfterBmp)
                        put("direct_timestamp_pre_prime_ns", prePrimeDirectTs)
                        put("direct_timestamp_post_prime_ns", postPrimeDirectTs)
                        put("direct_timestamp_before_ns", tsBeforeDirect)
                        put("direct_timestamp_after_ns", tsAfterDirect)
                        put("paired_capture_potentially_usable", pairedCapturePotentiallyUsable)
                        put("capture_status", captureStatusDescription)
                    })
                    put("source_pts_us", JSONArray(sourcePtsList))
                    put("callback_timestamps", JSONArray(synchronizedCallbacks))
                    put("observed_texture_timestamps", JSONArray(synchronizedTimestamps))
                    put("frame_rendered_events", JSONArray(synchronizedRenderedFrames))
                    put("stage_errors", JSONObject(stageErrorsSnapshot as Map<*, *>))
                    put("readiness_info", JSONObject(readinessInfoSnapshot as Map<*, *>))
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
