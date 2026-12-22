/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.core

/**
 * 异步逐帧视频超分后端 SPI。
 */
interface FrameSRBackend {
    /** 后端全局唯一标识符。 */
    val backendId: String

    /** 后端执行类型。 */
    val kind: CapabilityProviderKind

    /** 查询当前后端可用性快照。 */
    suspend fun availability(): CapabilityBackendInfo

    /** 诊断指定输入帧是否满足该后端处理约束。 */
    fun support(frame: FrameBuffer): FrameSupport

    /**
     * 提交一帧进行异步超分处理。
     *
     * @param frame 输入帧缓冲区租约；若返回 `false` 则仍归调用方所有，若返回 `true` 则由后端持有直至 [callback] 回调完成。
     * @param callback 处理完成回调，参数为输出帧缓冲区（失败或回退时为 `null`）。
     * @return 是否成功接纳该帧。
     */
    fun submit(frame: FrameBuffer, callback: (FrameBuffer?) -> Unit): Boolean

    /** 关闭后端并等待底层在途任务排空。 */
    suspend fun close()
}
