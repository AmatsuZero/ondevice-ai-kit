/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import io.ondeviceai.kmp.multimodal.MultimodalClient
import java.io.File
import kotlinx.coroutines.*

/** Host wrapper owning input and picker lifecycle; capability behavior stays in the SDK MultimodalClient. */
class MultimodalHost(
    private val store: MultimodalInputStore,
    client: MultimodalClient,
    private val selectFile: ((File?) -> Unit, () -> Unit) -> Unit,
    private val videoStore: MultimodalInputStore? = null,
    private val selectVideo: (((File?) -> Unit, () -> Unit) -> Unit)? = null,
    private val importScope: CoroutineScope? = null,
    private val importDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val modelSetup: MultimodalModelSetupDemoActions? = null,
    private val canSelectInput: () -> Boolean = { true },
    private val capabilityId: DemoCapabilityId = DemoCapabilityId.IMAGE_UNDERSTANDING,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val workDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val initialBackendId: String? = null,
) : MultimodalVideoDemoActions, MultimodalModelSetupDemoActions {
    override val supportsModelSetup get() = modelSetup != null
    override val modelSetupBusy get() = modelSetup?.modelSetupBusy == true
    override val modelSetupStatus get() = modelSetup?.modelSetupStatus
    override fun selectModelBundle() { if (!closed && model.state.controlsEnabled) modelSetup?.selectModelBundle() }
    override fun closeModelSetup() { modelSetup?.closeModelSetup() }
    override fun cancelModelSetup() { modelSetup?.cancelModelSetup() }
    override val supportsVideoInput: Boolean get() = videoStore != null && selectVideo != null
    private var selected: String? = null
    private var selectedStore: MultimodalInputStore = store
    private val storeByRef = mutableMapOf<String, MultimodalInputStore>()
    val model: MultimodalViewModel

    init {
        model = MultimodalViewModel(
            client = client,
            initialBackendId = initialBackendId,
            resolveInputPath = { reference -> (storeByRef[reference] ?: selectedStore).filePath(reference) },
            capabilityId = capabilityId,
            supportsVideo = supportsVideoInput,
            mainDispatcher = mainDispatcher,
            workDispatcher = workDispatcher,
            onInputAcquired = { reference ->
                val owner = storeByRef[reference] ?: selectedStore
                check(owner.retain(reference)) { "Input unavailable" }
            },
            onInputReleased = { reference ->
                val owner = storeByRef[reference] ?: selectedStore
                if (owner.releaseReference(reference) && reference != selected) {
                    storeByRef.remove(reference)
                }
            },
        )
    }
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
        if (video && !supportsVideoInput) {
            model.inputFailed()
            return
        }
        val target = if (video) videoStore else store
        val picker = if (video) selectVideo else selectFile
        if (target == null || picker == null) { model.inputFailed(); return }
        val ticket = ++pickerGeneration
        pendingPicker = ticket
        try {
            picker({ source ->
                if (closed || model.state.closed || pendingPicker != ticket) return@picker
                pendingPicker = null
                if (source != null) {
                    val scope = importScope
                    if (scope == null) {
                        runCatching { target.importImage(source) }
                            .onSuccess { token ->
                                val prev = selected
                                val prevStore = selectedStore
                                storeByRef[token] = target
                                selected = token
                                selectedStore = target
                                if (video) model.selectVideo(token, source.name) else model.selectImage(token, source.name)
                                prev?.let { if (prevStore.remove(it)) storeByRef.remove(it) }
                            }
                            .onFailure { if (!closed && !model.state.closed) model.inputFailed() }
                    } else {
                        val job = scope.launch {
                            try {
                                val token = withContext(importDispatcher) {
                                    target.importImage(source) { ensureActive() }
                                }
                                if (closed || model.state.closed || pickerGeneration != ticket) target.remove(token)
                                else {
                                    val prev = selected
                                    val prevStore = selectedStore
                                    storeByRef[token] = target
                                    selected = token
                                    selectedStore = target
                                    if (video) model.selectVideo(token, source.name) else model.selectImage(token, source.name)
                                    prev?.let { if (prevStore.remove(it)) storeByRef.remove(it) }
                                }
                            } catch (error: CancellationException) {
                                throw error
                            } catch (_: Exception) {
                                if (!closed && !model.state.closed && pickerGeneration == ticket) model.inputFailed()
                            }
                        }
                        imports += job
                        job.invokeOnCompletion { imports.remove(job) }
                    }
                }
            }, {
                if (pendingPicker == ticket) {
                    pendingPicker = null
                    if (!closed && !model.state.closed) model.inputFailed()
                }
            })
        } catch (_: Exception) {
            if (pendingPicker == ticket) pendingPicker = null
            model.inputFailed()
        }
    }

    override fun clearImageFile() {
        pickerGeneration++
        pendingPicker = null
        selected?.let { ref ->
            val owner = storeByRef[ref] ?: selectedStore
            if (owner.remove(ref)) storeByRef.remove(ref)
        }
        selected = null
        if (model.state.inputKind == MultimodalInputKind.VIDEO) {
            model.selectVideo(null, null)
        } else {
            model.selectImage(null, null)
        }
    }

    fun onForeground() {
        if (closed) return
        foreground = true
        if (!model.state.refreshing && model.state.controlsEnabled) model.refreshBackends()
    }
    fun background(preservePicker: Boolean = false) {
        foreground = false
        if (!preservePicker) { pickerGeneration++; pendingPicker = null }
        model.leavePage()
    }
    override fun leaveMultimodalPage() { pickerGeneration++; pendingPicker = null; model.leavePage() }
    fun close() {
        if (closed) return
        closed = true
        closeModelSetup()
        pickerGeneration++
        pendingPicker = null
        imports.toList().forEach(Job::cancel)
        model.close()
        selected?.let { ref ->
            val owner = storeByRef[ref] ?: selectedStore
            if (owner.remove(ref)) storeByRef.remove(ref)
        }
        selected = null
        store.close()
        videoStore?.close()
    }
}
