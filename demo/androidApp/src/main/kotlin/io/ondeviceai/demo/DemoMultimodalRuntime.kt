package io.ondeviceai.demo

internal data class DemoMultimodalRuntime(
    val availabilityMessage: String = "当前构建未接入多模态后端",
    val modelSetup: MultimodalModelSetupDemoActions? = null,
)
