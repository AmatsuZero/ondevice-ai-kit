/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.realtimesr

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AndroidGlesSpatialFrameSRDiagnosticsTest {
    @Test
    fun formatsStageExceptionTypeAndMessage() {
        val diagnostic = formatSpatialFrameFailureDiagnostic(
            stage = "dispatch",
            failure = IllegalStateException("shader failed"),
        )
        assertEquals("stage=dispatch error=IllegalStateException: shader failed", diagnostic)
    }

    @Test
    fun usesStableFallbackWhenMessageIsNullOrBlank() {
        assertEquals(
            "stage=egl_setup error=RuntimeException: no message",
            formatSpatialFrameFailureDiagnostic("egl_setup", RuntimeException()),
        )
        assertEquals(
            "stage=gl_finish error=IllegalArgumentException: no message",
            formatSpatialFrameFailureDiagnostic("gl_finish", IllegalArgumentException("   ")),
        )
    }

    @Test
    fun notifiesListenerAndHandlesNullListener() {
        val received = mutableListOf<String>()
        notifySpatialFrameFailure("engine_prepare", IllegalStateException("compile failed"), received::add)
        assertEquals(listOf("stage=engine_prepare error=IllegalStateException: compile failed"), received)

        notifySpatialFrameFailure("await_ready", RuntimeException("ignored"), null)
    }

    @Test
    fun swallowsThrowingDiagnosticListener() {
        var invoked = false
        notifySpatialFrameFailure("output_allocate", IllegalStateException("alloc failed")) {
            invoked = true
            error("listener boom")
        }
        assertTrue(invoked)
    }
}
