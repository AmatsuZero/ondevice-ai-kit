/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityStatus

/** Shared CMP screen driven by MultimodalViewModel and the SDK MultimodalClient. */
@Composable
fun MultimodalScreen(
    model: MultimodalViewModel,
    actions: MultimodalDemoActions? = null,
    allowVideoInput: Boolean = true,
    videoOnlyInput: Boolean = false,
) {
    val state = model.state
    LaunchedEffect(model) { model.refreshBackends() }

    Text(
        if (videoOnlyInput || state.inputKind == MultimodalInputKind.VIDEO) "视频理解 · 实验性单视频" else "图像理解 · 单图",
        style = MaterialTheme.typography.titleMedium,
    )
    TextButton(
        onClick = model::refreshBackends,
        enabled = state.controlsEnabled && !state.refreshing,
        modifier = Modifier.testTag("multimodal-refresh"),
    ) {
        Text("刷新后端")
    }
    state.queryFailure?.let {
        Text("${it.code} · ${it.detail ?: ""}", Modifier.testTag("multimodal-query-failure"), color = MaterialTheme.colorScheme.error)
    }
    if (model.showBackendPicker) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            state.backends.forEach { backend ->
                val label = when (backend.backendId) {
                    "smolvlm2.android.cpu" -> "CPU"
                    "smolvlm2.android.vulkan" -> "Vulkan"
                    else -> backend.backendId
                }
                val detail = when {
                    backend.status == CapabilityStatus.AVAILABLE -> "可用"
                    else -> backend.unavailableReason?.name ?: backend.status.name
                }
                val selected = state.preference is BackendPreference.Explicit &&
                    (state.preference as BackendPreference.Explicit).id == backend.backendId
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .sizeIn(minHeight = 48.dp)
                        .padding(horizontal = 4.dp)
                        .selectable(
                            selected = selected,
                            enabled = state.controlsEnabled,
                            role = Role.RadioButton,
                            onClick = { model.selectBackend(backend.backendId) },
                        )
                        .testTag("multimodal-backend-" + backend.backendId),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    RadioButton(selected = selected, onClick = null, enabled = state.controlsEnabled)
                    Text("$label · $detail")
                }
            }
        }
    }
    Text(state.inputDisplayName ?: "尚未选择输入", Modifier.testTag("multimodal-input"))
    if (actions != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!videoOnlyInput) TextButton(
            onClick = actions::selectImageFile,
            enabled = state.controlsEnabled,
            modifier = Modifier.testTag("multimodal-select-input"),
        ) {
            Text("选择图片")
        }
        if (allowVideoInput && actions is MultimodalVideoDemoActions && actions.supportsVideoInput) {
            TextButton(
                onClick = actions::selectVideoFile,
                enabled = state.controlsEnabled,
                modifier = Modifier.testTag("multimodal-select-video"),
            ) {
                Text("选择视频")
            }
        }
        TextButton(
            onClick = actions::clearImageFile,
            enabled = state.controlsEnabled && state.inputReference != null,
        ) { Text("清除输入") }
    }
    OutlinedTextField(
        state.prompt,
        model::updatePrompt,
        label = { Text("Prompt") },
        enabled = state.controlsEnabled,
        modifier = Modifier.fillMaxWidth().testTag("multimodal-prompt"),
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = model::generate, enabled = state.canGenerate, modifier = Modifier.testTag("multimodal-generate")) {
            Text("生成")
        }
        if (state.phase == MultimodalPhase.RUNNING || state.phase == MultimodalPhase.CANCELLING) {
            TextButton(
                onClick = model::cancel,
                enabled = state.phase == MultimodalPhase.RUNNING,
                modifier = Modifier.testTag("multimodal-cancel"),
            ) {
                Text(if (state.phase == MultimodalPhase.CANCELLING) "取消中…" else "取消生成")
            }
        }
    }
    state.failure?.let {
        Text("${it.code} · ${it.detail ?: ""}", Modifier.testTag("multimodal-failure"), color = MaterialTheme.colorScheme.error)
    }
    if (model.showBackendPicker || videoOnlyInput) {
        state.actualBackendId?.let {
            Text(it, Modifier.testTag("multimodal-actual-backend"))
        }
    }
    state.outputText?.let { Text(it, Modifier.testTag("multimodal-output")) }
}
