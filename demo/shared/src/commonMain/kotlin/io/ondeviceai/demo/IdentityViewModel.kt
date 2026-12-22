/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Placeholder state holder for the FROZEN_PREVIEW identity & liveness capability.
 * Legacy callback IdentityBridge candidate/template/gallery management has been retired.
 */
data class IdentityViewState(
    val busy: Boolean = false,
    val status: String = "研发暂停 · 未校准，不能给出认证结论。",
    val calibrationState: String = "UNVERIFIED",
    val error: DemoFailure? = null,
)

class IdentityViewModel {
    var state by mutableStateOf(IdentityViewState())
        private set

    val navigationIdle: Boolean get() = !state.busy

    fun cancel() {
        state = state.copy(busy = false, error = null)
    }

    fun leavePage() = cancel()

    fun close() = cancel()
}
