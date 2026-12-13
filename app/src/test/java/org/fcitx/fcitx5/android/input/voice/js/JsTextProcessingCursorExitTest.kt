/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import android.text.InputType
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnectionWrapper
import androidx.lifecycle.lifecycleScope
import java.lang.reflect.Proxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.core.FcitxAPI
import org.fcitx.fcitx5.android.core.FormattedText
import org.fcitx.fcitx5.android.core.TextFormatFlag
import org.fcitx.fcitx5.android.daemon.FcitxConnection
import org.fcitx.fcitx5.android.input.EditorSessionTracker
import org.fcitx.fcitx5.android.input.FcitxInputMethodService
import org.fcitx.fcitx5.android.testing.FcitxDaemonTestDelegate
import org.fcitx.fcitx5.android.testing.FcitxDaemonTestShadow
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FcitxApplication::class,
    shadows = [EditorApplicationShadow::class, FcitxDaemonTestShadow::class])
class JsTextProcessingCursorExitTest {
    @After fun resetDaemon() { FcitxDaemonTestShadow.reset() }

    private class Harness(pendingPreedit: Boolean = true) : AutoCloseable {
        val service = Robolectric.buildService(FcitxInputMethodService::class.java).get()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val base = BaseInputConnection(View(service), true).apply {
            commitText("beforeafter", 1)
            setSelection(6, 6)
        }
        var finishes = 0
        val connection = object : InputConnectionWrapper(base, false) {
            override fun finishComposingText(): Boolean { finishes++; return super.finishComposingText() }
        }
        var nativePending = pendingPreedit
        val actions = mutableListOf<String>()
        val api = Proxy.newProxyInstance(FcitxAPI::class.java.classLoader, arrayOf(FcitxAPI::class.java)) { _, method, _ ->
            when (method.name) {
                "focusOutIn" -> { actions += "focusOutIn"; nativePending = false; Unit }
                "isEmpty" -> !nativePending
                "select" -> {
                    actions += "select"
                    if (nativePending) { base.commitText("OLD_CANDIDATE", 1); true } else false
                }
                else -> error("Unexpected engine operation: " + method.name)
            }
        } as FcitxAPI
        val controller = service.textProcessing
        val state = ReflectionHelpers.getField<JsTextProcessingState>(controller, "model")
        val jobs: Channel<Job> = ReflectionHelpers.getField(service, "jobs")

