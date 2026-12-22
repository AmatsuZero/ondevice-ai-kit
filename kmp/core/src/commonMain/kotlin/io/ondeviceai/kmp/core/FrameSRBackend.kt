/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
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
     * @param frame 输入帧缓冲区租约；返回 `false` 时不转移所有权。接纳后，后端持有该 lease，直到 GPU/后端工作排空，
     * 并且必须恰好释放一次（正常完成时或 [close] 期间）。
     * @param callback 处理完成回调，参数为输出帧缓冲区（失败或回退时为 `null`）。
     * @return 是否成功接纳该帧。
     */
    fun submit(frame: FrameBuffer, callback: (FrameBuffer?) -> Unit): Boolean

    /**
     * 关闭后端并等待所有已接纳的 GPU/后端任务排空，然后恰好释放尚未释放的输入 lease。
     *
     * 正常返回代表工作已排空且所有已接纳的输入 lease 均已归还。实现可以在返回前完成待处理回调（例如输出 `null`），
     * 也可以抑制回调并释放未交付的输出；正常返回后不得再调用回调。
     *
     * 抛出异常表示关闭失败，不保证工作排空；调用方不得因此释放可能仍在使用的输入 lease。后端仍须在实际工作结束后释放
     * 每个已接纳的输入 lease，且关闭失败后不得再向调用方交付新帧。
     */
    suspend fun close()
}
