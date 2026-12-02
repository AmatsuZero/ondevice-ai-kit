package research.vsr.quality

import org.json.JSONArray
import org.json.JSONObject
import java.util.IdentityHashMap

/** One createSession call. Times describe delivery to this probe, on one monotonic clock. */
internal class SessionCreationTrace<T : Any>(private val now: () -> Long, private var skipReason: String) {
    private val events = JSONArray()
    private var submitted: Long? = null
    private var decision: Long? = null
    private var end: Long? = null
    private var cutoffSource: String? = null
    private var observationDeadline: Long? = null
    private var fromCallback: T? = null
    private val handles = IdentityHashMap<T, Boolean>() // true once cleanup has claimed this handle

    private fun append(time: Long, name: String, fields: Array<out Pair<String, Any?>>) {
        events.put(JSONObject().apply {
            put("event", name)
            put("elapsed_realtime_ns", time)
            for ((key, value) in fields) put(key, value ?: JSONObject.NULL)
        })
    }

    @Synchronized fun skip(reason: String) { skipReason = reason }

    @Synchronized fun submit() {
        val time = now()
        submitted = time
        append(time, "submit", emptyArray())
    }

    @Synchronized fun event(name: String, vararg fields: Pair<String, Any?>) {
        if (submitted != null && end == null) append(now(), name, fields)
    }

    /** Record the signal and its handle atomically with respect to select/freeze. Release outside this lock. */
    @Synchronized fun arrived(name: String, session: T?, vararg fields: Pair<String, Any?>): T? {
        event(name, *fields)
        if (session == null) return null
        if (end != null) return if (handles.put(session, true) == null) session else null
        if (!handles.containsKey(session)) handles[session] = false
        if (name == "callback_session_created" && decision == null) fromCallback = session
        return null
    }

    /** As in the historical probe, only the await result or an observed creation callback can select a session. */
    @Synchronized fun select(awaited: T?, waitTimedOut: Boolean): T? {
        val selected = awaited ?: fromCallback
        val time = now()
        decision = time
        if (selected != null) handles[selected] = false
        cutoffSource = when {
            awaited != null -> "task_await"
            fromCallback != null -> "callback"
            else -> "none"
        }
        if (selected == null && waitTimedOut) observationDeadline = submitted!! + 25_000_000_000L
        append(time, "decision", arrayOf("session_source" to cutoffSource,
            "outcome" to if (selected == null) "no_session_fallback" else "session_selected"))
        return selected
    }

    @Synchronized fun deadline(): Long? = observationDeadline

    /** Freeze the report before probe cleanup. Later SDK deliveries may only claim cleanup. */
    @Synchronized fun finish(): Pair<JSONObject, List<T>> {
        val time = now()
        if (submitted != null) append(time, "observation_end", emptyArray())
        end = time
        val release = handles.keys.filter { handles[it] == false }
        release.forEach { handles[it] = true }
        return JSONObject().apply {
            put("clock", "elapsedRealtimeNanos")
            put("attempt_state", if (submitted == null) "not_attempted" else "attempted")
            put("skip_reason", if (submitted == null) skipReason else JSONObject.NULL)
            put("submitted_ns", submitted ?: JSONObject.NULL)
            put("decision_cutoff_ns", decision ?: JSONObject.NULL)
            put("session_source", cutoffSource ?: JSONObject.NULL)
            put("observation_deadline_ns", observationDeadline ?: JSONObject.NULL)
            put("observation_end_ns", if (submitted != null) time else JSONObject.NULL)
            put("events", events)
        } to release
    }
}
