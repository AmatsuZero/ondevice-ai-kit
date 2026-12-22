/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import io.ondeviceai.kmp.speech.SpeechClient
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SpeechHostTest {
    @Test
    fun permissionGateDropsBackgroundLeaveAndClosedCallbacksWithoutFalseDenial() {
        var grantedCallback: ((Boolean) -> Unit)? = null
        val host = SpeechHost(
            client = SpeechClient(),
            hasPermission = { false },
            requestPermission = { grantedCallback = it },
            openSettings = {},
            mainDispatcher = Dispatchers.Unconfined,
            workDispatcher = Dispatchers.Unconfined,
        )
        val results = mutableListOf<Boolean>()

        // Background drops pending prompt silently (must not report false / PERMISSION_DENIED).
        host.ensureMicrophonePermission { results += it }
        host.onBackground()
        grantedCallback?.invoke(true)
        assertEquals(emptyList(), results)
        assertEquals(SpeechPhase.IDLE, host.model.state.phase)

        // Foreground + leavePage drops pending prompt silently.
        host.onForeground()
        host.ensureMicrophonePermission { results += it }
        host.leavePage()
        grantedCallback?.invoke(true)
        assertEquals(emptyList(), results)

        // Foreground active prompt forwards genuine grant and genuine denial.
        host.ensureMicrophonePermission { results += it }
        grantedCallback?.invoke(false)
        host.ensureMicrophonePermission { results += it }
        grantedCallback?.invoke(true)
        assertEquals(listOf(false, true), results)

        // Closed host drops calls silently.
        host.close()
        host.ensureMicrophonePermission { results += it }
        assertEquals(listOf(false, true), results)
        assertFalse(host.canManageAsrResources)
        assertTrue(host.model.state.closed)
    }
}
