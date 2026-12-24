package io.ondeviceai.demo

import androidx.activity.ComponentActivity
import io.ondeviceai.kmp.multimodal.MultimodalClient
import kotlinx.coroutines.CoroutineScope

internal object DemoMultimodalBackendFactory {
    const val enabled = false
    fun create(
        context: ComponentActivity,
        inputs: MultimodalInputStore,
        scope: CoroutineScope,
        canImport: () -> Boolean,
        onImported: () -> Unit,
    ): DemoMultimodalRuntime = DemoMultimodalRuntime(
        client = MultimodalClient(emptyList()),
    )
}
