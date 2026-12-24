package io.ondeviceai.realtimesr

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import io.ondeviceai.demo.MainActivity
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject

class PlaybackGoogleCase(private val instrumentation: Instrumentation) {
    private val targetContext get() = instrumentation.targetContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val done = CountDownLatch(1)
    private val result = Bundle()
    private val watchdog = Runnable { complete("UNVERIFIED", "Probe timed out") }

    @Volatile
    private var finished = false
    private var runId: String? = null
    private var session: GoogleSurfaceSession? = null
    private var activity: Activity? = null
    private var surfaceView: SurfaceView? = null
    private var surfaceCallback: SurfaceHolder.Callback? = null

    fun run(arguments: Bundle): Bundle {
        val requestedRunId = arguments.getString(EXTRA_RUN_ID)
        if (requestedRunId == null || !RUN_ID_PATTERN.matches(requestedRunId)) {
            return failure("Missing or invalid runId")
        }
        runId = requestedRunId
        mainHandler.postDelayed(watchdog, WATCHDOG_MS)
        try {
            if (Build.VERSION.SDK_INT < MIN_SDK_INT) {
                complete("UNSUPPORTED_SDK", "Google SR requires Android 11 (API 30) or newer.")
            } else {
                launchAndProbe(arguments)
            }
        } catch (error: Throwable) {
            Log.e(TAG, "Google SR probe failed", error)
            complete("UNVERIFIED", error.message ?: "Google SR probe failed")
        }

        try {
            if (!done.await(WAIT_MS, TimeUnit.MILLISECONDS)) {
                Log.e(TAG, "Google SR probe did not complete")
                complete("UNVERIFIED", "Probe timed out")
            }
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            Log.e(TAG, "Interrupted while waiting for Google SR probe", error)
            complete("UNVERIFIED", "Probe timed out")
        }
        return result
    }

    private fun failure(message: String, error: Throwable? = null): Bundle {
        mainHandler.removeCallbacks(watchdog)
        return Bundle().apply {
            putString("probeStatus", "fail")
            putString(EXTRA_ERROR, message)
            putString("failure", error?.stackTraceToString() ?: message)
        }
    }

    private fun launchAndProbe(arguments: Bundle) {
        if (finished) return

        val launchIntent = Intent(targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtras(arguments)
        val current = instrumentation.startActivitySync(launchIntent)
        if (!recordActivity(current)) {
            try {
                runOnMainSync { current.finish() }
            } catch (error: Throwable) {
                Log.w(TAG, "Unable to finish MainActivity", error)
            }
            return
        }
        if (finished) return

        runOnMainSync {
            if (finished) return@runOnMainSync

            val surface = SurfaceView(current)
            val callback = object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {}
                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
                override fun surfaceDestroyed(holder: SurfaceHolder) {}
            }
            val accepted = synchronized(lock) {
                if (finished) {
                    false
                } else {
                    surfaceView = surface
                    surfaceCallback = callback
                    true
                }
            }
            if (!accepted) {
                try {
                    surface.holder.removeCallback(callback)
                } catch (error: Throwable) {
                    Log.w(TAG, "Unable to remove surface callback", error)
                }
                return@runOnMainSync
            }

            try {
                surface.holder.addCallback(callback)
                current.setContentView(surface)
            } catch (error: Throwable) {
                synchronized(lock) {
                    if (surfaceView === surface) {
                        surfaceView = null
                        surfaceCallback = null
                    }
                }
                try {
                    surface.holder.removeCallback(callback)
                } catch (cleanupError: Throwable) {
                    Log.w(TAG, "Unable to remove surface callback", cleanupError)
                }
                throw error
            }
        }
        if (finished) return

        val ownedSession = GoogleSurfaceSession(targetContext)
        if (!recordSession(ownedSession)) return
        ownedSession.probe(WIDTH, HEIGHT) { availability ->
            if (availability.state != CHECKING_STATE) {
                mainHandler.post {
                    if (!finished) complete(availability.state, availability.detail)
                }
            }
        }
    }

    private fun recordActivity(current: Activity): Boolean = synchronized(lock) {
        if (finished) false else {
            activity = current
            true
        }
    }

    private fun recordSession(ownedSession: GoogleSurfaceSession): Boolean {
        val accepted = synchronized(lock) {
            if (finished) false else {
                session = ownedSession
                true
            }
        }
        if (!accepted) {
            try {
                ownedSession.close()
            } catch (error: Throwable) {
                Log.e(TAG, "Unable to close Google SR session", error)
            }
        }
        return accepted
    }

