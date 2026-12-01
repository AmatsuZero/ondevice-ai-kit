package research.vsr.cadence

import android.app.Activity
import android.content.res.AssetFileDescriptor
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class CadenceProbe : Activity() {

    private data class ReleaseRecord(val ptsUs: Long, val targetNs: Long, val submitNs: Long)
    private data class RenderedRecord(val ptsUs: Long, val renderNs: Long, val observedNs: Long)
    private data class TextureUpdateRecord(val textureNs: Long, val observedNs: Long)
    private data class GmsCallbackRecord(val raw: Long, val observedNs: Long)

    private val started = AtomicBoolean(false)
    private val isCancelled = AtomicBoolean(false)

    private lateinit var rootView: FrameLayout
    private lateinit var textureView: TextureView

    private val surfaceLatch = CountDownLatch(1)
    private val layoutLatch = CountDownLatch(1)
    private var surfaceTextureRef: SurfaceTexture? = null

    private val releases = ConcurrentLinkedQueue<ReleaseRecord>()
    private val renderedFrames = ConcurrentLinkedQueue<RenderedRecord>()
    private val textureUpdates = ConcurrentLinkedQueue<TextureUpdateRecord>()
    private val gmsCallbacks = ConcurrentLinkedQueue<GmsCallbackRecord>()

    private val stageErrors = ConcurrentHashMap<String, String>()
    private val readinessInfo = ConcurrentHashMap<String, Any>()
    private val stageTimestamps = ConcurrentHashMap<String, Long>()

    private var workerThread: Thread? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val runId = intent.getStringExtra("runId") ?: intent.getStringExtra("run_id")
            ?: throw IllegalArgumentException("Missing runId")
        require(runId.matches(Regex("^[0-9a-f]{32}$"))) {
            "runId must be lowercase 32 hex: $runId"
        }

        val mode = intent.getStringExtra("mode") ?: throw IllegalArgumentException("Missing mode")
        require(mode == "original" || mode == "upscale") {
            "mode must be original or upscale: $mode"
        }

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        )

        rootView = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        textureView = TextureView(this).apply {
            layoutParams = FrameLayout.LayoutParams(1920, 1080, Gravity.CENTER)
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    surfaceTextureRef = surface
                    surfaceLatch.countDown()
                }

                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}

                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true

                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
                    val obs = System.nanoTime()
                    val stamp = surface.timestamp
                    textureUpdates.add(TextureUpdateRecord(stamp, obs))
                }
            }
            addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
                if (right - left > 0 && bottom - top > 0) {
                    layoutLatch.countDown()
                }
            }
        }

        rootView.addView(textureView)
        setContentView(rootView)

        if (started.compareAndSet(false, true)) {
            workerThread = Thread({
                runCadenceWorker(runId, mode)
            }, "CadenceProbeWorker").apply { start() }
        }
    }

    override fun onDestroy() {
        isCancelled.set(true)
        workerThread?.interrupt()
        super.onDestroy()
    }

    private fun runCadenceWorker(runId: String, mode: String) {
        stageTimestamps["worker_start"] = System.nanoTime()

        var actualRoute = mode
        var renderTargetSurface: Surface? = null
        var enhancementSession: EnhancementSession? = null
        var viewSurface: Surface? = null
        var afd: AssetFileDescriptor? = null
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        var renderThread: HandlerThread? = null

        var decoderName = "unknown"
        var isHwAccelerated = false
        var baseNs = 0L
        var firstPtsUs = -1L
        var lastSourcePtsUs = -1L
        var decodedFrameCount = 0
        var readyWrittenNs = 0L
        var goReceivedNs = 0L
        var decodeEndNs = 0L
        var beforeBitmapTextureNs = -1L
        var afterBitmapTextureNs = -1L
        var finalBitmapSaved = false
        var finalBitmapWidth = 0
        var finalBitmapHeight = 0

        val viewLocation = IntArray(2)

        try {
            if (!surfaceLatch.await(10, TimeUnit.SECONDS) || !layoutLatch.await(10, TimeUnit.SECONDS)) {
                stageErrors["geometry_timeout"] = "TextureView geometry or surface did not settle"
                return
            }
            if (isCancelled.get()) return

            val surfaceTexture = surfaceTextureRef ?: run {
                stageErrors["null_surface_texture"] = "SurfaceTexture was null after latch release"
                return
            }
            viewSurface = Surface(surfaceTexture)

            runOnUiThread {
                textureView.getLocationOnScreen(viewLocation)
            }

            if (mode == "upscale") {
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
                    stageErrors["readiness_blocker"] =
                        "Upscale unsupported/uninstalled: supported=$deviceSupported, installed=$moduleInstalled"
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
                            stageErrors["session_disconnected"] =
                                status.statusMessage ?: "Disconnected (${status.statusCode})"
                        }
                        override fun onSessionCreationFailed(status: Status) {
                            stageErrors["session_creation_failed"] =
                                status.statusMessage ?: "Failed (${status.statusCode})"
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
                                val obs = System.nanoTime()
                                gmsCallbacks.add(GmsCallbackRecord(timestamp, obs))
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

                        enhancementSession.setOutputSurface(viewSurface, createOptions, enhancementCallback)
                        renderTargetSurface = enhancementSession.getInputSurface()
                        if (renderTargetSurface == null) {
                            stageErrors["session_input_surface"] = "EnhancementSession returned null input surface"
                            actualRoute = "original_fallback"
                            renderTargetSurface = viewSurface
                        } else {
                            actualRoute = "upscale"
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

            afd = assets.openFd("fixture-coded.mp4")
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
                stageErrors["video_track"] = "No video track found in asset fixture-coded.mp4"
                return
            }

            extractor.selectTrack(videoTrackIndex)
            val mime = videoFormat.getString(MediaFormat.KEY_MIME) ?: "video/avc"

            codec = MediaCodec.createDecoderByType(mime)
            decoderName = codec.name
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                isHwAccelerated = codec.codecInfo.isHardwareAccelerated
            }

            renderThread = HandlerThread("RenderListenerThread").apply { start() }
            val renderHandler = Handler(renderThread.looper)
            codec.setOnFrameRenderedListener({ _, presentationTimeUs, nanoTime ->
                val obs = System.nanoTime()
                renderedFrames.add(RenderedRecord(presentationTimeUs, nanoTime, obs))
            }, renderHandler)

            codec.configure(videoFormat, renderTargetSurface, null, 0)
            codec.start()

            val readyJson = JSONObject().apply {
                put("runId", runId)
                put("status", "ready")
                put("mode", mode)
                put("actualRoute", actualRoute)
                put("timestampNs", System.nanoTime())
            }
            val readyFile = File(filesDir, "$runId.ready.json")
            writeAtomically(readyFile, readyJson.toString(2))
            readyWrittenNs = System.nanoTime()
            stageTimestamps["ready_written"] = readyWrittenNs

            val goFile = File(filesDir, "$runId.go")
            val goWaitDeadline = System.currentTimeMillis() + 25_000L
            var goFound = false
            while (System.currentTimeMillis() < goWaitDeadline && !isCancelled.get()) {
                if (goFile.exists()) {
                    goFound = true
                    break
                }
                Thread.sleep(25L)
            }

            if (!goFound) {
                stageErrors["go_timeout"] = "Timed out waiting up to 25s for $runId.go"
                return
            }

            goReceivedNs = System.nanoTime()
            stageTimestamps["go_received"] = goReceivedNs

            baseNs = goReceivedNs + 200_000_000L
            stageTimestamps["playback_base"] = baseNs
            val preSleepNs = baseNs - System.nanoTime()
            if (preSleepNs > 0) {
                val ms = preSleepNs / 1_000_000L
                val ns = (preSleepNs % 1_000_000L).toInt()
                Thread.sleep(ms, ns)
            }

            val decodeDeadlineNs = System.nanoTime() + 45_000_000_000L
            val bufferInfo = MediaCodec.BufferInfo()
            var inputEos = false
            var outputEos = false

            while (!outputEos && !isCancelled.get() && System.nanoTime() < decodeDeadlineNs) {
                if (!inputEos) {
                    val inIndex = codec.dequeueInputBuffer(5_000L)
                    if (inIndex >= 0) {
                        val inputBuffer = codec.getInputBuffer(inIndex)
                        if (inputBuffer != null) {
                            val sampleSize = extractor.readSampleData(inputBuffer, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputEos = true
                            } else {
                                val pts = extractor.sampleTime
                                val flags = extractor.sampleFlags
                                codec.queueInputBuffer(inIndex, 0, sampleSize, pts, flags)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIndex = codec.dequeueOutputBuffer(bufferInfo, 5_000L)
                if (outIndex >= 0) {
                    val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    if (bufferInfo.size > 0 || !isEos) {
                        val ptsUs = bufferInfo.presentationTimeUs
                        if (firstPtsUs < 0) {
                            firstPtsUs = ptsUs
                        }
                        val offsetPtsUs = ptsUs - firstPtsUs
                        val targetWallNs = baseNs + (offsetPtsUs * 1000L)
                        val now = System.nanoTime()
                        val oneFrameAheadNs = 33_333_333L
                        val sleepNs = (targetWallNs - oneFrameAheadNs) - now
                        if (sleepNs > 0) {
                            val ms = sleepNs / 1_000_000L
                            val ns = (sleepNs % 1_000_000L).toInt()
                            Thread.sleep(ms, ns)
                        }

                        val submitNs = System.nanoTime()
                        codec.releaseOutputBuffer(outIndex, targetWallNs)
                        releases.add(ReleaseRecord(ptsUs, targetWallNs, submitNs))
                        lastSourcePtsUs = ptsUs
                        decodedFrameCount++
                    } else {
                        codec.releaseOutputBuffer(outIndex, false)
                    }

                    if (isEos) {
                        outputEos = true
                    }
                }
            }

            decodeEndNs = System.nanoTime()
            stageTimestamps["decode_end"] = decodeEndNs

            Thread.sleep(2000L)

            val bitmapLatch = CountDownLatch(1)
            var capturedBitmap: Bitmap? = null
            beforeBitmapTextureNs = surfaceTexture.timestamp
            runOnUiThread {
                try {
                    capturedBitmap = textureView.getBitmap(1920, 1080)
                } catch (e: Exception) {
                    stageErrors["bitmap_capture"] = e.message ?: "getBitmap failed"
                } finally {
                    bitmapLatch.countDown()
                }
            }
            bitmapLatch.await(5, TimeUnit.SECONDS)
            afterBitmapTextureNs = surfaceTexture.timestamp

            capturedBitmap?.let { bmp ->
                finalBitmapWidth = bmp.width
                finalBitmapHeight = bmp.height
                val pngFile = File(filesDir, "$runId.png")
                writeBitmapAtomically(pngFile, bmp)
                finalBitmapSaved = true
            }

        } catch (t: Throwable) {
            stageErrors["fatal_exception"] = "${t.javaClass.simpleName}: ${t.message}"
        } finally {
            try {
                codec?.stop()
            } catch (_: Exception) {}
            try {
                codec?.release()
            } catch (_: Exception) {}
            try {
                extractor?.release()
            } catch (_: Exception) {}
            try {
                afd?.close()
            } catch (_: Exception) {}
            try {
                renderThread?.quitSafely()
            } catch (_: Exception) {}
            try {
                viewSurface?.release()
            } catch (_: Exception) {}

            emitTerminalJson(
                runId = runId,
                mode = mode,
                actualRoute = actualRoute,
                decoderName = decoderName,
                isHwAccelerated = isHwAccelerated,
                baseNs = baseNs,
                firstPtsUs = firstPtsUs,
                lastSourcePtsUs = lastSourcePtsUs,
                decodedFrameCount = decodedFrameCount,
                readyWrittenNs = readyWrittenNs,
                goReceivedNs = goReceivedNs,
                decodeEndNs = decodeEndNs,
                beforeBitmapTextureNs = beforeBitmapTextureNs,
                afterBitmapTextureNs = afterBitmapTextureNs,
                finalBitmapSaved = finalBitmapSaved,
                finalBitmapWidth = finalBitmapWidth,
                finalBitmapHeight = finalBitmapHeight,
                viewLocation = viewLocation
            )

            try {
                Thread.sleep(6000L)
            } catch (_: InterruptedException) {}
        }
    }

    private fun emitTerminalJson(
        runId: String,
        mode: String,
        actualRoute: String,
        decoderName: String,
        isHwAccelerated: Boolean,
        baseNs: Long,
        firstPtsUs: Long,
        lastSourcePtsUs: Long,
        decodedFrameCount: Int,
        readyWrittenNs: Long,
        goReceivedNs: Long,
        decodeEndNs: Long,
        beforeBitmapTextureNs: Long,
        afterBitmapTextureNs: Long,
        finalBitmapSaved: Boolean,
        finalBitmapWidth: Int,
        finalBitmapHeight: Int,
        viewLocation: IntArray
    ) {
        val terminalWrittenNs = System.nanoTime()
        val json = JSONObject().apply {
            put("runId", runId)
            put("mode", mode)
            put("actualRoute", actualRoute)

            put("device", JSONObject().apply {
                put("manufacturer", Build.MANUFACTURER)
                put("model", Build.MODEL)
                put("device", Build.DEVICE)
                put("board", Build.BOARD)
                put("hardware", Build.HARDWARE)
                put("sdkInt", Build.VERSION.SDK_INT)
            })

            put("decoder", JSONObject().apply {
                put("name", decoderName)
                put("hardwareAccelerated", isHwAccelerated)
                put("decodedFrameCount", decodedFrameCount)
            })

            put("gms", JSONObject().apply {
                put("readiness", JSONObject(readinessInfo as Map<*, *>))
                put("callbacksCount", gmsCallbacks.size)
            })

            put("geometry", JSONObject().apply {
                put("rootWidth", rootView.width)
                put("rootHeight", rootView.height)
                put("windowWidth", window.decorView.width)
                put("windowHeight", window.decorView.height)
                put("viewX", viewLocation[0])
                put("viewY", viewLocation[1])
                put("viewWidth", textureView.width)
                put("viewHeight", textureView.height)
            })

            put("timestamps", JSONObject().apply {
                put("readyWrittenNs", readyWrittenNs)
                put("goReceivedNs", goReceivedNs)
                put("baseNs", baseNs)
                put("firstPtsUs", firstPtsUs)
                put("lastSourcePtsUs", lastSourcePtsUs)
                put("decodeEndNs", decodeEndNs)
                put("beforeBitmapTextureNs", beforeBitmapTextureNs)
                put("afterBitmapTextureNs", afterBitmapTextureNs)
                put("terminalWrittenNs", terminalWrittenNs)
                put("stages", JSONObject(stageTimestamps as Map<*, *>))
            })

            put("counters", JSONObject().apply {
                put("decodedFrames", decodedFrameCount)
                put("releasesCount", releases.size)
                put("renderedCount", renderedFrames.size)
                put("textureUpdatesCount", textureUpdates.size)
                put("gmsCallbacksCount", gmsCallbacks.size)
            })

            val relArr = JSONArray()
            for (r in releases) {
                relArr.put(JSONObject().apply {
                    put("ptsUs", r.ptsUs)
                    put("targetNs", r.targetNs)
                    put("submitNs", r.submitNs)
                })
            }
            put("releases", relArr)

            val rendArr = JSONArray()
            for (r in renderedFrames) {
                rendArr.put(JSONObject().apply {
                    put("ptsUs", r.ptsUs)
                    put("renderNs", r.renderNs)
                    put("observedNs", r.observedNs)
                })
            }
            put("onFrameRendered", rendArr)

            val texArr = JSONArray()
            for (t in textureUpdates) {
                texArr.put(JSONObject().apply {
                    put("textureNs", t.textureNs)
                    put("observedNs", t.observedNs)
                })
            }
            put("textureUpdates", texArr)

            val gmsArr = JSONArray()
            for (g in gmsCallbacks) {
                gmsArr.put(JSONObject().apply {
                    put("raw", g.raw)
                    put("observedNs", g.observedNs)
                })
            }
            put("gmsCallbacks", gmsArr)

            put("finalBitmap", JSONObject().apply {
                put("saved", finalBitmapSaved)
                put("width", finalBitmapWidth)
                put("height", finalBitmapHeight)
                put("beforeTextureNs", beforeBitmapTextureNs)
                put("afterTextureNs", afterBitmapTextureNs)
            })

            put("errors", JSONObject(stageErrors as Map<*, *>))
        }

        val terminalFile = File(filesDir, "$runId.json")
        writeAtomically(terminalFile, json.toString(2))
    }

    private fun writeAtomically(targetFile: File, content: String) {
        val tempFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
        FileOutputStream(tempFile).use { fos ->
            fos.write(content.toByteArray(Charsets.UTF_8))
            fos.flush()
            fos.fd.sync()
        }
        if (!tempFile.renameTo(targetFile)) {
            tempFile.copyTo(targetFile, overwrite = true)
            tempFile.delete()
        }
    }

    private fun writeBitmapAtomically(targetFile: File, bitmap: Bitmap) {
        val tempFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
        FileOutputStream(tempFile).use { fos ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, fos)
            fos.flush()
            fos.fd.sync()
        }
        if (!tempFile.renameTo(targetFile)) {
            tempFile.copyTo(targetFile, overwrite = true)
            tempFile.delete()
        }
    }
}
