/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import java.io.File
import kotlinx.coroutines.*

/** Minimal host wrapper while Phase C integrates MLX/LiteRT-LM KMP multimodal plugins. */
class MultimodalHost(
    private val store: MultimodalInputStore,
    availabilityMessage: String = "当前构建未接入多模态后端",
    private val selectFile: ((File?) -> Unit, () -> Unit) -> Unit,
    private val videoStore: MultimodalInputStore? = null,
    private val selectVideo: (((File?) -> Unit, () -> Unit) -> Unit)? = null,
    private val importScope: CoroutineScope? = null,
    private val importDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val modelSetup: MultimodalModelSetupDemoActions? = null,
    private val canSelectInput: () -> Boolean = { true },
) : MultimodalVideoDemoActions, MultimodalModelSetupDemoActions {
    override val supportsModelSetup get() = modelSetup != null
    override val modelSetupBusy get() = modelSetup?.modelSetupBusy == true
    override val modelSetupStatus get() = modelSetup?.modelSetupStatus
    override fun selectModelBundle() { if (!closed && model.state.controlsEnabled) modelSetup?.selectModelBundle() }
    override fun closeModelSetup() { modelSetup?.closeModelSetup() }
    override fun cancelModelSetup() { modelSetup?.cancelModelSetup() }
    override val supportsVideoInput: Boolean get() = videoStore != null && selectVideo != null
    val model = MultimodalViewModel(availabilityMessage)
    private var selected: String? = null
    private var selectedStore: MultimodalInputStore = store
    private var pickerGeneration = 0L
    private var pendingPicker: Long? = null
    private var foreground = true
    private var closed = false
    private val imports = mutableSetOf<Job>()

    suspend fun awaitImports() {
        while (imports.isNotEmpty()) imports.toList().joinAll()
    }

    override fun selectImageFile() = selectInput(false)
    override fun selectVideoFile() = selectInput(true)

    private fun selectInput(video: Boolean) {
        if (closed || !foreground || !model.state.controlsEnabled || !canSelectInput()) return
        val target = if (video) videoStore else store
        val picker = if (video) selectVideo else selectFile
        if (target == null || picker == null) return
        val ticket = ++pickerGeneration
        pendingPicker = ticket
        picker({ source ->
            if (closed || model.state.closed || pendingPicker != ticket) return@picker
            pendingPicker = null
            if (source != null) {
                val scope = importScope
                if (scope == null) {
                    runCatching { target.importImage(source) }.onSuccess { token ->
                        val prev = selected
                        val prevStore = selectedStore
                        selected = token
                        selectedStore = target
                        model.selectInput(token, source.name, if (video) MultimodalInputKind.VIDEO else MultimodalInputKind.IMAGE)
                        prev?.let(prevStore::remove)
                    }
                } else {
                    val job = scope.launch {
                        runCatching { withContext(importDispatcher) { target.importImage(source) { ensureActive() } } }
                            .onSuccess { token ->
                                if (closed || model.state.closed || pickerGeneration != ticket) target.remove(token)
                                else {
                                    val prev = selected
                                    val prevStore = selectedStore
                                    selected = token
                                    selectedStore = target
                                    model.selectInput(token, source.name, if (video) MultimodalInputKind.VIDEO else MultimodalInputKind.IMAGE)
                                    prev?.let(prevStore::remove)
                                }
                            }
                    }
                    imports += job
                    job.invokeOnCompletion { imports.remove(job) }
                }
            }
        }, {
            if (pendingPicker == ticket) pendingPicker = null
        })
    }

    override fun clearImageFile() {
        pickerGeneration++
        pendingPicker = null
        selected?.let(selectedStore::remove)
        selected = null
        model.selectInput(null, null)
    }

    fun onForeground() { if (!closed) foreground = true }
    fun background(preservePicker: Boolean = false) {
        foreground = false
        if (!preservePicker) { pickerGeneration++; pendingPicker = null }
        model.leavePage()
    }
    override fun leaveMultimodalPage() { pickerGeneration++; pendingPicker = null; model.leavePage() }
    fun close() {
        closed = true
        pickerGeneration++
        pendingPicker = null
        model.close()
        selected?.let(selectedStore::remove)
        selected = null
        store.close()
        videoStore?.close()
    }
}
