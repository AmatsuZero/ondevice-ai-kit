package io.ondeviceai.realtimesr

import android.app.Instrumentation
import android.os.Bundle

@Suppress("UNUSED_PARAMETER")
internal class PlaybackGoogleCase(instrumentation: Instrumentation) {
    fun run(arguments: Bundle): Bundle = Bundle().apply {
        putString("probeStatus", "fail")
        putString("failure", "Build the CMP AndroidTest APK with -PenableGoogleSr=true.")
    }
}
