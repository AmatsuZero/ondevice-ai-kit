/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/** Minimal multimodal screen placeholder while Phase C integrates MLX/LiteRT-LM KMP plugins. */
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
    TextButton(onClick = model::refreshBackends, modifier = Modifier.testTag("multimodal-refresh")) {
        Text("刷新后端")
    }
    state.queryFailure?.let {
        Text("${it.code} · ${it.detail ?: ""}", Modifier.testTag("multimodal-query-failure"), color = MaterialTheme.colorScheme.error)
    }
    Text(state.inputDisplayName ?: "尚未选择输入", Modifier.testTag("multimodal-input"))
    if (actions != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!videoOnlyInput) TextButton(onClick = actions::selectImageFile, modifier = Modifier.testTag("multimodal-select-input")) {
            Text("选择图片")
        }
        if (allowVideoInput && actions is MultimodalVideoDemoActions && actions.supportsVideoInput) {
            TextButton(onClick = actions::selectVideoFile, modifier = Modifier.testTag("multimodal-select-video")) {
                Text("选择视频")
            }
        }
        TextButton(onClick = actions::clearImageFile, enabled = state.inputReference != null) { Text("清除输入") }
    }
    OutlinedTextField(state.prompt, model::updatePrompt, label = { Text("Prompt") }, modifier = Modifier.fillMaxWidth())
    Button(onClick = model::generate, enabled = state.canGenerate, modifier = Modifier.testTag("multimodal-generate")) {
        Text("生成")
    }
    state.failure?.let {
        Text("${it.code} · ${it.detail ?: ""}", Modifier.testTag("multimodal-failure"), color = MaterialTheme.colorScheme.error)
    }
    state.outputText?.let { Text(it, Modifier.testTag("multimodal-output")) }
}
