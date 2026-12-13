/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import com.dokar.quickjs.QuickJs
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JsExecutionRuntimeTest {
    @Test fun initializationAndAsyncWallBudgetsStayIndependent() {
        val js = JsVoiceRuntime.create()
        try {
            assertEquals(2_000L, js.evaluationTimeoutMillis)
            assertEquals(1_500L, JsVoiceRuntime.APP_CONTINUOUS_JS_MS)
            JsVoiceRuntime.prepareAppCallbacks(js)
            assertEquals(180_000L, js.evaluationTimeoutMillis)
        } finally {
            js.close()
        }
    }

    @Test fun pureJsLoopPoisonsTheEngineAndRejectsAnotherCallback() = runBlocking {
        withAppEngine { js ->
            expectShortInterruption { evaluate(js, "while (true) {}") }
            assertTrue(JsVoiceRuntime.isAppExecutionPoisoned(js))
            assertTrue("Interrupted engine must close before its caller resumes", js.isClosed)
            val next = runCatching { evaluate(js, "'must not run'") }.exceptionOrNull()
            assertTrue(next.toString(), next is JsExecutionLimitException)
        }
    }

    @Test fun immediatelyResolvedPromiseJobsCannotRefreshTheJsBudget() = runBlocking {
        withAppEngine { js ->
            expectShortInterruption {
                evaluate(js, "(async function() { while (true) await Promise.resolve(); })()")
            }
        }
    }

    @Test fun aLoopAfterSlowHostWorkStillGetsTheShortExecutionBudget() = runBlocking {
        withAppEngine { js ->
            val reachedHost = CompletableDeferred<Unit>()
            js.hostAsyncFunction("hostWait") {
                delay(JsVoiceRuntime.APP_CONTINUOUS_JS_MS + 100)
                reachedHost.complete(Unit)
                "done"
            }
            expectShortInterruption(maxElapsedMs = 4_500) {
                evaluate(js, "(async function() { await hostWait(); while (true) {} })()")
            }
            assertTrue(reachedHost.isCompleted)
        }
    }

    @Test fun anUnawaitedHostCannotDisableThePureJsLimit() = runBlocking {
        withAppEngine { js ->
            js.hostAsyncFunction("backgroundHost") { delay(3_000); "done" }
            expectShortInterruption { evaluate(js, "backgroundHost(); while (true) {}") }
        }
    }

    @Test fun blockingHostWorkCanExceedTheJsBudgetAndReturnNormally() = runBlocking {
        val js = JsVoiceRuntime.create()
        val hostCalls = AtomicInteger()
        try {
            JsVoiceStubNatives.install(js, "zh-CN", JsHostSession.APP)
            js.hostAsyncFunction("slowHttp") {
                hostCalls.incrementAndGet()
                Thread.sleep(JsVoiceRuntime.APP_CONTINUOUS_JS_MS + 100)
                "response"
            }
            JsVoiceRuntime.initialize(js, JsVoicePrelude.SOURCE + "\n" + """
                foxy.websocket.onMessage(async function(socket, text) {
                  return text === "slow" ? await slowHttp() : text;
                });
            """.trimIndent())
            JsVoiceRuntime.prepareAppCallbacks(js)
            js.evaluationTimeoutMillis = 5_000
            withTimeout(8_000) {
                val started = System.nanoTime()
                for ((payload, expected) in listOf("slow" to "response", "next" to "next")) {
                    val outcome = JsVoiceInvoker.call(
                        evaluate = { evaluate(js, it) },
                        name = "ws",
                        argJson = """{"kind":"message","socket":"1","payload":${JsonPrimitive(payload)}}""",
                        timeoutMs = 5_000,
                        cleanupEvaluate = { code ->
                            if (JsVoiceRuntime.isAppExecutionPoisoned(js)) null else evaluate(js, code)
                        },
                    )
                    assertNull(outcome.error)
                    assertEquals(JsonPrimitive(expected), outcome.result)
                    assertFalse(JsVoiceRuntime.isAppExecutionPoisoned(js))
                }
                assertTrue((System.nanoTime() - started) / 1_000_000 >= JsVoiceRuntime.APP_CONTINUOUS_JS_MS)
                assertEquals(1, hostCalls.get())
            }
        } finally {
            js.close()
        }
    }

    @Test fun synchronousHostWorkIsExcludedAndNullableResultsRunOnlyOnce() = runBlocking {
        withAppEngine { js ->
            val calls = AtomicInteger()
            js.hostFunction("slowHost") {
                calls.incrementAndGet()
                Thread.sleep(JsVoiceRuntime.APP_CONTINUOUS_JS_MS + 100)
                null
            }
            assertNull(evaluate(js, "slowHost()"))
            assertEquals(1, calls.get())
            assertFalse(JsVoiceRuntime.isAppExecutionPoisoned(js))
        }
    }

    @Test fun repeatedCheapSynchronousHostCallsCannotRefreshTheJsBudget() = runBlocking {
        withAppEngine { js ->
            val calls = AtomicInteger()
            js.hostFunction("cheapHost") { calls.incrementAndGet(); null }
            expectShortInterruption { evaluate(js, "while (true) cheapHost()") }
            assertTrue(calls.get() > 0)
        }
    }

    @Test fun aQueuedHostCannotRunAfterTheCurrentEvaluationIsInterrupted() = runBlocking {
        withAppEngine { js ->
            val hostCalls = AtomicInteger()
            js.hostAsyncFunction("queuedHost") { hostCalls.incrementAndGet(); "late" }
            expectShortInterruption { evaluate(js, "queuedHost(); while (true) {}") }
            assertTrue(js.isClosed)
            assertEquals(0, hostCalls.get())
            val blocked = runCatching { JsVoiceRuntime.hostCall(js) { hostCalls.incrementAndGet() } }.exceptionOrNull()
            assertTrue(blocked.toString(), blocked is JsExecutionLimitException)
            assertEquals(0, hostCalls.get())
        }
    }

    @Test fun lateHostSuccessAndFailureFinishAfterPoisonWithoutReenteringJs() = runBlocking {
        for (reject in listOf(false, true)) withAppEngine { js ->
            val hostEntered = CompletableDeferred<Unit>()
            val releaseHost = CompletableDeferred<Unit>()
            val hostFinished = CompletableDeferred<Unit>()
            val lateJs = AtomicInteger()
            js.hostFunction("recordLateJs") { lateJs.incrementAndGet(); null }
            js.hostAsyncFunction("lateHost") {
                withContext(NonCancellable) {
                    hostEntered.complete(Unit)
                    try {
                        releaseHost.await()
                        if (reject) error("late native rejection")
                        "late native success"
                    } finally {
                        hostFinished.complete(Unit)
                    }
                }
            }
            js.hostAsyncFunction("startLoop") {
                hostEntered.await()
                "ready"
            }
            try {
                expectShortInterruption {
                    evaluate(js, "(async function() { lateHost().then(recordLateJs, recordLateJs); await startLoop(); while (true) {} })()")
                }
                assertTrue(js.isClosed)
                assertTrue(JsVoiceRuntime.isAppExecutionPoisoned(js))
            } finally {
                releaseHost.complete(Unit)
                withTimeout(2_000) { hostFinished.await() }
            }
            assertEquals(0, lateJs.get())
        }
    }

    @Test fun cancellingAHostWaitDoesNotPoisonTheNextNormalEvaluation() = runBlocking {
        withAppEngine { js ->
            val entered = CompletableDeferred<Unit>()
            val hostResult = CompletableDeferred<String>()
            js.hostAsyncFunction("cancelableHost") {
                entered.complete(Unit)
                hostResult.await()
            }
            val pending = async { evaluate(js, "(async function() { return await cancelableHost(); })()") }
            withTimeout(2_000) { entered.await() }
            pending.cancelAndJoin()
            hostResult.complete("late")
            assertFalse(JsVoiceRuntime.isAppExecutionPoisoned(js))
            assertEquals("normal", evaluate(js, "'normal'"))
        }
    }

    private suspend fun expectShortInterruption(maxElapsedMs: Long = 4_000, block: suspend () -> Any?) {
        val started = System.nanoTime()
        val failure = runCatching { block() }.exceptionOrNull()
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(failure.toString(), failure is JsExecutionLimitException)
        assertTrue("Short JS limit took $elapsedMs ms", elapsedMs < maxElapsedMs)
    }

    private suspend fun evaluate(js: QuickJs, source: String): String? =
        JsVoiceRuntime.withAppExecution(js) { js.evaluate<String>(source) }

    private suspend fun withAppEngine(block: suspend (QuickJs) -> Unit) {
        val js = JsVoiceRuntime.create()
        try {
            JsVoiceRuntime.prepareAppCallbacks(js)
            // A failed watchdog must fail this test promptly instead of retaining a native loop
            // for the full production 180-second safety deadline.
            js.evaluationTimeoutMillis = 5_000
            withTimeout(8_000) { block(js) }
        } finally {
            js.close()
        }
    }
}
