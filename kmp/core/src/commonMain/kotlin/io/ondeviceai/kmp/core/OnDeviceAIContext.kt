/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.core

/**
 * 实例化平台相关 KMP SDK 客户端所需的跨平台上下文句柄。
 * - Android：包装 `android.content.Context`（内部持有 `applicationContext` 避免内存泄漏）。
 * - iOS：使用无参构造函数 `OnDeviceAIContext()`，无需编写任何 Swift 胶水代码。
 */
expect class OnDeviceAIContext
