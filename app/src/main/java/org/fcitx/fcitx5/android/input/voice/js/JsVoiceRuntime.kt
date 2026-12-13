/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsInterruptedException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Source size, JS heap, host buffers and transport messages have independent budgets. */
internal object JsVoiceRuntime {
    const val MEMORY_BYTES = 32L * 1024 * 1024
    const val INITIALIZATION_MS = 2_000L
    const val APP_CALLBACK_MS = 180_000L
    const val APP_CONTINUOUS_JS_MS = 1_500L
    const val BINARY_BYTES = 4 * 1024 * 1024
    const val RESPONSE_BYTES = 2 * 1024 * 1024
    const val WEBSOCKET_BYTES = 1024L * 1024
    const val REQUEST_BYTES = 8L * 1024 * 1024

    private val executions = IdentityHashMap<QuickJs, JsExecutionBudget>()
    private val interrupted = Collections.newSetFromMap(WeakHashMap<QuickJs, Boolean>())

    fun create(): QuickJs {
        lateinit var js: QuickJs
        val execution = JsExecutionBudget(
            APP_CONTINUOUS_JS_MS,
            interrupt = { js.interruptEvaluation() },
            closeEngine = { js.close() },
        )
        js = QuickJs.create(execution.dispatcher).apply {
            memoryLimit = MEMORY_BYTES
            evaluationTimeoutMillis = INITIALIZATION_MS
        }
        synchronized(executions) { executions[js] = execution }
        js.onNativeClose {
            synchronized(executions) {
                executions.remove(js)
                if (execution.isPoisoned) interrupted += js
            }
            execution.close()
        }
        return js
    }

    /** The engine interrupt bounds CPU work; this also bounds a never-settling top-level Promise. */
    suspend fun initialize(js: QuickJs, source: String) = withTimeout(INITIALIZATION_MS) {
        js.evaluate<Any?>(source)
        Unit
    }

    /** The native deadline remains a total wall limit; suspended hosts use the outer callback limit. */
    fun prepareAppCallbacks(js: QuickJs) {
        js.evaluationTimeoutMillis = APP_CALLBACK_MS
        requireNotNull(synchronized(executions) { executions[js] }).enable()
    }

    /** Covers the initial evaluation and every Promise continuation after a native host wait. */
    suspend fun <T> withAppExecution(js: QuickJs, block: suspend () -> T): T {
        val execution = synchronized(executions) {
            if (js in interrupted) throw JsExecutionLimitException()
            requireNotNull(executions[js])
        }
        return withContext(execution.dispatcher) {
            execution.beginEvaluation()
            try {
                block().also { execution.checkUsable() }
            } catch (error: Throwable) {
                if (error is QuickJsInterruptedException) execution.markInterrupted()
                // evaluate() has released its native mutex here. Close on this same lane
                // before the caller or a queued native Promise settlement can resume.
                if (execution.isPoisoned) {
                    execution.closeIfPoisoned()
                    if (error !is JsExecutionLimitException) throw JsExecutionLimitException(error)
                }
                throw error
            }
        }
    }

    fun isAppExecutionPoisoned(js: QuickJs): Boolean =
        synchronized(executions) { js in interrupted || executions[js]?.isPoisoned == true }

    fun <T> hostCall(js: QuickJs, block: () -> T): T {
        val execution = synchronized(executions) {
            if (js in interrupted) throw JsExecutionLimitException()
            check(!js.isClosed) { "JavaScript engine is closed" }
            executions[js]
        }
        return if (execution != null) execution.hostCall(block) else block()
    }

    suspend fun <T> hostAsyncCall(js: QuickJs, block: suspend () -> T): T {
        val execution = synchronized(executions) {
            if (js in interrupted) throw JsExecutionLimitException()
            check(!js.isClosed) { "JavaScript engine is closed" }
            executions[js]
        }
        return if (execution != null) execution.hostAsyncCall(block)
        else withContext(Dispatchers.IO) { block() }
    }
}
