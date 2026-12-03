package io.ondeviceai.realtimesr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CodecReleaseHandoffTest {
    @Test
    fun nextProducerCanAttachOnlyAfterCodecReleaseCompletes() {
        val handoff = CodecReleaseHandoff()
        val events = mutableListOf<String>()
        lateinit var complete: () -> Unit
        handoff.runAfterRelease({ done -> complete = done }) { events += "attach Google" }

        assertTrue(events.isEmpty())
        events += "original released"
        complete()

        assertEquals(listOf("original released", "attach Google"), events)
    }

    @Test
    fun recoverySupersedesABindThatIsStillWaitingAndOnlyRunsOnce() {
        val handoff = CodecReleaseHandoff()
        val events = mutableListOf<String>()
        lateinit var complete: () -> Unit
        handoff.runAfterRelease({ done -> complete = done }) { events += "attach stale Google" }
        handoff.runAfterRelease(null) {
            events += "release Google"
            events += "reopen original"
        }

        assertTrue(events.isEmpty())
        complete()
        complete()

        assertEquals(listOf("release Google", "reopen original"), events)
    }

    @Test
    fun surfaceTeardownSupersedesReturnToOriginalWhileGoogleDecoderCloses() {
        val handoff = CodecReleaseHandoff()
        val events = mutableListOf<String>()
        lateinit var complete: () -> Unit
        handoff.runAfterRelease({ done -> complete = done }) { events += "original" }
        handoff.runAfterRelease(null) { events += "release Google" }
        assertTrue(events.isEmpty())

        complete()

        assertEquals(listOf("release Google"), events)
    }
}