        init {
            FcitxDaemonTestShadow.install(object : FcitxDaemonTestDelegate {
                override fun getCurrentInputSession() = 1L
            })
            service.fcitx = object : FcitxConnection {
                override val lifecycleScope = scope
                override fun <T> runImmediately(block: org.fcitx.fcitx5.android.core.FcitxImmediateState.() -> T): T = block(api)
                override suspend fun <T> runOnReady(block: suspend FcitxAPI.() -> T): T = block(api)
                override fun runIfReady(block: suspend FcitxAPI.() -> Unit) = Unit
            }
            val info = EditorInfo().apply { packageName = "fixture.app"; fieldId = 1; inputType = InputType.TYPE_CLASS_TEXT }
            ReflectionHelpers.setField(service, "mInputEditorInfo", info)
            ReflectionHelpers.setField(service, "mStartedInputConnection", connection)
            service.editorSession.start(EditorSessionTracker.Editor(info.packageName, info.fieldId, info.inputType, info.imeOptions), false)
            val selection = ReflectionHelpers.getField<Any>(service, "selection")
            selection.javaClass.getMethod("resetTo", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(selection, 6, 6)
            ReflectionHelpers.setField(controller, "token", service.editorSession.capture())
            ReflectionHelpers.setField(controller, "connection", connection)
            ReflectionHelpers.setField(controller, "sourceRevision", JsVoiceServices.sourceRevision)
            ReflectionHelpers.setField(controller, "anchor", 6)
            state.start(8192)
            state.insert("原文")
            val value = if (pendingPreedit) "pin" else ""
            assertTrue(controller.preedit(FormattedText(arrayOf(value), intArrayOf(TextFormatFlag.Underline.flag), value.length)))
        }

        fun moveCursor(start: Int, end: Int = start) {
            base.setSelection(start, end)
            val method = FcitxInputMethodService::class.java.getDeclaredMethod("handleCursorUpdate",
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            method.isAccessible = true
            method.invoke(service, start, end, 6, 6 + state.source.length + if (nativePending) 3 else 0, 0)
        }

        suspend fun runNextQueuedJob() {
            val job = jobs.tryReceive().getOrThrow()
            job.start()
            job.join()
            assertFalse(job.isCancelled)
        }

        suspend fun runRemainingQueuedJobs() {
            while (true) {
                val job = jobs.tryReceive().getOrNull() ?: return
                job.start()
                job.join()
                assertFalse(job.isCancelled)
            }
        }

        override fun close() {
            jobs.cancel()
            scope.cancel()
            service.lifecycleScope.cancel()
        }
    }

    @Test fun leavingProjectionPreservesTextAndClearsNativeBeforeAnOldCandidateCanCommit() = runBlocking {
        Harness().use { h ->
            val original = h.base.editable.toString()
            h.moveCursor(0)
            assertFalse(h.controller.isActive)
            assertEquals(original, h.base.editable.toString())
            assertEquals(1, h.finishes)
            assertEquals(-1, BaseInputConnection.getComposingSpanStart(requireNotNull(h.base.editable)))
            assertTrue(h.nativePending)
            h.service.postFcitxJob { select(0) }
            h.runNextQueuedJob()
            assertFalse(h.nativePending)
            h.runNextQueuedJob()
            assertEquals(listOf("focusOutIn", "select"), h.actions)
            assertEquals(original, h.base.editable.toString())
            assertEquals(1, h.finishes)
        }
    }

    @Test fun aComposingAcknowledgementCannotCancelAlreadyQueuedNativeCleanup() = runBlocking {
        Harness().use { h ->
            val original = h.base.editable.toString()
            h.moveCursor(0)
            val beforeAck = ReflectionHelpers.getField<Int>(h.service, "cursorUpdateIndex")
            // Android acknowledges finishComposingText before the queued native job starts.
            h.service.onUpdateSelection(0, 0, 0, 0, -1, -1)
            assertEquals(beforeAck + 1, ReflectionHelpers.getField<Int>(h.service, "cursorUpdateIndex"))
            h.service.postFcitxJob { select(0) }
            h.runNextQueuedJob()
            assertFalse(h.nativePending)
            h.runRemainingQueuedJobs()
            assertEquals(listOf("focusOutIn", "select"), h.actions)
            assertEquals(original, h.base.editable.toString())
            assertEquals(1, h.finishes)
        }
    }

    @Test fun aSelectionWithPendingPreeditAlsoRevokesTheNativeComposition() = runBlocking {
        Harness().use { h ->
            val original = h.base.editable.toString()
            h.moveCursor(7, 8)
            assertFalse(h.controller.isActive)
            h.runNextQueuedJob()
            assertFalse(h.nativePending)
            assertEquals(listOf("focusOutIn"), h.actions)
            assertEquals(original, h.base.editable.toString())
            assertEquals(1, h.finishes)
        }
    }

    @Test fun selectionInsideSourceWithoutPendingPreeditRemainsEditable() {
        Harness(pendingPreedit = false).use { h ->
            h.moveCursor(7)
            assertTrue(h.controller.isActive)
            assertEquals(1, h.state.selectionStart)
            assertEquals(0, h.finishes)
            assertTrue(h.jobs.tryReceive().isFailure)
        }
    }

    @Test fun aChangedInputConnectionIsNeitherFinishedNorClearedByTheOldCapture() {
        Harness().use { h ->
            val original = h.base.editable.toString()
            val replacement = BaseInputConnection(View(h.service), true).apply { commitText("replacement", 1) }
            ReflectionHelpers.setField(h.service, "mStartedInputConnection", replacement)
            h.moveCursor(0)
            assertFalse(h.controller.isActive)
            assertEquals(0, h.finishes)
            assertTrue(h.jobs.tryReceive().isFailure)
            assertEquals(original, h.base.editable.toString())
            assertEquals("replacement", replacement.editable.toString())
        }
    }
}
