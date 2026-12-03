package io.ondeviceai.realtimesr

/** Main-thread gate: only the latest action can claim the output after codec release. */
internal class CodecReleaseHandoff {
    private var releasing: Any? = null
    private var pending: (() -> Unit)? = null

    /** [release] starts teardown and calls its completion on the main thread. */
    fun runAfterRelease(release: ((() -> Unit) -> Unit)?, action: () -> Unit) {
        if (release != null) check(releasing == null)
        pending = action
        if (release == null) {
            if (releasing == null) runPending()
            return
        }
        val ticket = Any()
        releasing = ticket
        release {
            if (releasing === ticket) {
                releasing = null
                runPending()
            }
        }
    }

    private fun runPending() {
        val next = pending
        pending = null
        next?.invoke()
    }
}
