/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * QuickJS-kt's evaluation timeout includes suspended native bindings. This watchdog instead
 * bounds each uninterrupted engine continuation, including the pending Promise job loop.
 * Native bindings run outside this dispatcher; their Promise settlement returns to its lane.
 * Scheduling alone preserves remaining time. Only an actual suspension with pending host work
 * restores the full continuous budget. Once interrupted, shared Promise jobs cannot be isolated
 * to one logical callback, so the engine is poisoned and must be closed by its App session.
 */
internal class JsExecutionBudget(
    private val continuousMillis: Long,
    private val interrupt: () -> Unit,
    private val closeEngine: () -> Unit = {},
    private val nanoTime: () -> Long = System::nanoTime,
    private val schedule: (Long, () -> Unit) -> (() -> Unit) = ::scheduleTimeout,
) : AutoCloseable {
    private class Segment(val thread: Thread, var remainingNanos: Long) {
        var startedNanos = 0L
        var pauseDepth = 0
        var ticket: Any? = null
        var cancelTimeout: (() -> Unit)? = null
    }

    private val stateLock = Any()
    private val appLane = Dispatchers.IO.limitedParallelism(1)
    private var activeSegment: Segment? = null
    private var closed = false
    private var engineCloseStarted = false
    private var pendingHosts = 0
    private var remainingNanos = TimeUnit.MILLISECONDS.toNanos(continuousMillis)
    @Volatile private var enabled = false
    @Volatile var isPoisoned = false
        private set

    val dispatcher: CoroutineDispatcher = object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            val delegate = if (enabled) appLane else Dispatchers.IO
            delegate.dispatch(context, Runnable { runSegment(block) })
        }
    }

    fun enable() = synchronized(stateLock) {
        check(!closed) { "JavaScript execution budget is closed" }
        enabled = true
    }

    /** A new caller evaluation starts on the same serial lane as native Promise settlement. */
    fun beginEvaluation() = synchronized(stateLock) {
        checkUsable()
        remainingNanos = TimeUnit.MILLISECONDS.toNanos(continuousMillis)
        activeSegment?.takeIf { it.thread === Thread.currentThread() }?.let {
            disarm(it)
            it.remainingNanos = remainingNanos
            arm(it)
        }
    }

    fun checkUsable() {
        if (isPoisoned) throw JsExecutionLimitException()
        check(!closed) { "JavaScript execution budget is closed" }
    }

    fun markInterrupted() = synchronized(stateLock) {
        isPoisoned = true
        activeSegment?.let(::disarm)
    }

    /** A host operation releases the JS lane even when its implementation blocks an I/O thread. */
    suspend fun <T> hostAsyncCall(block: suspend () -> T): T {
        synchronized(stateLock) { checkUsable(); pendingHosts++ }
        try {
            return withContext(Dispatchers.IO) {
                checkUsable()
                block().also { checkUsable() }
            }
        } finally {
            synchronized(stateLock) { pendingHosts-- }
        }
    }

    /** Synchronous host work is excluded without granting a fresh JS budget on every call. */
    fun <T> hostCall(block: () -> T): T {
        val segment = synchronized(stateLock) {
            checkUsable()
            activeSegment?.takeIf { it.thread === Thread.currentThread() }?.also {
                if (it.pauseDepth++ == 0) {
                    it.remainingNanos = (it.remainingNanos - (nanoTime() - it.startedNanos)).coerceAtLeast(0)
                    disarm(it)
                }
            }
        }
        try {
            return block()
        } finally {
            if (segment != null) synchronized(stateLock) {
                if (--segment.pauseDepth == 0 && activeSegment === segment && !closed && !isPoisoned) arm(segment)
            }
        }
    }

    override fun close() {
        synchronized(stateLock) {
            closed = true
            activeSegment?.let(::disarm)
        }
    }

    /** Called only after native code has unwound, never by the interrupt timer thread. */
    fun closeIfPoisoned() {
        val closeNow = synchronized(stateLock) {
            if (!isPoisoned || closed || engineCloseStarted) false
            else { engineCloseStarted = true; true }
        }
        if (closeNow) runCatching(closeEngine)
    }

    private fun runSegment(block: Runnable) {
        // Preserve Runnable delivery: QuickJS's canceled jobs still need to resume their
        // finally blocks. Closing first makes its isClosed checks skip native resolution.
        closeIfPoisoned()
        val segment = synchronized(stateLock) {
            if (!enabled || closed || isPoisoned) null
            else Segment(Thread.currentThread(), remainingNanos).also {
                activeSegment = it
                arm(it)
            }
        }
        try {
            block.run()
        } finally {
            if (segment != null) synchronized(stateLock) {
                if (segment.pauseDepth == 0) {
                    segment.remainingNanos = (segment.remainingNanos - (nanoTime() - segment.startedNanos)).coerceAtLeast(0)
                }
                remainingNanos = if (pendingHosts > 0) TimeUnit.MILLISECONDS.toNanos(continuousMillis)
                else segment.remainingNanos
                disarm(segment)
                if (activeSegment === segment) activeSegment = null
            }
            closeIfPoisoned()
        }
    }

    // All App engine continuations share appLane. Disarming and interrupting take the same
    // lock, so a canceled timer cannot interrupt the next continuation or a later evaluation.
    private fun arm(segment: Segment) {
        // An endless cheap native-call loop must not keep canceling a zero-delay timer
        // before the watchdog thread can acquire the lock.
        if (segment.remainingNanos <= 0) {
            isPoisoned = true
            runCatching(interrupt)
            return
        }
        val ticket = Any()
        segment.ticket = ticket
        segment.startedNanos = nanoTime()
        segment.cancelTimeout = schedule(segment.remainingNanos) {
            synchronized(stateLock) {
                if (!closed && activeSegment === segment && segment.ticket === ticket && segment.pauseDepth == 0) {
                    segment.ticket = null
                    isPoisoned = true
                    // QuickJS may close between scheduling and interruption; its public API
                    // checks closure while holding the library's native interrupt mutex.
                    runCatching(interrupt)
                }
            }
        }
    }

    private fun disarm(segment: Segment) {
        segment.ticket = null
        segment.cancelTimeout?.invoke()
        segment.cancelTimeout = null
    }

    private companion object {
        val watchdog = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "js-execution-budget").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }

        fun scheduleTimeout(delayNanos: Long, action: () -> Unit): () -> Unit {
            val future = watchdog.schedule(Runnable(action), delayNanos, TimeUnit.NANOSECONDS)
            return { future.cancel(false); Unit }
        }
    }
}