    private fun complete(state: String, detail: String) {
        synchronized(lock) {
            if (finished) return
            finished = true
        }
        mainHandler.removeCallbacks(watchdog)
        closeSession()
        val currentRunId = runId
        try {
            if (currentRunId == null) {
                throw IOException("Missing or invalid runId")
            }
            val destination = writeResult(currentRunId, state, detail)
            result.putString("probeStatus", "pass")
            result.putString("runId", currentRunId)
            result.putString("state", state)
            result.putString("detail", detail)
            result.putInt("sdkInt", Build.VERSION.SDK_INT)
            result.putString("resultPath", destination.absolutePath)
        } catch (error: Throwable) {
            Log.e(TAG, "Unable to write Google SR probe result", error)
            result.putString("probeStatus", "fail")
            result.putString(EXTRA_ERROR, error.message ?: "Unable to write probe result")
            result.putString("failure", error.stackTraceToString())
        } finally {
            try {
                cleanupUi()
            } catch (error: Throwable) {
                Log.w(TAG, "Unable to clean up Google SR probe UI", error)
            }
            done.countDown()
        }
    }

    private fun closeSession() {
        val ownedSession: GoogleSurfaceSession?
        synchronized(lock) {
            ownedSession = session
            session = null
        }
        if (ownedSession == null) return
        try {
            ownedSession.close()
        } catch (error: Throwable) {
            Log.e(TAG, "Unable to close Google SR session", error)
        }
    }

    private fun cleanupUi() {
        val currentActivity: Activity?
        val ownedSurface: SurfaceView?
        val ownedCallback: SurfaceHolder.Callback?
        synchronized(lock) {
            currentActivity = activity
            ownedSurface = surfaceView
            ownedCallback = surfaceCallback
            activity = null
            surfaceView = null
            surfaceCallback = null
        }
        if (currentActivity == null && ownedSurface == null && ownedCallback == null) return

        try {
            runOnMainSync {
                if (ownedSurface != null && ownedCallback != null) {
                    try {
                        ownedSurface.holder.removeCallback(ownedCallback)
                    } catch (error: Throwable) {
                        Log.w(TAG, "Unable to remove surface callback", error)
                    }
                }
                try {
                    currentActivity?.finish()
                } catch (error: Throwable) {
                    Log.w(TAG, "Unable to finish MainActivity", error)
                }
            }
        } catch (error: Throwable) {
            Log.w(TAG, "Unable to clean up Google SR probe UI", error)
        }
    }

    private fun runOnMainSync(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            instrumentation.runOnMainSync(block)
        }
    }

    private fun writeResult(runId: String, state: String, detail: String): File {
        val directory = File(targetContext.filesDir, "sr-google")
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Unable to create probe result directory")
        }

        val destination = File(directory, "$runId.json")
        val lockFile = File(directory, "$runId.json.lock")
        if (!lockFile.createNewFile()) {
            throw IOException("A probe with this runId is already writing a result")
        }

        try {
            if (destination.exists()) {
                throw IOException("A probe result already exists for this runId")
            }

            val resultJson = JSONObject()
                .put("runId", runId)
                .put("width", WIDTH)
                .put("height", HEIGHT)
                .put("state", state)
                .put("detail", detail)
                .put("sdkInt", Build.VERSION.SDK_INT)

            val gmsVersion = try {
                targetContext.packageManager.getPackageInfo("com.google.android.gms", 0).versionName
            } catch (_: PackageManager.NameNotFoundException) {
                null
            }
            if (gmsVersion != null) {
                resultJson.put("gmsVersion", gmsVersion)
            }

            val temporary = File.createTempFile("$runId.", ".tmp", directory)
            try {
                FileOutputStream(temporary).bufferedWriter(Charsets.UTF_8).use { writer ->
                    writer.write(resultJson.toString())
                }
                Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } finally {
                if (temporary.exists() && !temporary.delete()) {
                    Log.w(TAG, "Unable to remove temporary probe result file")
                }
            }
            return destination
        } finally {
            if (!lockFile.delete()) {
                Log.w(TAG, "Unable to remove probe result lock")
            }
        }
    }

    private companion object {
        const val TAG = "PlaybackGoogleCase"
        const val EXTRA_RUN_ID = "runId"
        const val EXTRA_ERROR = "error"
        const val WIDTH = 1920
        const val HEIGHT = 1080
        const val MIN_SDK_INT = 30
        const val WATCHDOG_MS = 15_000L
        const val WAIT_MS = 30_000L
        const val CHECKING_STATE = "CHECKING"
        val RUN_ID_PATTERN = Regex("[0-9a-f]{32}")
    }
}
