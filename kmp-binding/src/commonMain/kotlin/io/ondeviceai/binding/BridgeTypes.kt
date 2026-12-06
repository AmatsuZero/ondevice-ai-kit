package io.ondeviceai.binding

data class BridgeAvailability(val available:Boolean,val reason:String?,val backendId:String,val minimumOS:String?)
interface BridgeTask {fun cancel()}
