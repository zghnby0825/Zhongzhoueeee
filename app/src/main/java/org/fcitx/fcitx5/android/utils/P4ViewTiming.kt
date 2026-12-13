/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.utils

import android.os.Debug
import android.os.Process
import android.os.SystemClock
import android.os.Trace
import org.fcitx.fcitx5.android.BuildConfig
import org.json.JSONArray
import org.json.JSONObject

/** Diagnostic overlay only. Synchronous inclusive spans; no I/O, dispatch, suspension or input state. */
object P4ViewTiming {
    @Volatile private var active: P4TimingRecorder? = null

    class Token internal constructor(
        internal val recorder: P4TimingRecorder,
        internal val record: P4TimingRecord,
        internal val traced: Boolean
    )

    /** Call before accessing the service or constructing views. An active run is never replaced. */
    @Synchronized fun begin(runId: String, traceSections: Boolean = false): Boolean {
        if (!BuildConfig.INPUT_DIAGNOSTICS || active != null) return false
        active = P4TimingRecorder(runId, Process.myPid(), SystemClock::elapsedRealtimeNanos,
            Debug::threadCpuTimeNanos, { Process.myTid().toLong() }, traceSections)
        return true
    }

    fun phase(name: String) { active?.phase(name) }

    fun start(name: String, subject: String? = null, viewId: Long? = null): Token? {
        val recorder = active ?: return null
        return start(recorder, name, subject, viewId)
    }

    private fun start(recorder: P4TimingRecorder, name: String, subject: String?, viewId: Long?): Token? {
        val record = recorder.start(name, subject, viewId) ?: return null
        val traced = recorder.traceSections
        if (traced) Trace.beginSection(("p4." + name).take(127))
        return Token(recorder, record, traced)
    }

    fun end(token: Token?, status: String = "returned") {
        if (token == null) return
        val sameThread = Process.myTid().toLong() == token.record.startTid
        if (token.recorder.end(token.record, status) && token.traced && sameThread) Trace.endSection()
    }

    /** Non-suspend block intentionally: CPU is sampled only on the thread doing this work. */
    inline fun <T> span(name: String, subject: String? = null, viewId: Long? = null, work: () -> T): T {
        if (!BuildConfig.INPUT_DIAGNOSTICS) return work()
        return withToken(start(name, subject, viewId), work)
    }

    /** Capture the sampling run before deriving labels so a later run cannot inherit this span. */
    internal inline fun <T> spanLazy(
        name: String,
        subject: () -> String? = { null },
        viewId: () -> Long? = { null },
        block: () -> T
    ): T {
        if (!BuildConfig.INPUT_DIAGNOSTICS) return block()
        val recorder = active ?: return block()
        return withToken(start(recorder, name, subject(), viewId()), block)
    }

    @PublishedApi
    internal inline fun <T> withToken(token: Token?, block: () -> T): T {
        if (token == null) return block()
        var status = "returned"
        try {
            return block()
        } catch (failure: Throwable) {
            status = "threw"
            throw failure
        } finally {
            end(token, status)
        }
    }

    fun viewId(view: Any): Long? = if (active == null) null else System.identityHashCode(view).toLong()

    /** Stops recording before building JSON. May be called from a finally block. */
    @Synchronized fun finishJson(): JSONObject {
        val recorder = active
        active = null
        return recorder?.finishJson() ?: JSONObject()
            .put("protocol", "p4_view_timing_v1").put("schemaVersion", 1)
            .put("coverage", "not_started").put("records", JSONArray())
            .put("lostRecords", 0).put("lostPhases", 0).put("unfinishedRecords", 0)
    }
}

internal data class P4TimingPhase(val id: Long, val name: String, val atNs: Long)

internal class P4TimingRecord(
    val id: Long, val name: String, val subject: String?, val viewId: Long?, val parentId: Long?,
    val phaseId: Long, val phase: String, val startNs: Long, val startCpuNs: Long, val startTid: Long
) {
    var endNs: Long? = null
    var endPhaseId: Long? = null
    var endTid: Long? = null
    var wallNs: Long? = null
    var cpuNs: Long? = null
    var status = "unfinished"
    var ended = false
}

