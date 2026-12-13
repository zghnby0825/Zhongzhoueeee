/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.ViewGroup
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
import org.fcitx.fcitx5.android.core.FcitxAPI
import org.fcitx.fcitx5.android.core.InputKeyGate
import org.fcitx.fcitx5.android.daemon.FcitxConnection
import org.fcitx.fcitx5.android.input.EditorSessionTracker
import org.fcitx.fcitx5.android.input.FcitxInputMethodService
import org.fcitx.fcitx5.android.testing.FcitxDaemonTestDelegate
import org.fcitx.fcitx5.android.testing.FcitxDaemonTestShadow
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.fcitx.fcitx5.android.utils.Locales
import org.fcitx.fcitx5.android.utils.appContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** Real controller/catalog/dialog callbacks; only the admitted native FIFO has a test engine. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FcitxApplication::class,
    shadows = [EditorApplicationShadow::class, FcitxDaemonTestShadow::class])
class JsTextProcessingChooserTest {
    private val providerId = "js:text-mode-chooser-fixture"
    private val serviceId = "text.assist"
    private val preferences get() = appContext.getSharedPreferences("js_text_processing", Context.MODE_PRIVATE)
    private var originalMode: String? = null

    @Before fun installLocalServiceFixture() {
        originalMode = preferences.getString("mode", null)
        val source = """
            foxy.plugin.register({id:'text-mode-chooser-fixture',name:'选择器测试插件',version:'1',hosts:[],features:[]});
            foxy.service.register({id:'text.assist',version:1,label:'文字处理',
              input:{type:'object',properties:{text:{type:'string'}},required:['text']},
              output:{type:'object',properties:{text:{type:'string'}},required:['text']},
              inputModes:[{id:'polish',label:'润色'},{id:'english',label:'英语'}],
              handle:function(c){return {text:c.input.text};}});
        """.trimIndent()
        val meta = JsVoicePluginMeta("text-mode-chooser-fixture", "选择器测试插件", "1",
            emptyList(), emptyList(), emptyList())
        assertTrue(JsVoicePluginStore.save(JsVoicePluginRecord(meta, "text-mode-chooser-fixture.js", 1), source))
        JsVoiceProviders.reload()
        // Discover the real local script before Main launches the chooser's asynchronous projection.
        val descriptors = runBlocking { withTimeout(15_000L) { JsVoiceServices.catalog(Locales.uiLanguageTag) } }
        assertEquals(listOf("polish", "english"), descriptors.single {
            it.pluginId == providerId && it.serviceId == serviceId
        }.inputModes!!.map { it.id })
    }

    @After fun restoreFixtureAndPreferences() {
        preferences.edit().apply {
            if (originalMode == null) remove("mode") else putString("mode", originalMode)
        }.commit()
        JsVoicePluginStore.delete("text-mode-chooser-fixture")
        JsVoiceProviders.reload()
        FcitxDaemonTestShadow.reset()
    }

