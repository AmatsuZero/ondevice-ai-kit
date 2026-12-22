/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class IdentityViewModelTest {
    @Test
    fun frozenPreviewStateRemainsUnverifiedAndIdle() {
        val vm = IdentityViewModel()
        assertEquals("UNVERIFIED", vm.state.calibrationState)
        assertTrue(vm.navigationIdle)
        vm.leavePage()
        assertTrue(vm.navigationIdle)
    }
}
