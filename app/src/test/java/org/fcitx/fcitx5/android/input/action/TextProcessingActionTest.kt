/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.action

import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnectionWrapper
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import java.lang.reflect.Proxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.FcitxAPI
import org.fcitx.fcitx5.android.core.InputKeyGate
import org.fcitx.fcitx5.android.daemon.FcitxConnection
import org.fcitx.fcitx5.android.testing.FcitxDaemonTestDelegate
import org.fcitx.fcitx5.android.testing.FcitxDaemonTestShadow
import org.fcitx.fcitx5.android.input.EditorSessionTracker
import org.fcitx.fcitx5.android.input.FcitxInputMethodService
import org.fcitx.fcitx5.android.input.voice.js.JsServiceModeBinding
import org.fcitx.fcitx5.android.input.voice.js.JsTextProcessing
import org.fcitx.fcitx5.android.input.voice.js.JsVoicePluginMeta
import org.fcitx.fcitx5.android.input.voice.js.JsVoicePluginRecord
import org.fcitx.fcitx5.android.input.voice.js.JsVoicePluginStore
import org.fcitx.fcitx5.android.input.voice.js.JsVoiceProviders
import org.fcitx.fcitx5.android.input.voice.js.JsVoiceServices
import org.fcitx.fcitx5.android.input.wm.InputWindowManager
import org.fcitx.fcitx5.android.ui.common.WrappingActionRow
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.fcitx.fcitx5.android.utils.Locales
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

