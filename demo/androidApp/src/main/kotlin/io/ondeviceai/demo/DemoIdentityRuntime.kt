package io.ondeviceai.demo

internal interface DemoIdentityRuntime : IdentityModelSetupDemoActions {
    fun stop()
    fun close()
}

internal typealias ConfigureIdentityPrototype = () -> Unit
