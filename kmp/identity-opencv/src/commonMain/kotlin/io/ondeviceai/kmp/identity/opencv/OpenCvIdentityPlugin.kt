/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.identity.opencv

/**
 * OpenCV YuNet/SFace 可选身份诊断插件标识常量。
 *
 * 安全边界：该后端未经生产模型与阈值校准，KMP 适配器强制报告 `IdentityCalibrationState.UNVERIFIED`，
 * `IdentityClient.verify` 始终以 `BackendUnavailable(MISSING_ASSETS)` 拒绝执行，绝不伪造核验结论。
 * iOS 侧对应独立 SwiftPM 扩展见 `native/apple-opencv`（依赖预置 `Vendor/opencv2.xcframework`）。
 */
object OpenCvIdentityPlugin {
    /** 后端全局唯一标识符，与 `OpenCvIdentityModel.BACKEND_ID` 保持一致。 */
    const val BACKEND_ID: String = "opencv.identity.android"

    /** 跨平台引擎家族名。 */
    const val ENGINE_FAMILY: String = "opencv"
}
