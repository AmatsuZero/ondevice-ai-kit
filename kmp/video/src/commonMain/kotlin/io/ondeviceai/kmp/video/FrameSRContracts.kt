/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.video

import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.FrameBuffer

/**
 * [FrameSRClient.submit] 的单帧异步处理回调结果。
 *
 * @property output 超分后的输出帧缓冲区（超时、失败或回退时为 `null`）；非空时由调用方负责调用 `release()`。
 * @property actualBackendId 实际执行处理的后端 ID；回退时为 `null`。
 * @property fellBack 若发生超时或回退原画则为 `true`。
 */
data class FrameSRResult(
    val output: FrameBuffer?,
    val actualBackendId: String?,
    val fellBack: Boolean,
)

/**
 * 逐帧超分客户端的运行状态快照。
 *
 * @property enabled 是否启用增强。
 * @property preferredBackendId 目标后端 ID。
 * @property preferredKind 目标后端类型。
 * @property presentedBackendId 最近已上屏确认的后端 ID。
 * @property fellBackToOriginal 当前帧是否回退为原画。
 * @property generation 当前状态代次。
 */
data class FrameSRStatus(
    val enabled: Boolean,
    val preferredBackendId: String?,
    val preferredKind: CapabilityProviderKind?,
    val presentedBackendId: String?,
    val fellBackToOriginal: Boolean,
    val generation: Long,
)
