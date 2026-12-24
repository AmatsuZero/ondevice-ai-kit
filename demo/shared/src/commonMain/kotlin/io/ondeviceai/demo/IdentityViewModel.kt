/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.identity.IdentityCalibrationState
import io.ondeviceai.kmp.identity.IdentityClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class IdentityViewState(
    val busy: Boolean = false,
    val status: String = "尚未查询身份后端",
    val calibrationState: String = "UNVERIFIED",
    val backends: List<CapabilityBackendInfo> = emptyList(),
    val available: Boolean = false,
    val queried: Boolean = false,
    val error: DemoFailure? = null,
)

/** Maps SDK identity discovery without weakening the UNVERIFIED calibration guard. */
fun identityCapabilityStatus(state: IdentityViewState): DemoCapabilityStatus {
    if (state.busy) {
        return DemoCapabilityStatus(DemoCapabilityAvailabilityKind.PREPARING, "正在查询身份后端")
    }
    val unverified = state.calibrationState != IdentityCalibrationState.CALIBRATED.name
    val reason = when {
        state.error != null -> state.error.detail
        state.backends.isNotEmpty() && unverified -> IdentityCalibrationState.UNVERIFIED.name
        state.backends.isNotEmpty() -> state.backends.firstOrNull { !it.available }?.unavailableReason?.name
        state.queried -> "BACKEND_NOT_LINKED"
        else -> null
    }
    return demoAvailability(
        hostPresent = true,
        available = state.available && !unverified,
        queried = state.queried,
        reason = reason,
    )
}

/** State holder for the SDK [IdentityClient]. Verification stays guarded by the SDK calibration policy. */
class IdentityViewModel(
    private val client: IdentityClient = IdentityClient(),
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val workDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    var state by mutableStateOf(IdentityViewState(calibrationState = client.calibrationState.name))
        private set

    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private var queryJob: Job? = null
    private var queryGeneration = 0L
    private var closed = false

    val navigationIdle: Boolean get() = !state.busy

    fun refreshBackends() {
        if (closed) return
        val ticket = ++queryGeneration
        queryJob?.cancel()
        state = state.copy(busy = true, error = null)
        queryJob = scope.launch {
            try {
                val backends = withContext(workDispatcher) { client.listBackends() }
                val available = withContext(workDispatcher) { client.isAvailable(BackendPreference.Auto) }
                if (closed || ticket != queryGeneration) return@launch
                val calibration = client.calibrationState
                state = state.copy(
                    busy = false,
                    calibrationState = calibration.name,
                    backends = backends,
                    available = available,
                    queried = true,
                    status = statusText(calibration, available, backends.size),
                    error = null,
                )
            } catch (_: CancellationException) {
                if (!closed && ticket == queryGeneration) state = state.copy(busy = false)
            } catch (error: Throwable) {
                if (!closed && ticket == queryGeneration) state = state.copy(
                    busy = false,
                    available = false,
                    queried = true,
                    error = DemoFailure.fromThrowable(error),
                )
            } finally {
                if (ticket == queryGeneration) queryJob = null
            }
        }
    }

    private fun statusText(
        calibration: IdentityCalibrationState,
        available: Boolean,
        backendCount: Int,
    ): String = when {
        backendCount == 0 -> "当前没有可用身份后端（BACKEND_NOT_LINKED）"
        calibration == IdentityCalibrationState.UNVERIFIED ->
            "身份后端未校准，不能给出认证结论"
        !available -> "身份后端不可用"
        else -> "身份后端可用，执行核验仍需授权且受校准策略约束"
    }

    fun cancel() {
        queryGeneration++
        queryJob?.cancel()
        queryJob = null
        if (!closed) state = state.copy(busy = false, error = null)
    }

    fun leavePage() = cancel()

    fun close() {
        if (closed) return
        closed = true
        val query = queryJob
        queryGeneration++
        queryJob = null
        query?.cancel()
        state = state.copy(busy = false, error = null)
        scope.launch {
            query?.join()
            runCatching { withContext(workDispatcher) { client.close() } }
            scope.cancel()
        }
    }
}
