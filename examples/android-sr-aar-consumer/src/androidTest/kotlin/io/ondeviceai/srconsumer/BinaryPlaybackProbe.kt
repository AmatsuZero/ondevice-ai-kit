package io.ondeviceai.srconsumer

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import io.ondeviceai.binding.RealtimeSRMode
import io.ondeviceai.binding.RealtimeSRStatus
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject

class BinaryPlaybackProbe : Instrumentation() {
    private data class HostState(
        val status: RealtimeSRStatus,
        val selected: RealtimeSRMode?,
    )

    private data class RejectionResult(
        val accepted: Boolean,
        val before: HostState,
        val after: HostState,
    )

    private var activity: ProbeActivity? = null
    private val stages = JSONArray()
    private var defaultState: HostState? = null
    private val rejected = JSONArray()
    private var supported = JSONArray()
    private var failure: String? = null
    private var finalState: HostState? = null
    private var fallbackObserved = false

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        super.onStart()
        try {
            runProbe()
        } catch (error: Throwable) {
            failure = error.message ?: error.javaClass.simpleName
        }

        try {
            activity?.let { probe -> onMain { probe.finish() } }
        } catch (error: Throwable) {
            recordFailure(error)
        }

        var result = receipt().toString()
        try {
            File(targetContext.filesDir, "sr-consumer-result.json").writeText(result, Charsets.UTF_8)
        } catch (error: Throwable) {
            recordFailure(error)
            result = receipt().toString()
        }

