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
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.multimodal.MultimodalClient
import io.ondeviceai.kmp.multimodal.MultimodalGenerationEvent
import io.ondeviceai.kmp.multimodal.MultimodalGenerationResult
import io.ondeviceai.kmp.multimodal.MultimodalImageRequest
import io.ondeviceai.kmp.multimodal.MultimodalTextUpdate
import io.ondeviceai.kmp.multimodal.MultimodalVideoRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class MultimodalInputKind { IMAGE, VIDEO }

enum class MultimodalPhase { IDLE, RUNNING, CANCELLING, SUCCEEDED, FAILED, CANCELLED }

data class MultimodalState(
    val phase: MultimodalPhase = MultimodalPhase.IDLE,
    val backends: List<CapabilityBackendInfo> = emptyList(),
    val available: Boolean = false,
    val refreshing: Boolean = false,
    val queryFailure: DemoFailure? = null,
    val preference: BackendPreference = BackendPreference.Auto,
    val inputReference: String? = null,
    val inputDisplayName: String? = null,
    val prompt: String = "Describe this image.",
    val tokenBudget: String = "32",
    val outputText: String? = null,
    val actualBackendId: String? = null,
    val modelIdentity: String? = null,
    val failure: DemoFailure? = null,
    val closed: Boolean = false,
    val inputKind: MultimodalInputKind = MultimodalInputKind.IMAGE,
    val videoSupported: Boolean = false,
) {
    val controlsEnabled: Boolean
        get() = !closed && phase != MultimodalPhase.RUNNING && phase != MultimodalPhase.CANCELLING

    val canGenerate: Boolean
        get() = controlsEnabled && available && !inputReference.isNullOrBlank() && prompt.isNotBlank() &&
            (tokenBudget.toIntOrNull() ?: 0) > 0 &&
            (inputKind != MultimodalInputKind.VIDEO || videoSupported)
}

/** Maps SDK backend discovery to the CMP availability vocabulary shared by Android and iOS. */
fun multimodalCapabilityStatus(state: MultimodalState): DemoCapabilityStatus {
    if (state.refreshing) {
        return DemoCapabilityStatus(DemoCapabilityAvailabilityKind.PREPARING, "正在查询多模态后端")
    }
    val reason = state.queryFailure?.detail
        ?: state.backends.firstOrNull { !it.available }?.unavailableReason?.name
    return demoAvailability(
        hostPresent = true,
        available = state.available,
        queried = state.backends.isNotEmpty() || state.queryFailure != null,
        reason = reason,
    )
}

/**
 * Shared Demo state holder for the SDK [MultimodalClient].
 *
 * The Demo owns picker/input storage and UI state; backend discovery, availability,
 * selection, generation and cancellation stay in the SDK client.
 */
