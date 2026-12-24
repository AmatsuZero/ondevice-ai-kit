package io.ondeviceai.realtimesr

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.SurfaceHolder
import android.view.SurfaceView
import io.ondeviceai.demo.MainActivity
import io.ondeviceai.kmp.realtimesr.RealtimeSRBackends
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PlaybackPausedCase(private val instrumentation: Instrumentation) {
    private val timeoutMs = 20_000L
    private val handler = Handler(Looper.getMainLooper())
    private val eventLock = Any()
    private val frameLock = Any()
    private val framePts = mutableMapOf<FrameId, Long>()
    private val captures = ArrayList<Bitmap>()

    private var records = JSONArray()
    private var swaps = JSONArray()
    private var runId = ""
    private var compareSpatial = false
    private lateinit var outputDir: File
    private lateinit var eventFile: File

    private var session: RealtimePlaybackSession? = null
    private var activity: Activity? = null
    private var surface: SurfaceView? = null
    private var surfaceCallback: SurfaceHolder.Callback? = null

    @Volatile private var runError: String? = null
    @Volatile private var eventWriteError: String? = null

    fun run(arguments: Bundle): Bundle {
        var failure: String? = null
        var lifecycle = JSONObject().put("attempted", false)

        records = JSONArray()
        swaps = JSONArray()
        captures.forEach { if (!it.isRecycled) it.recycle() }
        captures.clear()
        synchronized(frameLock) { framePts.clear() }
        runError = null
        eventWriteError = null

        try {
            runId = arguments.getString("runId").orEmpty()
            check(runId.matches(Regex("[0-9a-f]{32}"))) { "Invalid instrumentation runId" }
            val srCase = arguments.getString("srCase")
            check(srCase == null || srCase == "paused") { "Unexpected srCase: $srCase" }
            compareSpatial = arguments.getString("compareSpatial") == "true"

            val targetContext = instrumentation.targetContext
            val runDir = File(File(targetContext.filesDir, "sr-runs"), runId)
            outputDir = File(File(targetContext.filesDir, "sr-ui"), runId)
            check(outputDir.mkdirs()) { "Cannot create private output directory" }

            val fixture = File(runDir, "fixture.mp4")
            check(fixture.isFile) { "Test fixture missing: ${fixture.absolutePath}" }

            eventFile = File(runDir, "events.jsonl")
            check(eventFile.createNewFile()) { "Cannot create events.jsonl" }

            val launched = instrumentation.startActivitySync(
                Intent(targetContext, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            activity = launched
            val ready = CountDownLatch(1)

            onMain {
                val player = RealtimePlaybackSession(
                    context = launched,
                    useDirectOutput = { false },
                    onRunError = { message -> runError = message },
                    onFrameOffered = { ptsUs, targetNs, id ->
                        synchronized(frameLock) { framePts[id] = ptsUs }
                        appendEvent(id, "decodeRelease", mapOf("ptsUs" to ptsUs, "targetNs" to targetNs))
                    },
                    onSrEvent = { id, stage, fields -> appendEvent(id, stage, fields) }
                )
                session = player

                val created = SurfaceView(launched)
                surface = created
                val callback = object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {
                        player.surfaceCreated(holder.surface)
                        ready.countDown()
                    }

                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                        player.surfaceChanged(holder.surface)
                    }

                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                        player.surfaceDestroyed()
                    }
                }
                surfaceCallback = callback
                created.holder.addCallback(callback)
                launched.setContentView(created)

                player.resume()
                player.start()
                check(player.selectMode(PlaybackMode.ORIGINAL)) { "Original mode was rejected" }
                player.selectSource(Uri.fromFile(fixture))
            }

            check(ready.await(timeoutMs, TimeUnit.MILLISECONDS)) { "Surface not created" }

            val initial = awaitPosition(2)
            runError?.let { error("Playback error: $it") }
            check(onMain { session!!.isPlaying }) { "Playback did not start" }

            onMain { session!!.togglePlayback() }
            awaitCondition("playback paused") { !session!!.isPlaying }

            val surfaceView = surface ?: error("No test-owned SurfaceView")
            var lastLine = readEventLines(eventFile).size
            var generation = -1L
            var identity: Pair<Long, Long>? = null
            val stages = if (compareSpatial) {
                listOf("Original" to "ORIGINAL", "Spatial" to "SPATIAL", "CuNNy" to "CUNNY", "Original" to "ORIGINAL")
            } else {
                listOf("Original" to "ORIGINAL", "CuNNy" to "CUNNY", "Original" to "ORIGINAL")
            }
            var renderSize: Pair<Long, Long>? = null

            for ((index, stage) in stages.withIndex()) {
                val button = stage.first
                val backend = stage.second
                check(onMain { session!!.selectMode(modeFor(backend)) }) { "$backend mode was rejected" }

                val found = awaitSwap(eventFile, lastLine, backend, generation, identity)
                lastLine = found.first
                val swap = found.second
                generation = swap.getLong("generation")

                val nextIdentity = swap.getLong("sourceOrdinal") to swap.getLong("ptsUs")
                if (identity == null) identity = nextIdentity
                else check(identity == nextIdentity) { "Paused preview source identity changed" }

                val submittedSize = swap.getLong("renderWidth") to swap.getLong("renderHeight")
                if (renderSize == null) renderSize = submittedSize
                else check(renderSize == submittedSize) { "Paused preview render size changed" }

                swaps.put(swap)

                val actual = swap.optString("submittedBackend").uppercase(Locale.ROOT)
                val status = awaitStatus(backend, actual)
                val position = awaitPosition(2)
                val measuredSurface = awaitMeasuredSurface(surfaceView)

                repeat(3) {
                    val tick = CountDownLatch(1)
                    measuredSurface.postOnAnimation { tick.countDown() }
                    check(tick.await(2, TimeUnit.SECONDS)) { "No animation tick after paused swap" }
                }

                val bitmap = pixelCopy(measuredSurface)
                check(submittedSize == (bitmap.width.toLong() to bitmap.height.toLong())) {
                    "Paused preview render size does not match capture dimensions"
                }
                captures.add(bitmap)

                val name = "stage-${index + 1}.png"
                FileOutputStream(File(outputDir, name)).use {
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) { "PNG encoding failed" }
                }

                records.put(
                    JSONObject()
                        .put("button", button)
                        .put("backend", backend)
                        .put("position", position.first)
                        .put("status", status)
                        .put("capture", name)
                )
            }

            check(equal(captures.first(), captures.last())) { "First and last full-frame original captures differ" }
            check(captures.drop(1).dropLast(1).none { equal(captures[0], it) }) {
                "An enhanced full-frame capture is identical to the original"
            }
            check(captures.all { it.width.toLong() == renderSize!!.first && it.height.toLong() == renderSize!!.second }) {
                "Paused preview capture dimensions differ from submitted render size"
            }

            onMain { session!!.togglePlayback() }
            val after = awaitPosition(initial.second + 2)
            check(after.second >= initial.second + 2) { "Playback clock did not advance by two seconds" }
            check(after.second < 10) { "Playback advanced beyond the pre-seek range" }
            check(onMain { session!!.isPlaying }) { "Playback did not resume after paused preview" }

            val midpointUs = onMain {
                val current = session!!
                current.durationUs.takeIf { it > 0L }?.div(2L) ?: 15_000_000L
            }
            onMain { session!!.seekTo(midpointUs) }

            val seek = awaitPosition(15)
            check(seek.second in 15..18) { "Seek did not reach approximately halfway: ${seek.first}" }
            check(onMain { session!!.isPlaying }) { "Playback did not continue after seek" }

            val advanced = awaitPosition(seek.second + 2)
            check(advanced.second >= seek.second + 2) { "Playback did not continue after seek" }

            val decodedEnd = SystemClock.elapsedRealtime() + timeoutMs
            var decoded: JSONObject? = null
            while (decoded == null && SystemClock.elapsedRealtime() < decodedEnd) {
                eventWriteError?.let { error("Could not write events.jsonl: $it") }
                decoded = readEvents(eventFile).firstOrNull {
                    isDecodeRelease(it) &&
                        it.optLong("generation", -1) > generation &&
                        it.optLong("ptsUs", -1) >= 14_000_000L
                }
                if (decoded == null) Thread.sleep(100)
            }
            check(decoded != null) { "No decoded frame at or beyond 14s in a new generation after seek" }

            val afterSeekGeneration = decoded!!.getLong("generation")
            records.put(
                JSONObject()
                    .put("type", "seek")
                    .put("displayedAtSeek", seek.first)
                    .put("displayedAfterAdvance", advanced.first)
                    .put("decodedGeneration", afterSeekGeneration)
                    .put("decodedPtsUs", decoded!!.getLong("ptsUs"))
            )

            lifecycle = try {
                runLifecycleCheck(launched, eventFile, advanced.second, afterSeekGeneration)
            } catch (t: Throwable) {
                JSONObject()
                    .put("attempted", true)
                    .put("success", false)
                    .put("failure", t.message ?: t.javaClass.simpleName)
            }

            check(readEvents(eventFile).none { isSwapFailed(it) }) { "swap_failed event recorded" }
            eventWriteError?.let { error("Could not write events.jsonl: $it") }
            runError?.let { error("Playback error: $it") }
        } catch (t: Throwable) {
            failure = t.message ?: t.javaClass.simpleName
        } finally {
            captures.forEach { if (!it.isRecycled) it.recycle() }
            captures.clear()

            try {
                onMain {
                    val callback = surfaceCallback
                    val currentSurface = surface
                    if (callback != null && currentSurface != null) {
                        currentSurface.holder.removeCallback(callback)
                    }
                    session?.close()
                    activity?.finish()
                }
            } catch (cleanupError: Throwable) {
                failure = listOfNotNull(
                    failure,
                    "Playback cleanup failed: ${cleanupError.message ?: cleanupError.javaClass.simpleName}"
                ).joinToString("; ")
            }

            session = null
            activity = null
            surface = null
            surfaceCallback = null

            try {
                val result = JSONObject()
                    .put("runId", runId)
                    .put("records", records)
                    .put("swapEvents", swaps)
                    .put("success", failure == null)
                    .put("failure", failure)
                    .put("lifecycle", lifecycle)
                if (::outputDir.isInitialized) File(outputDir, "result.json").writeText(result.toString())
            } catch (writeError: Throwable) {
                failure = listOfNotNull(
                    failure,
                    "Could not write result.json: ${writeError.message ?: writeError.javaClass.simpleName}"
                ).joinToString("; ")
            }
        }

        return Bundle().apply {
            putString("probeStatus", if (failure == null) "pass" else "fail")
            if (::outputDir.isInitialized) putString("result", File(outputDir, "result.json").absolutePath)
            failure?.let { putString("failure", it) }
        }
    }

    private fun runLifecycleCheck(
        activity: Activity,
        eventFile: File,
        lastBeforeBackground: Int,
        afterSeekGeneration: Long
    ): JSONObject {
        val player = session ?: error("No playback session")
        val stopped = CountDownLatch(1)
        val resumed = CountDownLatch(1)
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(candidate: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(candidate: Activity) = Unit
            override fun onActivityResumed(candidate: Activity) {
                if (candidate === activity) {
                    player.resume()
                    player.start()
                    resumed.countDown()
                }
            }
            override fun onActivityPaused(candidate: Activity) {
                if (candidate === activity) player.pause()
            }
            override fun onActivityStopped(candidate: Activity) {
                if (candidate === activity) {
                    player.stop()
                    stopped.countDown()
                }
            }
            override fun onActivitySaveInstanceState(candidate: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(candidate: Activity) = Unit
        }

        var registered = false
        try {
            onMain { activity.application.registerActivityLifecycleCallbacks(callbacks) }
            registered = true

            check(onMain { activity.moveTaskToBack(true) }) { "Could not move the playback task to background" }
            check(stopped.await(4, TimeUnit.SECONDS)) { "Timed out waiting for playback activity to stop" }

            val resumedEventStart = readEventLines(eventFile).size

            onMain {
                activity.getSystemService(ActivityManager::class.java).appTasks
                    .single { it.taskInfo.id == activity.taskId }.moveToFront()
            }
            check(resumed.await(4, TimeUnit.SECONDS)) { "Timed out waiting for playback activity to resume" }

            val minimumBeforeResume = (lastBeforeBackground - 1).coerceAtLeast(0)
            val positionAfterResume = awaitPosition(minimumBeforeResume)
            check(positionAfterResume.second >= minimumBeforeResume) {
                "Playback position regressed by more than one second after resume"
            }

            val positionAfterAdvance = awaitPosition(positionAfterResume.second + 2)
            check(positionAfterAdvance.second >= positionAfterResume.second + 2) {
                "Playback did not advance by two seconds after resume"
            }

            val minimumPtsUs = (positionAfterResume.second - 1).coerceAtLeast(0).toLong() * 1_000_000L
            val maximumPtsUs = (positionAfterAdvance.second + 1).toLong() * 1_000_000L
            val decodeEnd = SystemClock.elapsedRealtime() + timeoutMs
            var resumedDecode: JSONObject? = null
            while (resumedDecode == null && SystemClock.elapsedRealtime() < decodeEnd) {
                eventWriteError?.let { error("Could not write events.jsonl: $it") }
                resumedDecode = readEventLines(eventFile)
                    .drop(resumedEventStart)
                    .asSequence()
                    .mapNotNull { parseEvent(it) }
                    .firstOrNull {
                        val ptsUs = it.optLong("ptsUs", -1)
                        isDecodeRelease(it) &&
                            it.optLong("generation", -1) > afterSeekGeneration &&
                            ptsUs in minimumPtsUs..maximumPtsUs
                    }
                if (resumedDecode == null) Thread.sleep(100)
            }
            check(resumedDecode != null) {
                "No resumed decodeRelease in a new generation near resumed playback position"
            }

            return JSONObject()
                .put("attempted", true)
                .put("success", true)
                .put("positionBeforeBackground", lastBeforeBackground)
                .put("positionAfterResume", positionAfterResume.second)
                .put("positionAfterResumeAdvance", positionAfterAdvance.second)
                .put("decodedGeneration", resumedDecode!!.getLong("generation"))
                .put("decodedPtsUs", resumedDecode!!.getLong("ptsUs"))
        } finally {
            if (registered) {
                onMain { activity.application.unregisterActivityLifecycleCallbacks(callbacks) }
            }
        }
    }

    private fun awaitCondition(label: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            eventWriteError?.let { error("Could not write events.jsonl: $it") }
            runError?.let { error("Playback error: $it") }
            if (onMain(condition)) return
            Thread.sleep(100)
        }
        error("Timed out waiting for $label")
    }

    private fun awaitPosition(minimumSeconds: Int): Pair<String, Int> {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            eventWriteError?.let { error("Could not write events.jsonl: $it") }
            runError?.let { error("Playback error: $it") }
            val (positionUs, durationUs) = onMain {
                val current = session ?: error("No playback session")
                current.mediaPositionUs to current.durationUs
            }
            val seconds = (positionUs.coerceAtLeast(0L) / 1_000_000L).toInt()
            if (seconds >= minimumSeconds) {
                return (formatTime(positionUs) + " / " + formatTime(durationUs)) to seconds
            }
            Thread.sleep(100)
        }
        error("Timed out waiting for displayed media position >= ${minimumSeconds}s")
    }

    private fun awaitStatus(preferred: String, actual: String): String {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val ready = onMain {
                val current = session ?: error("No playback session")
                !current.isPlaying && current.statusText.contains("暂停预览", ignoreCase = true)
            }
            if (ready) return "Preferred: $preferred; actual: $actual; paused preview"
            Thread.sleep(100)
        }
        error("Timed out waiting for $preferred paused-preview status")
    }

    private fun awaitMeasuredSurface(surface: SurfaceView): SurfaceView {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val size = onMain { surface.width to surface.height }
            if (size.first > 0 && size.second > 0) return surface
            Thread.sleep(100)
        }
        error("SurfaceView has no measured size")
    }

    private fun pixelCopy(surface: SurfaceView): Bitmap {
        val size = onMain { surface.width to surface.height }
        check(size.first > 0 && size.second > 0) { "SurfaceView has no measured size" }
        val bitmap = Bitmap.createBitmap(size.first, size.second, Bitmap.Config.ARGB_8888)
        val latch = CountDownLatch(1)
        var result = PixelCopy.ERROR_UNKNOWN
        onMain {
            PixelCopy.request(surface, bitmap, { code ->
                result = code
                latch.countDown()
            }, handler)
        }
        check(latch.await(timeoutMs, TimeUnit.MILLISECONDS)) { "PixelCopy timed out" }
        check(result == PixelCopy.SUCCESS) { "PixelCopy failed: $result" }
        return bitmap
    }

    private fun awaitSwap(
        file: File,
        fromLine: Int,
        backend: String,
        previousGeneration: Long,
        identity: Pair<Long, Long>?
    ): Pair<Int, JSONObject> {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            eventWriteError?.let { error("Could not write events.jsonl: $it") }
            val lines = readEventLines(file)
            check(lines.none { it.contains("swap_failed", ignoreCase = true) }) { "swap_failed event recorded" }
            for (i in fromLine.coerceAtMost(lines.size) until lines.size) {
                val event = parseEvent(lines[i]) ?: continue
                if (!event.optString("stage").equals("swap", ignoreCase = true)) continue
                if (!event.optBoolean("pausedPreview", false)) continue

                val actual = normalizeBackendLabel(optRaw(event, "submittedBackend") ?: optRaw(event, "backend"))
                if (!backend.equals(actual, ignoreCase = true)) continue

                val gen = event.optLong("generation", -1)
                val id = event.optLong("sourceOrdinal", -1) to event.optLong("ptsUs", -1)
                if (gen <= previousGeneration || id.first < 0 || id.second < 0) continue
                if (identity != null && id != identity) error("Paused preview source identity changed")
                return (i + 1) to event
            }
            Thread.sleep(100)
        }
        error("Timed out waiting for flushed $backend pausedPreview event")
    }

    private fun appendEvent(id: FrameId, stage: String, fields: Map<String, Any?>) {
        if (!::eventFile.isInitialized) return
        val json = JSONObject()
        fields.forEach { (key, value) -> json.put(key, toJsonValue(value)) }
        json.put("stage", stage)
        json.put("generation", id.generation)
        json.put("sourceOrdinal", id.sourceOrdinal.toLong())

        if (!json.has("pausedPreview") && json.has("paused_preview")) {
            json.put("pausedPreview", json.get("paused_preview"))
        }
        if (!json.has("renderWidth") && json.has("width")) {
            json.put("renderWidth", json.get("width"))
        }
        if (!json.has("renderHeight") && json.has("height")) {
            json.put("renderHeight", json.get("height"))
        }
        if (!json.has("ptsUs")) {
            synchronized(frameLock) { framePts[id]?.let { json.put("ptsUs", it) } }
        }
        if (stage.equals("swap", ignoreCase = true)) {
            val label = normalizeBackendLabel(optRaw(json, "submittedBackend") ?: optRaw(json, "backend"))
                ?: if (json.optBoolean("pausedPreview")) {
                    labelForMode(session?.selectedMode ?: PlaybackMode.ORIGINAL)
                } else {
                    null
                }
            if (label != null) json.put("submittedBackend", label)
        }

        synchronized(eventLock) {
            try {
                eventFile.appendText(json.toString() + "\n")
            } catch (t: Throwable) {
                eventWriteError = t.message ?: t.javaClass.simpleName
            }
        }
    }

    private fun readEvents(file: File): List<JSONObject> = readEventLines(file).mapNotNull { parseEvent(it) }

    private fun readEventLines(file: File): List<String> = synchronized(eventLock) {
        if (file.isFile) file.readLines() else emptyList()
    }

    private fun parseEvent(line: String): JSONObject? = try {
        JSONObject(line)
    } catch (_: Exception) {
        null
    }

    private fun optRaw(json: JSONObject, key: String): Any? = if (json.isNull(key)) null else json.opt(key)

    private fun toJsonValue(value: Any?): Any? = when (value) {
        null -> JSONObject.NULL
        is Map<*, *> -> JSONObject().apply {
            value.forEach { (key, item) -> put(key.toString(), toJsonValue(item)) }
        }
        is Iterable<*> -> JSONArray().apply {
            value.forEach { put(toJsonValue(it)) }
        }
        is Array<*> -> JSONArray().apply {
            value.forEach { put(toJsonValue(it)) }
        }
        else -> value
    }

    private fun normalizeBackendLabel(value: Any?): String? {
        val raw = value?.toString() ?: return null
        return when (val upper = raw.uppercase(Locale.ROOT)) {
            "ORIGINAL", "CUNNY", "SPATIAL", "VULKAN", "SYSTEM", "LITERT" -> upper
            else -> when (raw) {
                RealtimeSRBackends.CUNNY -> "CUNNY"
                RealtimeSRBackends.SPATIAL -> "SPATIAL"
                RealtimeSRBackends.VULKAN -> "VULKAN"
                RealtimeSRBackends.SYSTEM -> "SYSTEM"
                RealtimeSRBackends.LITERT -> "LITERT"
                else -> null
            }
        }
    }

    private fun modeFor(backend: String): PlaybackMode = when (backend) {
        "ORIGINAL" -> PlaybackMode.ORIGINAL
        "SPATIAL" -> PlaybackMode.SPATIAL
        "CUNNY" -> PlaybackMode.CUNNY
        "VULKAN" -> PlaybackMode.VULKAN
        "AUTO" -> PlaybackMode.AUTO
        else -> error("Unknown backend: $backend")
    }

    private fun labelForMode(mode: PlaybackMode): String = mode.name.uppercase(Locale.ROOT)

    private fun isDecodeRelease(event: JSONObject): Boolean =
        event.optString("stage").replace("_", "").equals("decoderelease", ignoreCase = true)

    private fun isSwapFailed(event: JSONObject): Boolean =
        event.optString("reason").equals("swap_failed", ignoreCase = true) ||
            event.optString("stage").equals("swap_failed", ignoreCase = true)

    private fun formatTime(us: Long): String {
        val seconds = us.coerceAtLeast(0L) / 1_000_000L
        return "%02d:%02d".format(Locale.ROOT, seconds / 60L, seconds % 60L)
    }

    private fun equal(a: Bitmap, b: Bitmap) = a.sameAs(b)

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
}
