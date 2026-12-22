/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MultimodalViewModelTest {
    @Test
    fun reportsUnavailableBackendWhenNoPluginAttached() {
        val vm = MultimodalViewModel()
        vm.refreshBackends()
        assertNotNull(vm.state.queryFailure)
        assertFalse(vm.state.canGenerate)
        vm.selectInput("img-1", "test.jpg")
        vm.generate()
        assertEquals(MultimodalPhase.FAILED, vm.state.phase)
        assertNotNull(vm.state.failure)
        vm.close()
        assertTrue(vm.state.closed)
    }
}
