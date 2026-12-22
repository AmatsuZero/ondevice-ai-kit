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

enum class MultimodalInputKind { IMAGE, VIDEO }

enum class MultimodalPhase { IDLE, RUNNING, CANCELLING, SUCCEEDED, FAILED, CANCELLED }

data class MultimodalState(
    val phase: MultimodalPhase = MultimodalPhase.IDLE,
    val backends: List<CapabilityBackendInfo> = emptyList(),
    val refreshing: Boolean = false,
    val queryFailure: DemoFailure? = null,
    val preference: BackendPreference = BackendPreference.Auto,
    val inputReference: String? = null,
    val inputDisplayName: String? = null,
    val prompt: String = "Describe this image.",
    val tokenBudget: String = "32",
    val outputText: String? = null,
    val failure: DemoFailure? = null,
    val closed: Boolean = false,
    val inputKind: MultimodalInputKind = MultimodalInputKind.IMAGE,
) {
    val controlsEnabled: Boolean
        get() = !closed && phase != MultimodalPhase.RUNNING && phase != MultimodalPhase.CANCELLING

    val canGenerate: Boolean
        get() = controlsEnabled && !inputReference.isNullOrBlank() && prompt.isNotBlank() &&
            (tokenBudget.toIntOrNull() ?: 0) > 0 && backends.isNotEmpty()
}

/**
 * Minimal Demo state holder for multimodal capability.
 * Legacy MultimodalBridge has been retired; optional MLX/LiteRT-LM plugins arrive in Phase C.
 */
class MultimodalViewModel(
    private val availabilityMessage: String = "当前构建未接入多模态后端",
) {
    var onTerminal: DemoTerminalObserver? = null
    var state by mutableStateOf(MultimodalState())
        private set

    fun refreshBackends() {
        if (state.closed) return
        state = state.copy(
            backends = emptyList(),
            refreshing = false,
            queryFailure = DemoFailure("BACKEND_UNAVAILABLE", availabilityMessage),
        )
    }

    fun selectInput(reference: String?, displayName: String?, kind: MultimodalInputKind = MultimodalInputKind.IMAGE) {
        if (state.closed) return
        state = state.copy(
            inputReference = reference,
            inputDisplayName = if (reference == null) null else displayName,
            inputKind = kind,
            outputText = null,
            failure = null,
        )
    }

    fun updatePrompt(prompt: String) {
        if (!state.closed) state = state.copy(prompt = prompt)
    }

    fun updateTokenBudget(budget: String) {
        if (!state.closed) state = state.copy(tokenBudget = budget)
    }

    fun generate() {
        if (state.closed) return
        val failure = DemoFailure("BACKEND_UNAVAILABLE", availabilityMessage)
        state = state.copy(phase = MultimodalPhase.FAILED, failure = failure, outputText = null)
        onTerminal?.invoke(DemoCapabilityId.IMAGE_UNDERSTANDING, DemoRecordOutcome.FAILED, availabilityMessage)
    }

    fun cancel() {
        if (!state.closed && state.phase == MultimodalPhase.RUNNING) {
            state = state.copy(phase = MultimodalPhase.CANCELLED)
        }
    }

    fun leavePage() = cancel()

    fun close() {
        cancel()
        state = state.copy(closed = true)
    }
}
