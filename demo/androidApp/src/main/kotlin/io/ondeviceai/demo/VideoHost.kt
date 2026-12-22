/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import io.ondeviceai.kmp.video.VideoSuperResolutionClient

/** UI-thread selection owner. Processing leases outlive retired selections. */
class VideoHost(
    client: VideoSuperResolutionClient,
    resolveInputPath: (String) -> String?,
    private val selectFile: ((String?, String?) -> Unit) -> Unit,
    private val openOutput: (String) -> Unit = {},
    private val shareOutput: (String) -> Unit = {},
    private val releaseInput: (String) -> Unit = {},
    private val closeInputs: () -> Unit = {},
    private val importModel: (() -> Unit)? = null,
) : VideoDemoActions, VideoModelSetupDemoActions {
    override val canImportVideoModel get() = importModel != null
    override val videoProfileDescription get() = if (canImportVideoModel)
        "Android 支持 CuNNy 2× 着色器（GLES 3.1，开箱即用）与 LiteRT ESRGAN 4× 模型（需导入 ESRGAN.tflite）；可在上方显式选择能力类型与倍率。"
    else "Android 支持 CuNNy 2× 着色器（GLES 3.1，开箱即用）。"

    override fun importVideoModel() {
        if (!closed && foreground && model.state.controlsEnabled) importModel?.invoke()
    }

    val model = VideoViewModel(client = client, resolveInputPath = resolveInputPath)
    private var pickerGeneration = 0L
    private var foreground = true
    private var closed = false

    override fun selectVideoFile() {
        if (closed || !foreground || !model.state.controlsEnabled) return
        val generation = ++pickerGeneration
        selectFile { reference, name ->
            if (reference != null) {
                if (!closed && foreground && pickerGeneration == generation) {
                    val old = model.state.inputReference
                    model.selectVideo(reference, name)
                    if (old != null && old != reference) releaseInput(old)
                } else releaseInput(reference)
            }
        }
    }

    override fun clearVideoFile() {
        pickerGeneration++
        val old = model.state.inputReference
        model.selectVideo(null, null)
        old?.let(releaseInput)
    }

    override fun openVideo(reference: String) { if (!closed) openOutput(reference) }
    override fun shareVideo(reference: String) { if (!closed) shareOutput(reference) }
    override fun leavePage() { pickerGeneration++; model.leavePage() }
    fun background(preservePicker: Boolean = false) { foreground = false; if (!preservePicker) pickerGeneration++; model.background() }
    fun foreground() { if (!closed) foreground = true }
    fun close() {
        if (!closed) {
            closed = true
            pickerGeneration++
            model.close()
            model.state.inputReference?.let(releaseInput)
            closeInputs()
        }
    }
}