/** Use actual ButtonAction callbacks and the controller with the existing native FIFO substitute. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN", application = FcitxApplication::class,
    shadows = [EditorApplicationShadow::class, FcitxDaemonTestShadow::class])
class TextProcessingActionTest {
    private val pluginId = "text-action-mode-fixture"
    private val providerId = "js:" + pluginId
    private val serviceId = "text.assist"
    private val sourceText = "原文😀"
    private val resultText = "已处理：" + sourceText
    private var originalMode: String? = null
    private val preferences get() = RuntimeEnvironment.getApplication()
        .getSharedPreferences("js_text_processing", Context.MODE_PRIVATE)

    @Before fun installFixture() {
        originalMode = preferences.getString("mode", null)
        preferences.edit().putString("mode", command("english")).commit()
        val source = """
            foxy.plugin.register({id:'text-action-mode-fixture',name:'长按模式夹具',version:'1',hosts:[],features:[]});
            foxy.service.register({id:'text.assist',version:1,label:'文字处理',
              input:{type:'object',properties:{text:{type:'string'}},required:['text']},
              output:{type:'object',properties:{text:{type:'string'}},required:['text']},
              inputModes:[{id:'polish',label:'润色'},{id:'english',label:'英语'}],
              handle:function(c){return {text:'已处理：'+c.input.text};}});
        """.trimIndent()
        val meta = JsVoicePluginMeta(pluginId, "长按模式夹具", "1", emptyList(), emptyList(), emptyList())
        assertTrue(JsVoicePluginStore.save(JsVoicePluginRecord(meta, pluginId + ".js", 1), source))
        JsVoiceProviders.reload()
        val descriptors = runBlocking { withTimeout(15_000L) { JsVoiceServices.catalog(Locales.uiLanguageTag) } }
        assertEquals(listOf("polish", "english"), descriptors.single {
            it.pluginId == providerId && it.serviceId == serviceId
        }.inputModes!!.map { it.id })
    }

    @After fun restoreFixture() {
        ShadowDialog.getShownDialogs().filter { it.isShowing }.forEach { it.dismiss() }
        preferences.edit().apply {
            if (originalMode == null) remove("mode") else putString("mode", originalMode)
        }.commit()
        JsVoicePluginStore.delete(pluginId)
        JsVoiceProviders.reload()
        FcitxDaemonTestShadow.reset()
    }

    @Test fun genericIdleLongPressOpensOnlyTheSharedPickerAndCancelKeepsTheRememberedMode() {
        Harness().use { h ->
            val picker = h.longPress()
            assertSharedPicker(picker)
            assertTrue(h.modeButton(picker, "english").isChecked)
            assertEquals(command("english"), preferences.getString("mode", null))
            picker.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(picker.isShowing)
            h.assertNoQueuedOperation()
            assertEquals(JsTextProcessing.State.Idle, h.controller.state())
            assertEquals(command("english"), preferences.getString("mode", null))
            assertEquals(0, h.commits)
            assertEquals(0, h.composingWrites)
        }
    }

    @Test fun boundIdleLongPressAlsoOpensTheSharedPickerWithoutStartingItsBoundMode() {
        Harness().use { h ->
            val action = requireNotNull(ButtonAction.fromId(command("polish")))
            assertTrue(action is JsServiceModeButtonAction)
            assertTrue(action.hasLongPress)
            val picker = h.longPress(action)
            assertSharedPicker(picker)
            assertEquals(JsTextProcessing.State.Idle, h.controller.state())
            h.assertNoQueuedOperation()
            h.modeButton(picker, "polish").performClick()
            assertFalse(picker.isShowing)
            assertEquals(JsTextProcessing.State.Idle, h.controller.state())
            assertEquals(command("english"), preferences.getString("mode", null))
            h.runQueuedOperation()
            assertEquals(JsTextProcessing.State.Capturing, h.controller.state(processingTarget()))
            assertEquals(command("polish"), preferences.getString("mode", null))
            assertEquals(0, h.commits)
        }
    }

    @Test fun capturingLongPressKeepsTheOriginalMenuAndCancellingItsPickerContinuesCapture() {
        Harness().use { h ->
            h.startCapture()
            assertEquals(true, h.controller.capture(sourceText))
            val writes = h.composingWrites
            val menu = h.longPress()
            assertMenu(menu, h, listOf(R.string.js_text_service_choose, R.string.js_text_service_keep_original))
            click(menu, 0)
            val picker = h.awaitPicker()
            assertFalse(menu.isShowing)
            assertSharedPicker(picker)
            picker.cancel()
            assertEquals(JsTextProcessing.State.Capturing, h.controller.state(processingTarget()))
            assertEquals(sourceText, h.base.editable.toString())
            assertEquals(writes, h.composingWrites)
            assertEquals(0, h.commits)
            h.assertNoQueuedOperation()
        }
    }

    @Test fun capturingKeepOriginalStillUsesTheFifoAndCommitsTheSourceOnce() {
        Harness().use { h ->
            h.startCapture()
            assertEquals(true, h.controller.capture(sourceText))
            val menu = h.longPress()
            assertMenu(menu, h, listOf(R.string.js_text_service_choose, R.string.js_text_service_keep_original))
            click(menu, 1)
            assertFalse(menu.isShowing)
            assertEquals(JsTextProcessing.State.Capturing, h.controller.state())
            assertEquals(0, h.commits)
            h.runQueuedOperation()
            assertEquals(JsTextProcessing.State.Idle, h.controller.state())
            assertEquals(sourceText, h.base.editable.toString())
            assertEquals(1, h.commits)
        }
    }

    @Test fun previewLongPressKeepsResultConfirmationAndCommitsTheRealServiceOutputOnce() {
        Harness().use { h ->
            h.createPreview()
            val menu = h.longPress()
            assertMenu(menu, h, listOf(R.string.js_text_service_choose, R.string.js_text_service_keep_original,
                R.string.js_text_service_insert_result))
            menu.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(menu.isShowing)
            assertEquals(JsTextProcessing.State.Preview, h.controller.state(processingTarget()))
            h.assertNoQueuedOperation()
            assertEquals(0, h.commits)
            val confirm = h.longPress()
            click(confirm, 2)
            assertEquals(JsTextProcessing.State.Preview, h.controller.state())
            assertEquals(0, h.commits)
            h.runQueuedOperation()
            assertEquals(JsTextProcessing.State.Idle, h.controller.state())
            assertEquals(resultText, h.base.editable.toString())
            assertEquals(1, h.commits)
        }
    }

    @Test fun previewKeepOriginalRestoresTheSourceRatherThanTheTransformedResult() {
        Harness().use { h ->
            h.createPreview()
            val menu = h.longPress()
            assertMenu(menu, h, listOf(R.string.js_text_service_choose, R.string.js_text_service_keep_original,
                R.string.js_text_service_insert_result))
            click(menu, 1)
            h.runQueuedOperation()
            assertEquals(JsTextProcessing.State.Idle, h.controller.state())
            assertEquals(sourceText, h.base.editable.toString())
            assertEquals(1, h.commits)
        }
    }

    @Test fun anActiveMenuFromAnOldEditorCannotFinishIntoTheReplacementEditor() {
        Harness().use { h ->
            h.startCapture()
            assertEquals(true, h.controller.capture(sourceText))
            val menu = h.longPress()
            h.setEditor(2)
            click(menu, 1)
            h.assertNoQueuedOperation()
            assertEquals(0, h.commits)
            assertEquals(sourceText, h.base.editable.toString())
        }
    }

    private inner class Harness : AutoCloseable {
        val host = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val service = Robolectric.buildService(FcitxInputMethodService::class.java).get()
        val controller = service.textProcessing
        val base = BaseInputConnection(View(service), true)
        var commits = 0
        var composingWrites = 0
        private val connection = object : InputConnectionWrapper(base, false) {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                commits++
                return super.commitText(text, newCursorPosition)
            }
            override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
                composingWrites++
                return super.setComposingText(text, newCursorPosition)
            }
        }
        private val jobs = ReflectionHelpers.getField<Channel<Job>>(service, "jobs")
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val delivered = ReflectionHelpers.getField<MutableStateFlow<Long>>(service, "textProcessingEvents")
        private val gate = InputKeyGate().apply { running(); prepare(1L, true); resolve(1L, true) }
        private var barriers = 0L
        private val api = Proxy.newProxyInstance(FcitxAPI::class.java.classLoader, arrayOf(FcitxAPI::class.java)) { _, method, _ ->
            when (method.name) {
                "enqueueInputEventBarrier" -> (++barriers).also { delivered.value = it }
                "isEmpty" -> true
                else -> error("Unexpected engine operation: " + method.name)
            }
        } as FcitxAPI

        init {
            FcitxDaemonTestShadow.install(object : FcitxDaemonTestDelegate {
                override fun getCurrentInputSession() = 1L
                override fun requireInputSession() = false
                override fun captureInputKey() = gate.capture()
                override fun canDeliverInputKey(ticket: InputKeyGate.Ticket) = gate.canDeliver(ticket)
                override fun releaseInputKey(ticket: InputKeyGate.Ticket) { gate.release(ticket) }
            })
            service.fcitx = object : FcitxConnection {
                override val lifecycleScope get() = scope
                override fun <T> runImmediately(block: org.fcitx.fcitx5.android.core.FcitxImmediateState.() -> T): T = block(api)
                override suspend fun <T> runOnReady(block: suspend FcitxAPI.() -> T): T = block(api)
                override fun runIfReady(block: suspend FcitxAPI.() -> Unit) = Unit
            }
            ReflectionHelpers.setField(service, "mStartedInputConnection", connection)
            ReflectionHelpers.setField(service, "decorView", host.get().window.decorView)
            setEditor(1)
            val selection = ReflectionHelpers.getField<Any>(service, "selection")
            selection.javaClass.getMethod("resetTo", Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType).invoke(selection, 0, 0)
            assertTrue(service.canUseTextProcessing())
        }

        fun setEditor(fieldId: Int) {
            val info = EditorInfo().apply {
                packageName = "text.action.fixture"; this.fieldId = fieldId; inputType = InputType.TYPE_CLASS_TEXT
            }
            ReflectionHelpers.setField(service, "mInputEditorInfo", info)
            service.editorSession.start(EditorSessionTracker.Editor(info.packageName, info.fieldId,
                info.inputType, info.imeOptions), false)
        }

        fun longPress(action: ButtonAction = TextProcessingAction): AlertDialog {
            val before = ShadowDialog.getShownDialogs().count { it.isShowing }
            action.onLongPress(service, service, service.fcitx, InputWindowManager(), View(service))
            if (controller.state() == JsTextProcessing.State.Idle) awaitPicker()
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            assertTrue(dialog.isShowing)
            assertEquals("Long press must add exactly one visible dialog", before + 1,
                ShadowDialog.getShownDialogs().count { it.isShowing })
            assertTrue(dialog.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0)
            return dialog
        }

        fun awaitPicker(): AlertDialog {
            val job = requireNotNull(ReflectionHelpers.getField<Job?>(controller, "chooser"))
            await(job)
            assertFalse("The actual long-press chooser must complete discovery", job.isCancelled)
            return requireNotNull(ReflectionHelpers.getField<AlertDialog?>(controller, "chooserDialog"))
        }
        fun modeButton(dialog: AlertDialog, mode: String) = descendants(dialog.window!!.decorView)
            .filterIsInstance<MaterialButton>().single { it.tag == target(mode) }
        fun startCapture() {
            controller.toggle(processingTarget())
            runQueuedOperation()
            assertEquals(JsTextProcessing.State.Capturing, controller.state(processingTarget()))
            assertEquals(0, commits)
        }
        fun createPreview() {
            startCapture()
            assertEquals(true, controller.capture(sourceText))
            controller.toggle(processingTarget())
            runQueuedOperation()
            val call = requireNotNull(ReflectionHelpers.getField<Job?>(controller, "call"))
            await(call)
            assertFalse("The local service must execute without network or editor permissions", call.isCancelled)
            assertEquals(JsTextProcessing.State.Preview, controller.state(processingTarget()))
            assertEquals(resultText, base.editable.toString())
            assertEquals(0, commits)
        }
        fun runQueuedOperation() {
            val job = requireNotNull(jobs.tryReceive().getOrNull()) { "An accepted action must enter the real input FIFO" }
            assertFalse(job.isActive)
            job.start()
            await(job)
            assertFalse("The real FIFO action must complete", job.isCancelled)
            assertTrue(barriers >= 3)
            assertNoQueuedOperation()
        }
        fun assertNoQueuedOperation() {
            assertTrue("The action must enqueue no extra input operation", jobs.tryReceive().isFailure)
        }
        override fun close() {
            controller.detach(preserve = false)
            jobs.cancel()
            scope.cancel()
            service.lifecycleScope.cancel()
            shadowOf(Looper.getMainLooper()).idle()
            host.pause().stop().destroy()
        }
    }

    private fun assertSharedPicker(dialog: AlertDialog) {
        assertNull("Idle long press must skip the one-item intermediary menu", dialog.listView)
        assertTrue(descendants(dialog.window!!.decorView).any { it is WrappingActionRow })
        val buttons = descendants(dialog.window!!.decorView).filterIsInstance<MaterialButton>()
        assertEquals(listOf(target("polish"), target("english")), buttons.map { it.tag }
            .filterIsInstance<JsServiceModeBinding.Target>().filter { it.pluginId == providerId })
        assertFalse("The IME picker must not offer the toolbar's unbound/default button", buttons.any { it.tag == TextProcessingAction.id })
    }
    private fun assertMenu(dialog: AlertDialog, h: Harness, ids: List<Int>) {
        assertNotNull(dialog.listView)
        assertEquals(ids.map { h.service.getString(it) }, (0 until dialog.listView.adapter.count)
            .map { dialog.listView.adapter.getItem(it).toString() })
        assertEquals(h.controller.statusLabel(), dialog.findViewById<android.widget.TextView>(androidx.appcompat.R.id.alertTitle)?.text?.toString())
    }
    private fun click(dialog: AlertDialog, index: Int) {
        val list = dialog.listView
        assertTrue(list.performItemClick(null, index, list.adapter.getItemId(index)))
    }
    private fun target(mode: String) = JsServiceModeBinding.Target(providerId, serviceId, mode)
    private fun processingTarget() = JsTextProcessing.Target(providerId, serviceId, "polish")
    private fun command(mode: String) = requireNotNull(JsServiceModeBinding.encode(providerId, serviceId, mode))
    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
    private fun await(job: Job) = runBlocking {
        withTimeout(10_000L) {
            while (!job.isCompleted) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(1)
            }
        }
    }
}
