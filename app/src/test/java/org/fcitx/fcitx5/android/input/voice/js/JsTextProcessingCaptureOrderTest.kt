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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.core.FcitxAPI
import org.fcitx.fcitx5.android.core.FormattedText
import org.fcitx.fcitx5.android.core.InputKeyGate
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
class JsTextProcessingCaptureOrderTest {
    @After fun resetDaemon() { FcitxDaemonTestShadow.reset() }

    private class Harness(pendingPreedit: Boolean = false) : AutoCloseable {
        val service = Robolectric.buildService(FcitxInputMethodService::class.java).get()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val gate = InputKeyGate().apply { running(); prepare(1L, true); resolve(1L, true) }
        val base = BaseInputConnection(View(service), true)
        var commits = 0
        var finishes = 0
        var releases = 0
        val connection = object : InputConnectionWrapper(base, false) {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                commits++
                return super.commitText(text, newCursorPosition)
            }
            override fun finishComposingText(): Boolean {
                finishes++
                return super.finishComposingText()
            }
        }
        val controller = service.textProcessing
        val state = ReflectionHelpers.getField<JsTextProcessingState>(controller, "model")
        val jobs = ReflectionHelpers.getField<Channel<Job>>(service, "jobs")
        private val delivered = ReflectionHelpers.getField<MutableStateFlow<Long>>(service, "textProcessingEvents")
        val actions = mutableListOf<String>()
        private var marker = 0L
        private var resetPending = false
        private var resetMarker = 0L
        private val api = Proxy.newProxyInstance(FcitxAPI::class.java.classLoader,
            arrayOf(FcitxAPI::class.java)) { _, method, _ ->
            when (method.name) {
                "reset" -> { actions += "reset"; resetPending = true; Unit }
                "enqueueInputEventBarrier" -> {
                    val next = ++marker
                    actions += "barrier"
                    if (resetPending) resetMarker = next else delivered.value = next
                    next
                }
                else -> error("Unexpected engine operation: " + method.name)
            }
        } as FcitxAPI

        init {
            FcitxDaemonTestShadow.install(object : FcitxDaemonTestDelegate {
                override fun getCurrentInputSession() = 1L
                override fun requireInputSession() = false
                override fun captureInputKey() = gate.capture()
                override fun canDeliverInputKey(ticket: InputKeyGate.Ticket) = gate.canDeliver(ticket)
                override fun releaseInputKey(ticket: InputKeyGate.Ticket) { gate.release(ticket); releases++ }
            })
            service.fcitx = object : FcitxConnection {
                override val lifecycleScope = scope
                override fun <T> runImmediately(block: org.fcitx.fcitx5.android.core.FcitxImmediateState.() -> T): T = block(api)
                override suspend fun <T> runOnReady(block: suspend FcitxAPI.() -> T): T = block(api)
                override fun runIfReady(block: suspend FcitxAPI.() -> Unit) = Unit
            }
            val info = EditorInfo().apply {
                packageName = "fixture.app"; fieldId = 1; inputType = InputType.TYPE_CLASS_TEXT
            }
            ReflectionHelpers.setField(service, "mInputEditorInfo", info)
            ReflectionHelpers.setField(service, "mStartedInputConnection", connection)
            service.editorSession.start(EditorSessionTracker.Editor(info.packageName, info.fieldId,
                info.inputType, info.imeOptions), false)
            val selection = ReflectionHelpers.getField<Any>(service, "selection")
            selection.javaClass.getMethod("resetTo", Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType).invoke(selection, 0, 0)
            ReflectionHelpers.setField(controller, "token", service.editorSession.capture())
            ReflectionHelpers.setField(controller, "connection", connection)
            ReflectionHelpers.setField(controller, "sourceRevision", JsVoiceServices.sourceRevision)
            ReflectionHelpers.setField(controller, "anchor", 0)
            state.start(8192)
            state.insert("原文")
            val pending = if (pendingPreedit) "pin" else ""
            assertTrue(controller.preedit(FormattedText(arrayOf(pending),
                intArrayOf(TextFormatFlag.Underline.flag), pending.length)))
        }

