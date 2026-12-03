package io.ondeviceai.demo

interface WalkieAudioPort {
    fun canRecord(): Boolean
    fun requestRecord()
    fun prepareAi()
    fun startTx(epoch: Long, turn: Long, voice: WalkieVoice)
    fun finishTx(epoch: Long, turn: Long)
    fun play(epoch: Long, turn: Long, rate: Int, pcm: ByteArray)
    fun drain(epoch: Long, turn: Long)
    fun abort(epoch: Long, turn: Long)
    fun stop()
}
