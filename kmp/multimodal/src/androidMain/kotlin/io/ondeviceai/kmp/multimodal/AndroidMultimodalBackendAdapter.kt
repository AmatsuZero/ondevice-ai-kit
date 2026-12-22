/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.multimodal

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.toKmpReason
import io.ondeviceai.kmp.core.toKmpStatus
import io.ondeviceai.multimodal.MultimodalGenerationBackend
import io.ondeviceai.multimodal.MultimodalRequest
import io.ondeviceai.multimodal.MultimodalVideoGenerationBackend
import io.ondeviceai.multimodal.MultimodalVideoRequest as NativeVideoRequest
import java.io.File

/**
 * 将原生 Android [MultimodalGenerationBackend]（以及可选的 [MultimodalVideoGenerationBackend]）
 * 适配为统一 KMP [MultimodalBackendProvider]。
 *
 * @param delegate 原生 Android 多模态后端实现。
 * @param engineFamily 跨平台引擎家族名。
 * @param kind 后端执行类型，默认为 [CapabilityProviderKind.MODEL]。
 */
class AndroidMultimodalBackendAdapter(
    private val delegate: MultimodalGenerationBackend,
    override val engineFamily: String,
    override val kind: CapabilityProviderKind = CapabilityProviderKind.MODEL,
) : MultimodalBackendProvider {
    override val backendId: String
        get() = delegate.backendId

    override val supportsVideo: Boolean
        get() = delegate is MultimodalVideoGenerationBackend

    override suspend fun availability(): CapabilityBackendInfo {
        val native = delegate.availability()
        return CapabilityBackendInfo(
            backendId = native.backendId,
            engineFamily = engineFamily,
            kind = kind,
            status = native.status.toKmpStatus(),
            unavailableReason = native.reason?.toKmpReason(),
            minimumOS = native.minOS,
            offline = native.offline,
            requiresModelAssets = kind == CapabilityProviderKind.MODEL,
        )
    }

    override suspend fun generateImage(
        request: MultimodalImageRequest,
        onUpdate: ((MultimodalTextUpdate) -> Unit)?,
    ): MultimodalTextPayload {
        val output = delegate.generate(
            MultimodalRequest(File(request.imagePath), request.prompt, request.maxOutputTokens),
        ) { u ->
            onUpdate?.invoke(MultimodalTextUpdate(u.sequence, u.text))
        }
        return MultimodalTextPayload(
            text = output.text,
            model = MultimodalModelIdentity(output.model.modelId, output.model.modelRevision, output.model.runtimeRevision),
        )
    }

    override suspend fun generateVideo(
        request: MultimodalVideoRequest,
        onUpdate: ((MultimodalTextUpdate) -> Unit)?,
    ): MultimodalTextPayload {
        val videoDelegate = delegate as? MultimodalVideoGenerationBackend
            ?: throw OnDeviceAIError.UnsupportedOption("media", "$backendId does not support video input")
        val output = videoDelegate.generateVideo(
            NativeVideoRequest(File(request.videoPath), request.prompt, request.maxOutputTokens),
        ) { u ->
            onUpdate?.invoke(MultimodalTextUpdate(u.sequence, u.text))
        }
        return MultimodalTextPayload(
            text = output.text,
            model = MultimodalModelIdentity(output.model.modelId, output.model.modelRevision, output.model.runtimeRevision),
        )
    }

    override suspend fun close() {
        delegate.drain()
        delegate.close()
    }
}
