package io.ondeviceai.srconsumer

import android.net.Uri
import io.ondeviceai.binding.RealtimeSRBackend
import io.ondeviceai.binding.RealtimeSRMode
import io.ondeviceai.binding.RealtimeSRStatus
import io.ondeviceai.realtimesr.FrameId
import java.io.File

class ProbeActivity : ConsumerActivity() {
    private data class FrameKey(
        val generation: Long,
        val loop: Int,
        val sourceOrdinal: Int,
        val eglFrameId: Long,
    )

    private class StageAccumulator(val name: String) {
        var generation: Long? = null
        val pending = mutableMapOf<FrameKey, RealtimeSRBackend>()
        val counts = RealtimeSRBackend.values().associateWith { 0 }.toMutableMap()
        var sourceMin: Int? = null
        var sourceMax: Int? = null
    }

    private var activeStage = StageAccumulator("unstarted")

    fun playFixture() {
        selectSource(Uri.fromFile(File(filesDir, "sr-fixture.mp4")))
    }

    fun beginStage(name: String) {
        activeStage = StageAccumulator(name)
    }

    fun stageSnapshot(): ProbeStageSnapshot {
        val stage = activeStage
        val status = sr.status()
        return ProbeStageSnapshot(
            name = stage.name,
            generation = stage.generation,
            counts = stage.counts.mapKeys { it.key.name },
            sourceOrdinalMin = stage.sourceMin,
            sourceOrdinalMax = stage.sourceMax,
            pendingCount = stage.pending.size,
            selected = sr.selectedMode(),
            status = status,
        )
    }

    override fun onSrEvent(id: FrameId, stage: String, fields: Map<String, Any?>) {
        val current = activeStage
        if (current.generation == null) current.generation = id.generation
        if (id.generation != current.generation) return

        val eglFrameId = fields.longValue("eglFrameId") ?: return
        val key = FrameKey(id.generation, id.loop, id.sourceOrdinal, eglFrameId)
        if (stage.contains("swap", ignoreCase = true)) {
            val backendName = fields["submittedBackend"] as? String ?: return
            if (backendName != backendName.uppercase(java.util.Locale.ROOT)) return
            val backend = runCatching { RealtimeSRBackend.valueOf(backendName) }.getOrNull() ?: return
            if (eglFrameId < 0L || fields["reason"] == "swap_failed") return
            if (fields["enhancementRequested"] !is Boolean || fields["pausedPreview"] == true) return
            if (key !in current.pending) current.pending[key] = backend
            return
        }

        if (!stage.contains("display", ignoreCase = true)) return
        if ((fields.longValue("displayNs") ?: 0L) <= 0L) return
        val backend = current.pending.remove(key) ?: return
        current.counts[backend] = (current.counts[backend] ?: 0) + 1
        current.sourceMin = current.sourceMin?.let { minOf(it, id.sourceOrdinal) } ?: id.sourceOrdinal
        current.sourceMax = current.sourceMax?.let { maxOf(it, id.sourceOrdinal) } ?: id.sourceOrdinal
    }

    private fun Map<String, Any?>.longValue(key: String): Long? {
        val number = this[key] as? Number ?: return null
        val value = number.toDouble()
        if (!value.isFinite() || value % 1.0 != 0.0 || value < Long.MIN_VALUE.toDouble() || value > Long.MAX_VALUE.toDouble()) {
            return null
        }
        return number.toLong()
    }
}

data class ProbeStageSnapshot(
    val name: String,
    val generation: Long?,
    val counts: Map<String, Int>,
    val sourceOrdinalMin: Int?,
    val sourceOrdinalMax: Int?,
    val pendingCount: Int,
    val selected: RealtimeSRMode?,
    val status: RealtimeSRStatus,
) {
    val totalDisplays: Int
        get() = counts.values.sum()
}