class MultimodalViewModel(
    private val client: MultimodalClient = MultimodalClient(emptyList()),
    private val resolveInputPath: (String) -> String? = { null },
    private val capabilityId: DemoCapabilityId = DemoCapabilityId.IMAGE_UNDERSTANDING,
    val supportsVideo: Boolean = false,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val workDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val onInputAcquired: ((String) -> Unit)? = null,
    private val onInputReleased: ((String) -> Unit)? = null,
    private val initialBackendId: String? = null,
) {
    val showBackendPicker: Boolean get() = initialBackendId != null

    var onTerminal: DemoTerminalObserver? = null
    var state by mutableStateOf(
        MultimodalState(
            prompt = if (supportsVideo) "Describe this video." else "Describe this image.",
            videoSupported = supportsVideo,
            preference = if (initialBackendId != null) BackendPreference.Explicit(initialBackendId) else BackendPreference.Auto,
        ),
    )
        private set

    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private var generation = 0L
    private var queryGeneration = 0L
    private var activeJob: Job? = null
    private var queryJob: Job? = null

    fun refreshBackends() {
        if (state.closed) return
        val ticket = ++queryGeneration
        queryJob?.cancel()
        val preference = state.preference
        state = state.copy(refreshing = true, queryFailure = null)
        queryJob = scope.launch {
            try {
                val backends = withContext(workDispatcher) { client.listBackends() }
                val available = withContext(workDispatcher) { client.isAvailable(preference) }
                if (state.closed || ticket != queryGeneration || preference != state.preference) return@launch
                state = state.copy(
                    backends = backends,
                    available = available,
                    refreshing = false,
                    queryFailure = if (available) null else unavailableFailure(preference, backends),
                )
            } catch (_: CancellationException) {
                if (!state.closed && ticket == queryGeneration) {
                    state = state.copy(refreshing = false)
                }
            } catch (error: Throwable) {
                if (!state.closed && ticket == queryGeneration) {
                    state = state.copy(
                        refreshing = false,
                        available = false,
                        queryFailure = DemoFailure.fromThrowable(error),
                    )
                }
            } finally {
                if (ticket == queryGeneration) queryJob = null
            }
        }
    }

    fun selectBackend(id: String) {
        if (state.closed || !showBackendPicker || !state.controlsEnabled) return
        if (state.backends.none { it.backendId == id }) return
        val preference = BackendPreference.Explicit(id)
        if (state.preference == preference) return
        state = state.copy(
            preference = preference,
            available = false,
            queryFailure = null,
            refreshing = false,
            outputText = null,
            failure = null,
            actualBackendId = null,
            modelIdentity = null,
        )
        refreshBackends()
    }

    fun selectInput(
        reference: String?,
        displayName: String?,
        kind: MultimodalInputKind = MultimodalInputKind.IMAGE,
    ) {
        if (state.closed) return
        if (kind == MultimodalInputKind.VIDEO && !supportsVideo) return
        state = state.copy(
            inputReference = reference,
            inputDisplayName = if (reference == null) null else displayName,
            inputKind = kind,
            outputText = null,
            failure = null,
            actualBackendId = null,
            modelIdentity = null,
        )
    }

    fun selectImage(reference: String?, displayName: String?) =
        selectInput(reference, displayName, MultimodalInputKind.IMAGE)

    fun selectVideo(reference: String?, displayName: String?) =
        selectInput(reference, displayName, MultimodalInputKind.VIDEO)

    fun inputFailed() {
        if (state.closed) return
        state = state.copy(failure = DemoFailure("INVALID_INPUT", "无法读取所选输入"))
    }

    fun updatePrompt(prompt: String) {
        if (!state.closed) state = state.copy(prompt = prompt, failure = null)
    }

    fun updateTokenBudget(budget: String) {
        if (!state.closed) state = state.copy(tokenBudget = budget, failure = null)
    }

    fun generate() {
        if (state.closed) return
        if (!state.controlsEnabled) {
            state = state.copy(failure = DemoFailure("BUSY"))
            return
        }
        val input = state.inputReference
        if (input.isNullOrBlank()) {
            failInput("请选择输入")
            return
        }
        val path = resolveInputPath(input)
        if (path.isNullOrBlank()) {
            failInput("输入已失效，请重新选择")
            return
        }
        val prompt = state.prompt.trim()
        if (prompt.isEmpty()) {
            failInput("请输入 Prompt")
            return
        }
        val budget = state.tokenBudget.toIntOrNull()
        if (budget == null || budget <= 0) {
            failInput("Token 预算必须是正整数")
            return
        }

        val ticket = ++generation
        val kind = state.inputKind
        val preference = state.preference
        val streaming = showBackendPicker && kind == MultimodalInputKind.IMAGE
        try {
            onInputAcquired?.invoke(input)
        } catch (_: Throwable) {
            failInput("输入已失效，请重新选择")
            return
        }
        state = state.copy(
            phase = MultimodalPhase.RUNNING,
            outputText = null,
            failure = null,
            actualBackendId = null,
            modelIdentity = null,
        )
        activeJob = scope.launch {
            try {
                val result = if (streaming) {
                    generateImageStreaming(
                        MultimodalImageRequest(path, prompt, budget),
                        preference,
                        ticket,
                    )
                } else {
                    withContext(workDispatcher) {
                        when (kind) {
                            MultimodalInputKind.IMAGE -> client.generateImage(
                                MultimodalImageRequest(path, prompt, budget),
                                preference,
                            )
                            MultimodalInputKind.VIDEO -> client.generateVideo(
                                MultimodalVideoRequest(path, prompt, budget),
                                preference,
                            )
                        }
                    }
                }
                if (ticket != generation || state.closed) return@launch
                state = state.copy(
                    phase = MultimodalPhase.SUCCEEDED,
                    outputText = result.text,
                    actualBackendId = result.actualBackendId,
                    modelIdentity = "${result.model.modelId}@${result.model.modelRevision}/${result.model.runtimeRevision}",
                    failure = null,
                )
                activeJob = null
                terminal(DemoRecordOutcome.COMPLETED, result)
            } catch (_: CancellationException) {
                if (ticket == generation) {
                    activeJob = null
                    state = state.copy(
                        phase = MultimodalPhase.CANCELLED,
                        outputText = if (streaming) null else state.outputText,
                    )
                    terminal(DemoRecordOutcome.CANCELLED)
                }
            } catch (error: Throwable) {
                if (ticket == generation && !state.closed) {
                    val failure = DemoFailure.fromThrowable(error)
                    state = state.copy(
                        phase = MultimodalPhase.FAILED,
                        failure = failure,
                        outputText = if (streaming) null else state.outputText,
                    )
                    activeJob = null
                    terminal(DemoRecordOutcome.FAILED)
                }
            } finally {
                withContext(NonCancellable) {
                    onInputReleased?.invoke(input)
                }
            }
        }
    }

    private suspend fun generateImageStreaming(
        request: MultimodalImageRequest,
        preference: BackendPreference,
        ticket: Long,
    ): MultimodalGenerationResult {
        var completed: MultimodalGenerationResult? = null
        client.generateImageAsFlow(request, preference)
            .flowOn(workDispatcher)
            .collect { event ->
                if (ticket != generation || state.closed) return@collect
                when (event) {
                    is MultimodalGenerationEvent.Update -> updatePartial(event.update, ticket)
                    is MultimodalGenerationEvent.Completed -> completed = event.result
                }
            }
        return checkNotNull(completed)
    }

    private fun updatePartial(update: MultimodalTextUpdate, ticket: Long) {
        if (ticket == generation && state.phase == MultimodalPhase.RUNNING) {
            state = state.copy(outputText = update.text)
        }
    }

    private fun failInput(reason: String) {
        val failure = DemoFailure("INVALID_INPUT", reason)
        state = state.copy(phase = MultimodalPhase.FAILED, failure = failure, outputText = null)
        onTerminal?.invoke(capabilityId, DemoRecordOutcome.FAILED, reason)
    }

    fun cancel() {
        if (state.closed || state.phase != MultimodalPhase.RUNNING) return
        state = state.copy(phase = MultimodalPhase.CANCELLING)
        activeJob?.cancel()
    }

    fun background() = leavePage()

    fun leavePage() {
        cancel()
        queryGeneration++
        queryJob?.cancel()
        queryJob = null
        state = state.copy(refreshing = false, outputText = null, failure = null)
    }

    fun close() {
        if (state.closed) return
        val inFlight = activeJob
        val query = queryJob
        generation++
        queryGeneration++
        activeJob = null
        queryJob = null
        state = state.copy(closed = true, outputText = null, failure = null, queryFailure = null)
        inFlight?.cancel()
        query?.cancel()
        scope.launch {
            inFlight?.join()
            query?.join()
            runCatching { withContext(workDispatcher) { client.close() } }
            scope.cancel()
        }
    }

    private fun unavailableFailure(
        preference: BackendPreference,
        backends: List<CapabilityBackendInfo>,
    ): DemoFailure {
        val reason = when (preference) {
            is BackendPreference.Explicit -> backends.firstOrNull { it.backendId == preference.id }?.let {
                if (it.status == CapabilityStatus.AVAILABLE) null else it.unavailableReason
            }
            else -> backends.firstOrNull { !it.available }?.unavailableReason
        }
        return DemoFailure(
            code = "BACKEND_UNAVAILABLE",
            detail = reason?.name ?: "当前没有可用后端（BACKEND_NOT_LINKED）",
        )
    }

    private fun terminal(outcome: DemoRecordOutcome, result: MultimodalGenerationResult? = null) {
        val summary = when (outcome) {
            DemoRecordOutcome.COMPLETED -> result?.actualBackendId ?: "多模态生成完成"
            DemoRecordOutcome.FAILED -> state.failure?.detail ?: "多模态生成失败"
            DemoRecordOutcome.CANCELLED -> "多模态生成已取消"
        }
        onTerminal?.invoke(capabilityId, outcome, summary)
    }
}
