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
    fun permissionGateChecksForegroundAndClosedState() {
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
        host.ensureMicrophonePermission { results += it }
        host.onBackground()
        grantedCallback?.invoke(true)
        assertEquals(listOf(false), results)

        host.onForeground()
        host.close()
        host.ensureMicrophonePermission { results += it }
        assertEquals(listOf(false, false), results)
        assertFalse(host.canManageAsrResources)
        assertTrue(host.model.state.closed)
    }
}
