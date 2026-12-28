package io.ondeviceai.realtimesr

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.SurfaceHolder
import android.view.SurfaceView
import io.ondeviceai.demo.MainActivity
import io.ondeviceai.demo.PlaybackEnhancementHost
import io.ondeviceai.kmp.realtimesr.RealtimeSRBackends
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PlaybackTimingCase(private val instrumentation: Instrumentation) {
    private var runContextInitialized = false
    private lateinit var runId: String
    private lateinit var runCase: String
    private lateinit var dir: File

    @Volatile private var writer: java.io.BufferedWriter? = null
    @Volatile private var ended = false
    @Volatile private var endedSignaled = false
    @Volatile private var errorSignaled = false
    @Volatile private var errorDetail: String? = null

    private val frames = mutableSetOf<FrameId>()
    private val sourceOrdinals = mutableSetOf<Int>()
    private var frameGeneration: Long? = null
    private var frameSequenceConsistent = true
    private var generation = 0L
    private var lastAudioUs = 0L
    private val swapBackends = mutableMapOf<String, Int>()
    private var displayCount = 0
    private var displayTimingSupported = false
    private var fixtureSha256: String? = null

    private var activeActivity: Activity? = null
    private var activeSession: RealtimePlaybackSession? = null
    private var activeSurface: SurfaceView? = null
    private var activeSurfaceCallback: SurfaceHolder.Callback? = null

    private var surfaceReady = CountDownLatch(1)
    private var endedLatch = CountDownLatch(1)
    private var errorLatch = CountDownLatch(1)
    private var lastResult: Bundle = Bundle()

    fun run(arguments: Bundle): Bundle {
        resetState()
        var result = makeResult("skipped", "srCase not selected")
        try {
            val srCase = arguments.getString("srCase").orEmpty()
            if (srCase.isEmpty() ||
                srCase.equals("paused", ignoreCase = true) ||
                srCase.equals("google", ignoreCase = true)
            ) {
                return result
            }

            val inputRunId = arguments.getString("runId")
            if (inputRunId == null || !RUN_ID_REGEX.matches(inputRunId)) {
                result = makeResult("fail", "invalid runId", "failed")
                return result
            }

            runId = inputRunId
            runCase = srCase
            dir = File(File(instrumentation.targetContext.filesDir, "sr-runs"), runId)
            runContextInitialized = true

            if (!dir.isDirectory && !dir.mkdirs()) {
                result = makeResult("fail", "could not create run directory", "failed")
                return result
            }
            if (listOf("run.json", "events.jsonl", "terminal.json").any { File(dir, it).exists() }) {
                result = makeResult("skipped", "run outputs already exist")
                return result
            }

            writer = File(dir, "events.jsonl").bufferedWriter()

            val fixture = File(dir, "fixture.mp4")
            if (!fixture.isFile) {
                result = endRun(false, "fixture missing or SHA-256 mismatch")
                return result
            }
            val actualFixtureSha256 = sha256(fixture)
            fixtureSha256 = actualFixtureSha256
            val acceptedFixtures = if (runCase in SDK_CASES) SDK_FIXTURE_SHA256S else FIXTURE_SHA256S
            if (actualFixtureSha256 !in acceptedFixtures) {
                result = endRun(false, "fixture missing or SHA-256 mismatch")
                return result
            }
            if (runCase !in ALLOWED_CASES) {
                result = endRun(false, "invalid srCase", "unsupported")
                return result
            }

            val current = instrumentation.startActivitySync(
                Intent(instrumentation.targetContext, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            activeActivity = current

            onMain {
                try {
                    val player = RealtimePlaybackSession(
                        current,
                        externalProcessorFactory = if (runCase in SDK_CASES) {
                            { PlaybackEnhancementHost.SdkFrameProcessor(current.applicationContext) }
                        } else {
                            null
                        },
                        useDirectOutput = { runCase == "original" },
                        useEarlySubmit = { runCase in EARLY_SUBMIT_CASES },
                        onFrameOffered = { ptsUs, targetNs, id -> onFrameOffered(ptsUs, targetNs, id) },
                        onMediaPosition = { mediaUs -> onMediaPosition(mediaUs) },
                        onRunEnded = { onRunEndedCallback() },
                        onRunError = { message -> onRunErrorCallback(message) },
                        onSrEvent = { id, stage, fields -> onSrEvent(id, stage, fields) },
                    )
                    activeSession = player

                    val surface = SurfaceView(current)
                    activeSurface = surface
                    val callback = object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            try {
                                player.surfaceCreated(holder.surface)
                                surfaceReady.countDown()
                            } catch (error: Throwable) {
                                signalError(error.message ?: "surface creation failed")
                                surfaceReady.countDown()
                            }
                        }

                        override fun surfaceChanged(
                            holder: SurfaceHolder,
                            format: Int,
                            width: Int,
                            height: Int
                        ) {
                            runCatching { player.surfaceChanged(holder.surface) }
                                .onFailure { signalError(it.message ?: "surface change failed") }
                        }

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            runCatching { player.surfaceDestroyed() }
                                .onFailure { signalError(it.message ?: "surface destruction failed") }
                        }
                    }
                    activeSurfaceCallback = callback
                    surface.holder.addCallback(callback)
                    current.setContentView(surface)

                    player.start()
                    player.resume()
                    if (runCase !in SDK_CASES) {
                        player.selectMode(modeForCase(runCase))
                        player.selectSource(Uri.fromFile(fixture))
                    }
                } catch (error: Throwable) {
                    signalError(error.message ?: "playback setup failed")
                }
            }

            if (errorLatch.count == 0L) {
                result = endRun(false, errorDetail ?: "playback setup failed")
                return result
            }
            if (!surfaceReady.await(SURFACE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                result = endRun(
                    false,
                    if (errorLatch.count == 0L) errorDetail ?: "playback setup failed" else "Surface not created"
                )
                return result
            }

            if (errorLatch.count == 0L) {
                result = endRun(false, errorDetail ?: "playback error")
                return result
            }

            if (runCase in SDK_CASES) {
                val player = checkNotNull(activeSession)
                val mode = modeForCase(runCase)
                val deadline = SystemClock.elapsedRealtime() + MODE_PROBE_TIMEOUT_MS
                while (!onMain { mode in player.supportedModes } &&
                    errorLatch.count != 0L &&
                    SystemClock.elapsedRealtime() < deadline
                ) {
                    Thread.sleep(50L)
                }
                if (errorLatch.count == 0L) {
                    result = endRun(false, errorDetail ?: "playback setup failed")
                    return result
                }
                val selected = onMain {
                    mode in player.supportedModes &&
                        player.selectMode(mode) &&
                        player.selectedBackendId == sdkBackendForCase(runCase)
                }
                if (!selected) {
                    result = endRun(false, "SDK backend unavailable for $runCase", "unsupported")
                    return result
                }
                onMain { player.selectSource(Uri.fromFile(fixture)) }
            }

            val didEnd = endedLatch.await(PLAYBACK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (didEnd) {
                val errorAfterEnd = errorLatch.await(TRAILING_EVENTS_MS, TimeUnit.MILLISECONDS)
                if (errorAfterEnd) {
                    result = endRun(false, errorDetail ?: "playback error")
                    return result
                }
                result = onMain {
                    val valid = isValidCompletedRun()
                    endRunOnMain(
                        valid,
                        if (valid) "decode/audio complete" else "decode/audio check failed",
                        if (valid) "completed" else "failed"
                    )
                }
                return result
            }

            if (errorLatch.await(0L, TimeUnit.MILLISECONDS)) {
                result = endRun(false, errorDetail ?: "playback error")
                return result
            }
            result = endRun(false, "timed out waiting for playback completion")
            return result
        } catch (error: Throwable) {
            val detail = error.message ?: error.javaClass.simpleName
            result = if (runContextInitialized && !ended && writer != null) {
                runCatching { endRun(false, detail) }.getOrElse { finalizeError ->
                    makeResult(
                        "fail",
                        "run finalization failed: ${finalizeError.message ?: finalizeError.javaClass.simpleName}; $detail",
                        "failed"
                    )
                }
            } else {
                makeResult("fail", detail, "failed")
            }
            result.putString("failure", error.stackTraceToString())
            return result
        } finally {
            try {
                onMain {
                    val surface = activeSurface
                    val callback = activeSurfaceCallback
                    if (surface != null && callback != null) {
                        runCatching { surface.holder.removeCallback(callback) }
                    }
                    try {
                        activeSession?.close()
                    } finally {
                        try {
                            activeActivity?.finish()
                        } finally {
                            activeSession = null
                            activeActivity = null
                            activeSurface = null
                            activeSurfaceCallback = null
                        }
                    }
                }
            } catch (cleanupError: Throwable) {
                result.putString("cleanupFailure", cleanupError.stackTraceToString())
                if (result.getString("status") == "pass") {
                    result.putString("status", "fail")
                    result.putString("probeStatus", "fail")
                    result.putString("caseStatus", "failed")
                    result.putString(
                        "detail",
                        "cleanup failed: ${cleanupError.message ?: cleanupError.javaClass.simpleName}"
                    )
                }
            }
        }
    }

    private fun resetState() {
        closeWriter()
        runContextInitialized = false
        ended = false
        endedSignaled = false
        errorSignaled = false
        errorDetail = null
        frames.clear()
        sourceOrdinals.clear()
        frameGeneration = null
        frameSequenceConsistent = true
        generation = 0L
        lastAudioUs = 0L
        swapBackends.clear()
        displayCount = 0
        displayTimingSupported = false
        fixtureSha256 = null
        surfaceReady = CountDownLatch(1)
        endedLatch = CountDownLatch(1)
        errorLatch = CountDownLatch(1)
        lastResult = Bundle()
    }

    private fun onFrameOffered(ptsUs: Long, targetNs: Long, id: FrameId) {
        if (ended || errorSignaled) return
        generation = id.generation
        if (frameGeneration == null) frameGeneration = id.generation
        else if (frameGeneration != id.generation) frameSequenceConsistent = false
        if (id.loop != 0) frameSequenceConsistent = false
        sourceOrdinals.add(id.sourceOrdinal)
        if (frames.add(id)) {
            append(
                JSONObject()
                    .put("runId", runId)
                    .put("generation", id.generation)
                    .put("loop", id.loop)
                    .put("sourceOrdinal", id.sourceOrdinal)
                    .put("stage", "decodeRelease")
                    .put("ptsUs", ptsUs)
                    .put("targetNs", targetNs)
            )
            if (frames.size % 30 == 0) writer?.flush()
        }
    }

    private fun onMediaPosition(mediaUs: Long) {
        if (ended || errorSignaled) return
        lastAudioUs = mediaUs
    }

    private fun onSrEvent(id: FrameId, stage: String, fields: Map<String, Any?>) {
        if (ended || errorSignaled ||
            stage !in setOf("latch", "srStart", "srEnd", "swap", "display")
        ) return

        generation = id.generation
        if (stage == "swap") {
            val backend = fields["submittedBackend"]?.toString() ?: "unknown"
            swapBackends[backend] = (swapBackends[backend] ?: 0) + 1
            val eglFrameId = (fields["eglFrameId"] as? Number)?.toLong()
            if (eglFrameId != null && eglFrameId >= 0L) displayTimingSupported = true
        }
        if (stage == "display") {
            val displayNs = (fields["displayNs"] as? Number)?.toLong()
            if (displayNs != null && displayNs > 0L) displayCount++
        }

        val line = JSONObject()
            .put("runId", runId)
            .put("generation", id.generation)
            .put("loop", id.loop)
            .put("sourceOrdinal", id.sourceOrdinal)
            .put("stage", stage)
        fields.forEach { (key, value) -> line.put(key, value ?: JSONObject.NULL) }
        append(line)
        if (fields["pausedPreview"] == true) writer?.flush()
    }

    private fun onRunEndedCallback() {
        if (ended || endedSignaled || errorSignaled) return
        endedSignaled = true
        endedLatch.countDown()
    }

    private fun onRunErrorCallback(message: String) {
        if (ended || errorSignaled) return
        signalError(message)
    }

    private fun signalError(message: String) {
        if (ended || errorSignaled) return
        errorSignaled = true
        errorDetail = message.ifBlank { "playback error" }
        errorLatch.countDown()
    }

    private fun append(json: JSONObject) {
        writer?.apply {
            write(json.toString())
            newLine()
        }
    }

    private fun closeWriter() {
        val currentWriter = writer ?: return
        writer = null
        currentWriter.close()
    }

    private fun endRun(completed: Boolean, detail: String, requestedStatus: String = "failed"): Bundle =
        onMain { endRunOnMain(completed, detail, requestedStatus) }

    private fun endRunOnMain(completed: Boolean, detail: String, requestedStatus: String = "failed"): Bundle {
        if (!runContextInitialized) return makeResult("fail", detail, requestedStatus)
        if (ended) return lastResult
        ended = true
        closeWriter()

        val (requested, presented, fallback) = additiveStatusFields()
        val run = JSONObject()
            .put("schemaVersion", 1)
            .put("runId", runId)
            .put("fixtureSha256", fixtureSha256 ?: JSONObject.NULL)
            .put("generation", generation)
            .put("loops", 1)
            .put("mode", modeName(runCase))
            .put("earlySubmitReady", runCase in EARLY_SUBMIT_CASES)
            .put("displayTimingSupported", displayTimingSupported)
            .put("completed", completed)
            .put("requested", requested ?: JSONObject.NULL)
            .put("presented", presented ?: JSONObject.NULL)
            .put("fallback", fallback)
            .apply {
                if (runCase in SDK_CASES) put("pipeline", "sdk")
            }

        val terminal = JSONObject()
            .put("runId", runId)
            .put("case", runCase)
            .put("status", requestedStatus)
            .put("detail", detail)
            .put("frameCallbacks", frames.size)
            .put("lastAudioUs", lastAudioUs)
            .put("presentationSupported", displayTimingSupported)
            .put("swapBackends", JSONObject(swapBackends as Map<*, *>))
            .put("displayCount", displayCount)
            .put("requested", requested ?: JSONObject.NULL)
            .put("presented", presented ?: JSONObject.NULL)
            .put("fallback", fallback)

        atomicJson("run.json", run)
        atomicJson("terminal.json", terminal)

        lastResult = makeResult(
            if (completed) "pass" else "fail",
            detail,
            if (completed) "completed" else requestedStatus
        )
        return lastResult
    }

    private fun additiveStatusFields(): Triple<String?, String?, Boolean> {
        val player = activeSession ?: return Triple(null, null, false)
        val status = player.srStatus
        return Triple(player.selectedBackendId, status.presentedBackendId, status.fellBackToOriginal)
    }

    private fun isValidCompletedRun(): Boolean =
        frames.size == 900 &&
            sourceOrdinals == (0 until 900).toSet() &&
            frameSequenceConsistent &&
            frameGeneration != null &&
            lastAudioUs in 29_000_000L..31_000_000L

    private fun atomicJson(name: String, json: JSONObject) {
        val tmp = File(dir, "$name.tmp")
        FileOutputStream(tmp).use {
            it.write(json.toString().toByteArray(Charsets.UTF_8))
            it.fd.sync()
        }
        check(tmp.renameTo(File(dir, name))) { "Could not finalize $name" }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun makeResult(status: String, detail: String, caseStatus: String? = null): Bundle =
        Bundle().apply {
            putString("status", status)
            putString("probeStatus", status)
            putString("detail", detail)
            caseStatus?.let { putString("caseStatus", it) }
            if (runContextInitialized) {
                putString("runId", runId)
                putString("case", runCase)
            }
        }

    private fun modeForCase(value: String): PlaybackMode = when (value) {
        "cunny", "sdk-cunny" -> PlaybackMode.CUNNY
        "spatial", "spatial-ready", "sdk-spatial" -> PlaybackMode.SPATIAL
        "sdk-vulkan" -> PlaybackMode.VULKAN
        "auto" -> PlaybackMode.AUTO
        else -> PlaybackMode.ORIGINAL
    }

    private fun modeName(value: String): String = when (value) {
        "cunny", "sdk-cunny" -> "CUNNY"
        "spatial", "spatial-ready", "sdk-spatial" -> "SPATIAL"
        "sdk-vulkan" -> "VULKAN"
        "auto" -> "AUTO"
        else -> "ORIGINAL"
    }

    private fun sdkBackendForCase(value: String): String? = when (value) {
        "sdk-spatial" -> RealtimeSRBackends.SPATIAL
        "sdk-vulkan" -> RealtimeSRBackends.VULKAN
        "sdk-cunny" -> RealtimeSRBackends.CUNNY
        else -> null
    }

    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        var value: T? = null
        var failure: Throwable? = null
        instrumentation.runOnMainSync {
            try {
                value = block()
            } catch (error: Throwable) {
                failure = error
            }
        }
        failure?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    companion object {
        private val RUN_ID_REGEX = Regex("[0-9a-f]{32}")
        private val ALLOWED_CASES = setOf(
            "original",
            "original-egl",
            "original-ready",
            "cunny",
            "spatial",
            "spatial-ready",
            "auto",
            "sdk-original",
            "sdk-spatial",
            "sdk-vulkan",
            "sdk-cunny"
        )
        private val SDK_CASES = setOf("sdk-original", "sdk-spatial", "sdk-vulkan", "sdk-cunny")
        private val EARLY_SUBMIT_CASES = setOf("original-ready", "spatial-ready")
        private const val SURFACE_TIMEOUT_MS = 10_000L
        private const val MODE_PROBE_TIMEOUT_MS = 10_000L
        private const val PLAYBACK_TIMEOUT_MS = 120_000L
        private const val TRAILING_EVENTS_MS = 750L

        private val SDK_FIXTURE_SHA256S = setOf(
            "e698bee8c98c3158eb5e99e26f1cbe13334b52557720b2129a3e31dd2fa67dcb",
            "8af9e6fbc626f54ef6e1cf044671020d4014e1c9179f1dcb9764bfbe76a9be22"
        )
        private val FIXTURE_SHA256S = setOf(
            "df677798a8604a7a6289fcf50a0fef3844a047631e0041ae7d5563c55f3746ec",
            "e698bee8c98c3158eb5e99e26f1cbe13334b52557720b2129a3e31dd2fa67dcb"
        )
    }
}
