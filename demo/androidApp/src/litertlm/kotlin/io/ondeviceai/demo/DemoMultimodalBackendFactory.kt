package io.ondeviceai.demo

import android.os.Build
import androidx.activity.ComponentActivity
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.multimodal.AndroidMultimodalBackendAdapter
import io.ondeviceai.kmp.multimodal.MultimodalClient
import io.ondeviceai.litertlm.LiteRtLm
import io.ondeviceai.litertlm.LiteRtLmRuntimeEnvironment
import io.ondeviceai.modelstore.ModelCompatibility
import io.ondeviceai.modelstore.ModelStore
import java.io.File
import kotlinx.coroutines.CoroutineScope

internal object DemoMultimodalBackendFactory {
    const val enabled = true
    fun create(
        context: ComponentActivity,
        inputs: MultimodalInputStore,
        scope: CoroutineScope,
        canImport: () -> Boolean,
        onImported: () -> Unit,
    ): DemoMultimodalRuntime {
        val environment = LiteRtLmRuntimeEnvironment.current()
        val architecture = Build.SUPPORTED_ABIS.firstOrNull { it == "arm64-v8a" || it == "x86_64" } ?: "unsupported"
        val store = ModelStore(
            File(context.noBackupFilesDir, "litertlm/store"),
            ModelCompatibility("litertlm.android", "0.18.1", Build.VERSION.SDK_INT.toString(), architecture),
        )
        val backend = LiteRtLmDemoBackend(
            File(context.filesDir, "litertlm/import"),
            store,
            context.cacheDir,
            environment,
            create = { modelStore, model, cacheRoot, env ->
                LiteRtLm.createProcessBackend(context, modelStore, model, cacheRoot, env)
            },
        )
        val provider = AndroidMultimodalBackendAdapter(
            delegate = backend,
            engineFamily = "litertlm",
            kind = CapabilityProviderKind.MODEL,
        )
        return DemoMultimodalRuntime(
            client = MultimodalClient(listOf(provider)),
            modelSetup = LiteRtLmDemoModelImport(context, scope, backend, canImport, onImported),
        )
    }
}
