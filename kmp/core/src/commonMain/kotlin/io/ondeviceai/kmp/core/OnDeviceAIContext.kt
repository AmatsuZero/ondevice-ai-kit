package io.ondeviceai.kmp.core

/**
 * Platform context handle required to instantiate platform-backed KMP SDK clients.
 * - Android: wrap an Android [android.content.Context] (stores `applicationContext`).
 * - iOS: zero-argument constructor (`OnDeviceAIContext()`), requiring zero Swift code.
 */
expect class OnDeviceAIContext
