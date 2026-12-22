/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.multimodal.litertlm

import android.content.Context
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.multimodal.AndroidMultimodalBackendAdapter
import io.ondeviceai.kmp.multimodal.MultimodalBackendProvider
import io.ondeviceai.litertlm.LiteRtLm
import io.ondeviceai.litertlm.LiteRtLmModel
import io.ondeviceai.litertlm.LiteRtLmRuntimeEnvironment
import io.ondeviceai.modelstore.ModelStore
import java.io.File

/**
 * 创建同步进程内 LiteRT-LM 多模态 KMP 后端（仅支持图像输入）。
 */
fun createLiteRtLmMultimodalBackend(
    store: ModelStore,
    model: LiteRtLmModel,
    cacheRoot: File,
    environment: LiteRtLmRuntimeEnvironment = LiteRtLmRuntimeEnvironment.current(),
): MultimodalBackendProvider = AndroidMultimodalBackendAdapter(
    delegate = LiteRtLm.createBackend(store, model, cacheRoot, environment),
    engineFamily = LiteRtLmMultimodalPlugin.ENGINE_FAMILY,
    kind = CapabilityProviderKind.MODEL,
)

/**
 * 创建独立进程版 LiteRT-LM 多模态 KMP 后端（支持固定 0.18.1 文本回调与 Binder 死亡清理屏障）。
 */
fun createLiteRtLmProcessMultimodalBackend(
    context: Context,
    store: ModelStore,
    model: LiteRtLmModel,
    cacheRoot: File,
    environment: LiteRtLmRuntimeEnvironment = LiteRtLmRuntimeEnvironment.current(),
): MultimodalBackendProvider = AndroidMultimodalBackendAdapter(
    delegate = LiteRtLm.createProcessBackend(context, store, model, cacheRoot, environment),
    engineFamily = LiteRtLmMultimodalPlugin.ENGINE_FAMILY,
    kind = CapabilityProviderKind.MODEL,
)