/** Injected clocks keep the bookkeeping testable without pretending JVM CPU is Android CPU. */
internal class P4TimingRecorder(
    private val runId: String,
    private val pid: Int,
    private val wall: () -> Long,
    private val cpu: () -> Long,
    private val tid: () -> Long,
    val traceSections: Boolean = false,
    private val recordLimit: Int = 32768,
    private val phaseLimit: Int = 2048
) {
    private val startNs = wall()
    private var currentPhase = P4TimingPhase(0, "prepare", startNs)
    private val phases = arrayListOf(currentPhase)
    private val records = ArrayList<P4TimingRecord>()
    private val stacks = HashMap<Long, ArrayDeque<Long>>()
    private var finished = false
    private var lostRecords = 0L
    private var lostPhases = 0L
    private var phaseCounter = 0L

    @Synchronized fun phase(name: String) {
        if (finished) return
        currentPhase = P4TimingPhase(++phaseCounter, name, wall())
        if (phases.size < phaseLimit) phases.add(currentPhase) else lostPhases++
    }

    @Synchronized fun start(name: String, subject: String?, viewId: Long?): P4TimingRecord? {
        if (finished) return null
        if (records.size >= recordLimit) { lostRecords++; return null }
        val thread = tid()
        val stack = stacks.getOrPut(thread) { ArrayDeque() }
        val record = P4TimingRecord(records.size.toLong() + 1, name, subject, viewId,
            stack.lastOrNull(), currentPhase.id, currentPhase.name, wall(), cpu(), thread)
        records.add(record)
        stack.addLast(record.id)
        return record
    }

    /** True once per token, including late exits after finish (so same-thread Trace can close). */
    @Synchronized fun end(record: P4TimingRecord, outcome: String = "returned"): Boolean {
        if (record.ended) return false
        record.ended = true
        if (finished) return true
        val endCpu = cpu()
        val endWall = wall()
        val thread = tid()
        record.endNs = endWall
        record.endTid = thread
        record.endPhaseId = currentPhase.id
        record.wallNs = (endWall - record.startNs).takeIf { it >= 0 }
        record.cpuNs = (endCpu - record.startCpuNs).takeIf {
            thread == record.startTid && endCpu >= 0 && record.startCpuNs >= 0 && it >= 0 && record.wallNs != null
        }
        val stack = stacks[record.startTid]
        val ordered = stack?.lastOrNull() == record.id
        stack?.remove(record.id)
        record.status = when {
            thread != record.startTid -> "thread_mismatch"
            !ordered -> "non_lifo_end"
            record.wallNs == null || record.cpuNs == null -> "invalid_clock"
            else -> outcome
        }
        return true
    }

    @Synchronized fun finishJson(): JSONObject {
        finished = true
        val endNs = wall()
        val unfinished = records.count { it.endNs == null }
        val invalid = records.count { it.status == "thread_mismatch" || it.status == "non_lifo_end" || it.status == "invalid_clock" }
        val coverage = when {
            lostRecords > 0 || lostPhases > 0 || unfinished > 0 || invalid > 0 -> "partial"
            records.isEmpty() -> "no_records"
            else -> "recorded"
        }
        val encodedRecords = JSONArray()
        records.forEach { record ->
            encodedRecords.put(JSONObject().put("id", record.id).put("name", record.name)
                .put("subject", record.subject ?: JSONObject.NULL).put("viewId", record.viewId ?: JSONObject.NULL)
                .put("parentId", record.parentId ?: JSONObject.NULL).put("phaseId", record.phaseId)
                .put("phase", record.phase).put("endPhaseId", record.endPhaseId ?: JSONObject.NULL)
                .put("startNs", record.startNs).put("endNs", record.endNs ?: JSONObject.NULL)
                .put("wallNs", record.wallNs ?: JSONObject.NULL).put("cpuNs", record.cpuNs ?: JSONObject.NULL)
                .put("startTid", record.startTid).put("endTid", record.endTid ?: JSONObject.NULL)
                .put("pid", pid).put("inclusive", true).put("status", record.status))
        }
        val encodedPhases = JSONArray()
        phases.forEach { encodedPhases.put(JSONObject().put("id", it.id).put("name", it.name).put("atNs", it.atNs)) }
        return JSONObject().put("protocol", "p4_view_timing_v1").put("schemaVersion", 1)
            .put("runId", runId).put("pid", pid).put("startNs", startNs).put("endNs", endNs)
            .put("clock", "elapsedRealtimeNanos").put("cpuClock", "Debug.threadCpuTimeNanos")
            .put("inclusive", true).put("traceSections", traceSections).put("phases", encodedPhases)
            .put("records", encodedRecords).put("coverage", coverage).put("recordLimit", recordLimit)
            .put("lostRecords", lostRecords).put("lostPhases", lostPhases).put("unfinishedRecords", unfinished)
            .put("invalidRecords", invalid).put("semantics", "Synchronous inclusive intervals; nested spans must not be added. Phase ownership is start phase; crossing intervals retain endPhaseId. Missing CPU is null, not zero. Identity hashes are diagnostic view hints, not persistent IDs. No layout/draw CPU outside instrumented roots is inferred. Measurements include diagnostic locks/allocations and nested recording; wall includes end-lock acquisition wait. This is not uninstrumented production cost. on_measure records callback entry only, excluding cached View.measure calls. Trace sections are optional and add overhead; invalid ordering/unfinished records preclude exact exclusive CPU.")
    }
}
