/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.ondeviceai.kmp.realtimesr

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.UnavailableReason
import io.ondeviceai.kmp.realtimesr.cbridge.ODAI_REALTIME_SR_SHADER_CUNNY
import io.ondeviceai.kmp.realtimesr.cbridge.ODAI_REALTIME_SR_SHADER_SPATIAL
import io.ondeviceai.kmp.realtimesr.cbridge.odai_realtime_sr_probe
import io.ondeviceai.kmp.realtimesr.cbridge.odai_realtime_sr_shader_source
import kotlinx.cinterop.toKString
import kotlinx.cinterop.useContents

/** iOS 平台实现：通过内嵌 CBridge 探测 System（iOS 26+）/ CuNNy / Spatial Metal 实时超分能力。 */
actual fun probeRealtimeSRCapabilities(context: OnDeviceAIContext): List<CapabilityBackendInfo> {
    val probe = odai_realtime_sr_probe()
    return probe.useContents {
        listOf(
            CapabilityBackendInfo(
                backendId = RealtimeSRBackends.SYSTEM,
                engineFamily = RealtimeSRBackends.FAMILY_SYSTEM,
                kind = CapabilityProviderKind.SYSTEM,
                status = if (system_available != 0) CapabilityStatus.AVAILABLE else CapabilityStatus.UNAVAILABLE,
                unavailableReason = mapProbeReason(system_unavailable_reason),
                minimumOS = "iOS26",
                offline = true,
            ),
            CapabilityBackendInfo(
                backendId = RealtimeSRBackends.CUNNY,
                engineFamily = RealtimeSRBackends.FAMILY_CUNNY,
                kind = CapabilityProviderKind.SHADER,
                status = if (cunny_available != 0) CapabilityStatus.AVAILABLE else CapabilityStatus.UNAVAILABLE,
                unavailableReason = mapProbeReason(cunny_unavailable_reason),
                minimumOS = "iOS15",
                offline = true,
            ),
            CapabilityBackendInfo(
                backendId = RealtimeSRBackends.SPATIAL,
                engineFamily = RealtimeSRBackends.FAMILY_SPATIAL,
                kind = CapabilityProviderKind.SHADER,
                status = if (spatial_available != 0) CapabilityStatus.AVAILABLE else CapabilityStatus.UNAVAILABLE,
                unavailableReason = mapProbeReason(spatial_unavailable_reason),
                minimumOS = "iOS15",
                offline = true,
            ),
        )
    }
}

/**
 * 返回内嵌的 Metal 计算着色器源码（支持 `"cunny"` 与 `"spatial"`，忽略大小写）。
 *
 * @param engineFamily 引擎家族名。
 * @return Metal 着色器源码文本；未匹配时返回 `null`。
 */
fun appleRealtimeSrMetalShaderSource(engineFamily: String): String? = when (engineFamily.lowercase()) {
    RealtimeSRBackends.FAMILY_CUNNY -> odai_realtime_sr_shader_source(ODAI_REALTIME_SR_SHADER_CUNNY.toInt())?.toKString()
    RealtimeSRBackends.FAMILY_SPATIAL -> odai_realtime_sr_shader_source(ODAI_REALTIME_SR_SHADER_SPATIAL.toInt())?.toKString()
    else -> null
}

private fun mapProbeReason(code: Int): UnavailableReason? = when (code) {
    0 -> UnavailableReason.REQUIRES_OS_VERSION
    1 -> UnavailableReason.BACKEND_NOT_LINKED
    2 -> UnavailableReason.PERMISSION_DENIED
    3 -> UnavailableReason.UNSUPPORTED_DEVICE
    4 -> UnavailableReason.MISSING_ASSETS
    5 -> UnavailableReason.CLOSED
    else -> null
}