        finish(
            if (failure == null) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply { putString("receipt", result) },
        )
    }

    private fun runProbe() {
        val intent = Intent(targetContext, ProbeActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        activity = startActivitySync(intent) as ProbeActivity
        val probe = checkNotNull(activity)

        val modes = onMain { probe.sr.supportedModes() }
        supported = JSONArray(modes.map { it.name }.sorted())
        ensure(
            modes.toSet() == setOf(
                RealtimeSRMode.ORIGINAL,
                RealtimeSRMode.AUTO,
                RealtimeSRMode.CUNNY,
                RealtimeSRMode.SPATIAL,
            ),
            "supportedModes did not match the expected set",
        )

        defaultState = onMain { hostState(probe) }
        ensure(defaultState?.selected == RealtimeSRMode.ORIGINAL, "default selected mode was not ORIGINAL")
        ensure(defaultState?.status?.enabled == false, "default status was enabled")

        onMain { probe.playFixture() }
        runStage(probe, "initial-original", RealtimeSRMode.ORIGINAL)
        runStage(probe, "spatial", RealtimeSRMode.SPATIAL)
        runStage(probe, "cunny", RealtimeSRMode.CUNNY, fallbackCandidate = true)
        runStage(probe, "auto", RealtimeSRMode.AUTO, fallbackCandidate = true)
        checkRejected(probe, RealtimeSRMode.SYSTEM)
        checkRejected(probe, RealtimeSRMode.LITERT)
        runStage(probe, "restored-original", RealtimeSRMode.ORIGINAL)
        ensure(fallbackObserved, "no matched ORIGINAL display coincided with fellBackToOriginal in CuNNy or Auto")
        finalState = onMain { hostState(probe) }
    }

    private fun runStage(
        probe: ProbeActivity,
        name: String,
        mode: RealtimeSRMode,
        fallbackCandidate: Boolean = false,
    ) {
        val selection = onMain {
            probe.beginStage(name)
            val accepted = probe.sr.selectMode(mode)
            accepted to probe.sr.selectedMode()
        }
        ensure(selection.first, "$name selection was rejected")
        ensure(selection.second == mode, "$name selected mode was ${selection.second}")

        val startedAt = SystemClock.elapsedRealtime()
        var snapshot = onMain { probe.stageSnapshot() }
        var fallbackThisStage = false
        val minimumWindowMs = 1_000L
        val maximumWindowMs = 3_000L
        while (true) {
            val fallbackMatched = fallbackCandidate &&
                snapshot.status.fellBackToOriginal &&
                snapshot.status.presentedBackend?.name == RealtimeSRMode.ORIGINAL.name &&
                (snapshot.counts["ORIGINAL"] ?: 0) > 0
            if (fallbackMatched) {
                fallbackThisStage = true
                fallbackObserved = true
            }
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            val enoughDisplays = snapshot.totalDisplays > 0
            val expectedBackendMatched =
                (mode != RealtimeSRMode.ORIGINAL && mode != RealtimeSRMode.SPATIAL) ||
                    (snapshot.status.presentedBackend?.name == mode.name && (snapshot.counts[mode.name] ?: 0) > 0)
            val fallbackSatisfied = !fallbackCandidate || fallbackObserved
            if (elapsed >= minimumWindowMs && enoughDisplays && expectedBackendMatched && fallbackSatisfied) break
            if (elapsed >= maximumWindowMs) break
            Thread.sleep(100L)
            snapshot = onMain { probe.stageSnapshot() }
        }

        val record = snapshotJson(snapshot).put("selectionAccepted", selection.first)
            .put("fallbackMatched", fallbackThisStage)
        val previous = stages.optJSONObject(stages.length() - 1)
        stages.put(record)

        ensure(!record.isNull("generation"), "$name had no stage generation")
        ensure(!record.isNull("sourceOrdinalMin") && !record.isNull("sourceOrdinalMax"), "$name had no source ordinal range")
        if (previous != null) {
            ensure(!previous.isNull("generation"), "previous stage had no generation")
            ensure(record.getLong("generation") > previous.getLong("generation"), "$name generation did not increase")
            ensure(!previous.isNull("sourceOrdinalMax"), "previous stage had no source ordinal range")
            ensure(
                record.getLong("sourceOrdinalMin") > previous.getLong("sourceOrdinalMax"),
                "$name source ordinal range did not advance; fixture playback may have sought",
            )
        }

        ensure(snapshot.totalDisplays > 0, "$name had no matched displays")
        if (mode == RealtimeSRMode.SPATIAL) {
            ensure(snapshot.status.presentedBackend?.name == mode.name, "Spatial actual backend was ${snapshot.status.presentedBackend}")
            ensure((snapshot.counts["SPATIAL"] ?: 0) > 0, "Spatial had no matched SPATIAL displays")
        }
        if (name == "initial-original" || name == "restored-original") {
            ensure(snapshot.status.presentedBackend?.name == RealtimeSRMode.ORIGINAL.name, "$name actual backend was ${snapshot.status.presentedBackend}")
            ensure((snapshot.counts["ORIGINAL"] ?: 0) > 0, "$name had no matched ORIGINAL displays")
        }
    }

    private fun checkRejected(probe: ProbeActivity, mode: RealtimeSRMode) {
        val outcome = onMain {
            val before = hostState(probe)
            ensure(before.selected == RealtimeSRMode.AUTO, "$mode rejection did not start with AUTO selected")
            ensure(before.status.presentedBackend != null, "$mode rejection started without a presented backend")
            val accepted = probe.sr.selectMode(mode)
            val after = hostState(probe)
            RejectionResult(accepted, before, after)
        }
        rejected.put(
            JSONObject()
                .put("mode", mode.name)
                .put("accepted", outcome.accepted)
                .put("before", stateJson(outcome.before))
                .put("after", stateJson(outcome.after)),
        )
        ensure(!outcome.accepted, "$mode was unexpectedly accepted")
        ensure(outcome.before == outcome.after, "$mode rejection changed status or selection")
    }

    private fun hostState(probe: ProbeActivity) = HostState(probe.sr.status(), probe.sr.selectedMode())

    private fun snapshotJson(snapshot: ProbeStageSnapshot) = JSONObject()
        .put("stage", snapshot.name)
        .put("generation", snapshot.generation ?: JSONObject.NULL)
        .put("counts", countsJson(snapshot.counts))
        .put("totalDisplays", snapshot.totalDisplays)
        .put("sourceOrdinalMin", snapshot.sourceOrdinalMin ?: JSONObject.NULL)
        .put("sourceOrdinalMax", snapshot.sourceOrdinalMax ?: JSONObject.NULL)
        .put("pendingCount", snapshot.pendingCount)
        .put("selected", snapshot.selected?.name ?: JSONObject.NULL)
        .put("preferred", snapshot.status.preferredBackend.name)
        .put("actual", snapshot.status.presentedBackend?.name ?: JSONObject.NULL)
        .put("fellBack", snapshot.status.fellBackToOriginal)
        .put("enabled", snapshot.status.enabled)

    private fun countsJson(counts: Map<String, Int>): JSONObject = JSONObject().also { json ->
        counts.toSortedMap().forEach { (backend, count) -> json.put(backend, count) }
    }

    private fun stateJson(state: HostState) = JSONObject()
        .put("selected", state.selected?.name ?: JSONObject.NULL)
        .put(
            "status",
            JSONObject()
                .put("enabled", state.status.enabled)
                .put("preferredBackend", state.status.preferredBackend.name)
                .put("presentedBackend", state.status.presentedBackend?.name ?: JSONObject.NULL)
                .put("fellBackToOriginal", state.status.fellBackToOriginal),
        )

    private fun receipt() = JSONObject()
        .put("supported", supported)
        .put("stages", stages)
        .put("default", defaultState?.let { stateJson(it) } ?: JSONObject.NULL)
        .put("selected", finalState?.selected?.name ?: JSONObject.NULL)
        .put("preferred", finalState?.status?.preferredBackend?.name ?: JSONObject.NULL)
        .put("actual", finalState?.status?.presentedBackend?.name ?: JSONObject.NULL)
        .put("fellBack", finalState?.status?.fellBackToOriginal ?: JSONObject.NULL)
        .put("rejected", rejected)
        .put("failure", failure ?: JSONObject.NULL)
        .put("passed", failure == null)

    private fun ensure(condition: Boolean, message: String) {
        if (!condition) throw AssertionError(message)
    }

    private fun recordFailure(error: Throwable) {
        val message = error.message ?: error.javaClass.simpleName
        failure = failure?.let { "$it; $message" } ?: message
    }

    private fun <T> onMain(block: () -> T): T {
        val result = AtomicReference<Result<T>?>(null)
        runOnMainSync { result.set(runCatching(block)) }
        return checkNotNull(result.get()).getOrThrow()
    }
}
