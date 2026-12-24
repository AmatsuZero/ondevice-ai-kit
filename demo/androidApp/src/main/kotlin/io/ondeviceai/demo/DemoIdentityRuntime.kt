package io.ondeviceai.demo

import io.ondeviceai.kmp.identity.IdentityBackendProvider

internal interface DemoIdentityRuntime : IdentityModelSetupDemoActions {
    fun stop()
    fun close()
}

internal typealias OnIdentityBackendReady = (IdentityBackendProvider) -> Unit
