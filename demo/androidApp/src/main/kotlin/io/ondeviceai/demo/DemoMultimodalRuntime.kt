package io.ondeviceai.demo

import io.ondeviceai.kmp.multimodal.MultimodalClient

internal data class DemoMultimodalRuntime(
    val client: MultimodalClient,
    val modelSetup: MultimodalModelSetupDemoActions? = null,
    val initialBackendId: String? = null,
    val videoClient: MultimodalClient? = null,
)
