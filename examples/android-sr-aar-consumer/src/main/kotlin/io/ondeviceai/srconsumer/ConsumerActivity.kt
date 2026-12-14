package io.ondeviceai.srconsumer

import io.ondeviceai.realtimesr.PlayerActivity

open class ConsumerActivity : PlayerActivity() {
    val sr get() = playbackControl
}