    private inner class Harness : AutoCloseable {
        val host = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val service = Robolectric.buildService(FcitxInputMethodService::class.java).get()
        val controller = service.textProcessing
        val base = BaseInputConnection(View(service), true)
        var commits = 0
        var composingWrites = 0
        val connection = object : InputConnectionWrapper(base, false) {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                commits++
                return super.commitText(text, newCursorPosition)
            }
            override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
                composingWrites++
                return super.setComposingText(text, newCursorPosition)
            }
        }
        val jobs = ReflectionHelpers.getField<Channel<Job>>(service, "jobs")
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val delivered = ReflectionHelpers.getField<MutableStateFlow<Long>>(service, "textProcessingEvents")
        private val gate = InputKeyGate().apply { running(); prepare(1L, true); resolve(1L, true) }
        var barriers = 0L
        var releases = 0
        private val api = Proxy.newProxyInstance(FcitxAPI::class.java.classLoader,
            arrayOf(FcitxAPI::class.java)) { _, method, _ ->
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
                override fun releaseInputKey(ticket: InputKeyGate.Ticket) { gate.release(ticket); releases++ }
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
            assertTrue("The attached fixture must exercise the permitted chooser", service.canUseTextProcessing())
        }

        fun setEditor(fieldId: Int) {
            val info = EditorInfo().apply {
                packageName = "text.mode.fixture"; this.fieldId = fieldId; inputType = InputType.TYPE_CLASS_TEXT
            }
            ReflectionHelpers.setField(service, "mInputEditorInfo", info)
            service.editorSession.start(EditorSessionTracker.Editor(info.packageName, info.fieldId,
                info.inputType, info.imeOptions), false)
        }

        fun choose(): AlertDialog {
            controller.choose()
            val job = requireNotNull(ReflectionHelpers.getField<Job?>(controller, "chooser"))
            await(job)
            assertFalse("Chooser discovery must not be cancelled", job.isCancelled)
            val dialog = requireNotNull(ReflectionHelpers.getField<AlertDialog?>(controller, "chooserDialog"))
            assertTrue("The IME showDialog path must show the actual picker", dialog.isShowing)
            return dialog
        }

        fun button(dialog: AlertDialog, mode: String): MaterialButton = descendants(dialog.window!!.decorView)
            .filterIsInstance<MaterialButton>().single { it.tag == target(mode) }

        fun runQueuedChoice() {
            val job = requireNotNull(jobs.tryReceive().getOrNull()) { "Selection must enter the existing input FIFO" }
            assertFalse(job.isActive)
            job.start()
            await(job)
            assertFalse("The admitted mode selection must complete", job.isCancelled)
            assertTrue("One choice must enqueue only one operation", jobs.tryReceive().isFailure)
        }

        fun assertNoQueuedChoice() {
            assertTrue("A rejected or cancelled choice must not enter the FIFO", jobs.tryReceive().isFailure)
            assertFalse(controller.isActive)
            assertEquals(0, commits)
            assertEquals(0, composingWrites)
            assertEquals(0, releases)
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

    @Test fun cancellingTheIdleChooserKeepsTheRememberedModeAndOriginalConnectionUntouched() {
        val remembered = command("english")
        preferences.edit().putString("mode", remembered).commit()
        Harness().use { harness ->
            val dialog = harness.choose()
            assertTrue(harness.button(dialog, "english").isChecked)
            assertFalse(harness.button(dialog, "polish").isChecked)
            dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(dialog.isShowing)
            assertEquals(remembered, preferences.getString("mode", null))
            harness.assertNoQueuedChoice()
        }
    }

    @Test fun choosingAnExactModeStartsCaptureAndRemembersItOnlyAfterItsAdmittedFifoOperation() {
        preferences.edit().putString("mode", command("english")).commit()
        Harness().use { harness ->
            val dialog = harness.choose()
            val button = harness.button(dialog, "polish")
            button.performClick()
            button.performClick()
            assertFalse(dialog.isShowing)
            assertEquals(JsTextProcessing.State.Idle, harness.controller.state())
            assertEquals(command("english"), preferences.getString("mode", null))
            harness.runQueuedChoice()
            assertEquals(JsTextProcessing.State.Capturing, harness.controller.state(processingTarget("polish")))
            assertEquals(JsTextProcessing.State.Idle, harness.controller.state(processingTarget("english")))
            assertEquals(command("polish"), preferences.getString("mode", null))
            assertTrue("Capture starts after the native event barrier", harness.barriers >= 3)
            assertEquals(1, harness.releases)
            assertEquals(0, harness.commits)
            assertEquals(0, harness.composingWrites)
            assertEquals("", harness.base.editable.toString())
            val reopened = harness.choose()
            assertTrue(harness.button(reopened, "polish").isChecked)
            reopened.cancel()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(JsTextProcessing.State.Capturing, harness.controller.state(processingTarget("polish")))
            assertEquals(command("polish"), preferences.getString("mode", null))
            assertTrue(harness.jobs.tryReceive().isFailure)
        }
    }

    @Test fun replacingTheEditorWhileTheChooserIsOpenRejectsItsOldCallback() = assertStaleChoice { harness ->
        harness.setEditor(2)
    }

    @Test fun replacingOnlyTheInputConnectionWhileTheChooserIsOpenRejectsItsOldCallback() = assertStaleChoice { harness ->
        ReflectionHelpers.setField(harness.service, "mStartedInputConnection", BaseInputConnection(View(harness.service), true))
    }

    @Test fun sourceRevisionChangedWhileTheChooserIsOpenRejectsItsOldCallback() = assertStaleChoice {
        JsVoiceServices.invalidate()
    }

    @Test fun controllerAuthorityChangedWhileTheChooserIsOpenRejectsItsOldCallback() = assertStaleChoice { harness ->
        val revision = ReflectionHelpers.getField<Long>(harness.controller, "authorityRevision")
        ReflectionHelpers.setField(harness.controller, "authorityRevision", revision + 1)
    }

    @Test fun revokingTheActualPluginAuthorityClosesItsChooserWithoutChangingTheRememberedMode() {
        preferences.edit().putString("mode", command("english")).commit()
        Harness().use { harness ->
            val dialog = harness.choose()
            val staleButton = harness.button(dialog, "polish")
            JsTextProcessing.onPluginAuthorizationChanging(providerId)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse("Authorization revocation closes the actual controller chooser", dialog.isShowing)
            staleButton.performClick()
            assertEquals(command("english"), preferences.getString("mode", null))
            harness.assertNoQueuedChoice()
        }
    }

    @Test fun replacingTheEditorAfterClickBeforeItsFifoRunsCannotStartCaptureInTheNewEditor() {
        preferences.edit().putString("mode", command("english")).commit()
        Harness().use { harness ->
            val dialog = harness.choose()
            harness.button(dialog, "polish").performClick()
            assertFalse(dialog.isShowing)
            harness.setEditor(2)
            harness.runQueuedChoice()
            assertEquals(JsTextProcessing.State.Idle, harness.controller.state())
            assertEquals(command("english"), preferences.getString("mode", null))
            assertEquals(1, harness.releases)
            assertEquals(0, harness.commits)
            assertEquals(0, harness.composingWrites)
        }
    }

    @Test fun openingANewerChooserDismissesTheOldOneAndItsOldButtonCannotStartCapture() {
        preferences.edit().putString("mode", command("english")).commit()
        Harness().use { harness ->
            val old = harness.choose()
            val staleButton = harness.button(old, "polish")
            val current = harness.choose()
            assertFalse(old.isShowing)
            assertTrue(current.isShowing)
            staleButton.performClick()
            assertEquals(command("english"), preferences.getString("mode", null))
            harness.assertNoQueuedChoice()
            current.cancel()
        }
    }

    private fun assertStaleChoice(invalidate: (Harness) -> Unit) {
        val remembered = command("english")
        preferences.edit().putString("mode", remembered).commit()
        Harness().use { harness ->
            val dialog = harness.choose()
            val button = harness.button(dialog, "polish")
            invalidate(harness)
            assertTrue("The callback guard is tested while the picker remains open", dialog.isShowing)
            button.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(dialog.isShowing)
            assertEquals(remembered, preferences.getString("mode", null))
            harness.assertNoQueuedChoice()
        }
    }

    /** Pump the real Main looper while the chooser's Default-dispatcher catalog projection settles. */
    private fun await(job: Job) = runBlocking {
        withTimeout(10_000L) {
            while (!job.isCompleted) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(1)
            }
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun target(mode: String) = JsServiceModeBinding.Target(providerId, serviceId, mode)
    private fun processingTarget(mode: String) = JsTextProcessing.Target(providerId, serviceId, mode)
    private fun command(mode: String) = requireNotNull(JsServiceModeBinding.encode(providerId, serviceId, mode))
    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup) {
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) }
    } else emptyList()
}
