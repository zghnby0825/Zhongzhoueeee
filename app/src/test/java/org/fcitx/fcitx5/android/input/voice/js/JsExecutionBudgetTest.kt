/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JsExecutionBudgetTest {
    private class Timer(val delay: Long, val action: () -> Unit) {
        var canceled = false
    }

    @Test fun aCanceledTimerCannotInterruptTheNextSegment() = runBlocking {
        val timers = mutableListOf<Timer>()
        val interrupts = AtomicInteger()
        val budget = testBudget(timers, interrupts)
        budget.enable()
        try {
            withContext(budget.dispatcher) { Unit }
            val oldTimer = synchronized(timers) { timers.single() }
            withContext(budget.dispatcher) {
                assertTrue(oldTimer.canceled)
                val current = synchronized(timers) { timers.last() }
                oldTimer.action()
                assertEquals(0, interrupts.get())
                assertFalse(budget.isPoisoned)
                current.action()
                assertEquals(1, interrupts.get())
                assertTrue(budget.isPoisoned)
            }
        } finally {
            budget.close()
        }
    }

    @Test fun poisonClosesBetweenNativeExitAndTheNextRunnableWithoutDroppingFinally() = runBlocking {
        val timers = mutableListOf<Timer>()
        val events = mutableListOf<String>()
        val budget = JsExecutionBudget(
            continuousMillis = 100,
            interrupt = { events += "interrupt" },
            closeEngine = { events += "close" },
            schedule = { delay, action ->
                val timer = Timer(delay, action)
                synchronized(timers) { timers += timer }
                val cancel: () -> Unit = { timer.canceled = true }
                cancel
            },
        )
        budget.enable()
        try {
            withContext(budget.dispatcher) {
                events += "native entered"
                synchronized(timers) { timers.last() }.action()
                events += "native exited"
            }
            withContext(budget.dispatcher) {
                try {
                    events += "queued cancellation delivered"
                } finally {
                    events += "queued finally"
                }
            }
            assertEquals(
                listOf("native entered", "interrupt", "native exited", "close", "queued cancellation delivered", "queued finally"),
                events,
            )
        } finally {
            budget.close()
        }
    }

    @Test fun dispatcherReschedulingPreservesTheRemainingBudget() = runBlocking {
        val timers = mutableListOf<Timer>()
        val time = AtomicLong()
        val budget = testBudget(timers, AtomicInteger(), time)
        budget.enable()
        try {
            withContext(budget.dispatcher) {
                time.addAndGet(40)
                yield()
                val delays = synchronized(timers) { timers.map { it.delay } }
                assertEquals(listOf(100_000_000L, 99_999_960L), delays)
            }
        } finally {
            budget.close()
        }
    }

    @Test fun synchronousHostsPauseWithoutRestoringTheBudget() = runBlocking {
        val timers = mutableListOf<Timer>()
        val time = AtomicLong()
        val budget = testBudget(timers, AtomicInteger(), time)
        budget.enable()
        try {
            withContext(budget.dispatcher) {
                time.addAndGet(40)
                budget.hostCall { time.addAndGet(5_000_000_000L) }
                val delays = synchronized(timers) { timers.map { it.delay } }
                assertEquals(listOf(100_000_000L, 99_999_960L), delays)
            }
        } finally {
            budget.close()
        }
    }

    @Test fun anExhaustedBudgetCannotKeepCancelingZeroDelayTimers() = runBlocking {
        val timers = mutableListOf<Timer>()
        val time = AtomicLong()
        val interrupts = AtomicInteger()
        val budget = testBudget(timers, interrupts, time)
        budget.enable()
        try {
            withContext(budget.dispatcher) {
                time.set(100_000_000)
                budget.hostCall { Unit }
                assertEquals(1, interrupts.get())
                assertTrue(budget.isPoisoned)
                assertEquals(1, synchronized(timers) { timers.size })
            }
        } finally {
            budget.close()
        }
    }

    @Test fun actualHostSuspensionRestoresTheContinuousBudget() = runBlocking {
        val timers = mutableListOf<Timer>()
        val time = AtomicLong()
        val budget = testBudget(timers, AtomicInteger(), time)
        val hostEntered = CompletableDeferred<Unit>()
        val hostResult = CompletableDeferred<Unit>()
        budget.enable()
        try {
            val call = async {
                withContext(budget.dispatcher) {
                    time.addAndGet(40)
                    budget.hostAsyncCall {
                        hostEntered.complete(Unit)
                        hostResult.await()
                    }
                    assertEquals(100_000_000L, synchronized(timers) { timers.last().delay })
                }
            }
            withTimeout(2_000) { hostEntered.await() }
            // Queue behind the first segment so the host really suspends before completing.
            withContext(budget.dispatcher) { Unit }
            hostResult.complete(Unit)
            call.await()
        } finally {
            hostResult.complete(Unit)
            budget.close()
        }
    }

    private fun testBudget(
        timers: MutableList<Timer>,
        interrupts: AtomicInteger,
        time: AtomicLong = AtomicLong(),
    ) = JsExecutionBudget(
        continuousMillis = 100,
        interrupt = { interrupts.incrementAndGet(); Unit },
        nanoTime = time::get,
        schedule = { delay, action ->
            val timer = Timer(delay, action)
            synchronized(timers) { timers += timer }
            val cancel: () -> Unit = { timer.canceled = true }
            cancel
        },
    )
}
