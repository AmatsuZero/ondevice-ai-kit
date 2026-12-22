package io.ondeviceai.demo

import androidx.activity.ComponentActivity
import kotlinx.coroutines.CoroutineScope

internal object DemoMultimodalBackendFactory {
    const val enabled = true
    const val imageOnly = true

    fun create(
        context: ComponentActivity,
        inputs: MultimodalInputStore,
        scope: CoroutineScope,
        canImport: () -> Boolean,
        onImported: () -> Unit,
    ): DemoMultimodalRuntime = DemoMultimodalRuntime(
        availabilityMessage = "LiteRT-LM KMP 插件待 C 阶段接入",
    )
}