        fun acknowledgeReset() {
            assertTrue(resetPending)
            assertTrue("The reset must be followed by its own event barrier", resetMarker > 0)
            assertTrue(controller.preedit(FormattedText.Empty))
            resetPending = false
            actions += "reset delivered"
            delivered.value = resetMarker
        }

        fun render() { assertTrue(controller.preedit(FormattedText.Empty)) }

        override fun close() {
            jobs.cancel()
            scope.cancel()
            service.lifecycleScope.cancel()
        }
    }

    @Test fun candidateCharacterWaitsForResetAndStaysBeforeTheNextFifoJob() = runBlocking {
        Harness(pendingPreedit = true).use { h ->
            val character = h.service.commitCandidateCharacter("字")
            var observed: String? = null
            val following = h.service.postFcitxJob { observed = h.state.source }
            assertSame(character, h.jobs.tryReceive().getOrThrow())
            character.start()
            assertFalse(character.isCompleted)
            assertEquals("原文", h.state.source)
            assertEquals("原文pin", h.base.editable.toString())
            assertNull(observed)
            h.acknowledgeReset()
            withTimeout(5_000L) { character.join() }
            assertFalse(character.isCancelled)
            assertEquals("原文字", h.state.source)
            assertEquals("原文字", h.base.editable.toString())
            assertSame(following, h.jobs.tryReceive().getOrThrow())
            following.start()
            withTimeout(5_000L) { following.join() }
            assertEquals("原文字", observed)
            assertTrue("A character must not enqueue a second literal job", h.jobs.tryReceive().isFailure)
            assertEquals(1, h.releases)
            assertEquals(0, h.commits)
            assertEquals(listOf("barrier", "reset", "barrier", "reset delivered", "barrier"), h.actions)
        }
    }

    @Test fun emptyVoiceCleanupKeepsTheProcessingRequestAlive() {
        Harness().use { h ->
            val request = requireNotNull(h.state.process())
            val call = Job()
            ReflectionHelpers.setField(h.controller, "call", call)
            h.service.clearVoiceComposingText()
            assertTrue(h.controller.isActive)
            assertEquals(JsTextProcessingState.Phase.Processing, h.state.phase)
            assertTrue(call.isActive)
            assertTrue(h.state.complete(request, "result"))
            assertEquals("原文", h.base.editable.toString())
            assertEquals(0, h.commits)
            assertEquals(0, h.finishes)
        }
    }

    @Test fun emptyVoiceCleanupDoesNotConfirmThePreview() {
        Harness().use { h ->
            val request = requireNotNull(h.state.process())
            assertTrue(h.state.complete(request, "result"))
            h.render()
            h.service.clearVoiceComposingText()
            assertTrue(h.controller.isActive)
            assertEquals(JsTextProcessingState.Phase.Preview, h.state.phase)
            assertEquals("原文", h.state.source)
            assertEquals("result", h.state.result)
            assertEquals("result", h.base.editable.toString())
            assertEquals(0, h.commits)
            assertEquals(0, h.finishes)
            assertEquals(0, BaseInputConnection.getComposingSpanStart(requireNotNull(h.base.editable)))
        }
    }

    @Test fun emptyVoiceCleanupRemovesOnlyTheUncommittedPartial() {
        Harness().use { h ->
            assertTrue(h.controller.voice("partial", final = false))
            assertEquals("原文partial", h.base.editable.toString())
            h.service.clearVoiceComposingText()
            assertEquals(JsTextProcessingState.Phase.Capturing, h.state.phase)
            assertEquals("原文", h.state.source)
            assertEquals("原文", h.base.editable.toString())
            assertEquals(0, h.commits)
            assertEquals(0, h.finishes)
        }
    }
}
