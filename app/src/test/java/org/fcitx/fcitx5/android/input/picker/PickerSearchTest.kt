/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.picker

import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.core.view.descendants
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.core.FcitxAPI
import org.fcitx.fcitx5.android.daemon.FcitxConnection
import org.fcitx.fcitx5.android.daemon.FcitxDaemon
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.EditorSessionTracker
import org.fcitx.fcitx5.android.input.FcitxInputMethodService
import org.fcitx.fcitx5.android.input.keyboard.KeyAction
import org.fcitx.fcitx5.android.input.keyboard.KeyActionListener
import org.fcitx.fcitx5.android.input.keyboard.TextKeyView
import org.fcitx.fcitx5.android.input.popup.PopupActionListener
import org.fcitx.fcitx5.android.input.voice.js.JsAppDialog
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "zh-rCN-w393dp-h851dp-mdpi", application = FcitxApplication::class,
    shadows = [EditorApplicationShadow::class])
class PickerSearchTest {
    @Test fun choosingAnOfflineKeywordResultRestoresTheOriginalConnectionBeforeCommitting() =
        withSearch { service, original, result ->
            assertEquals("原应用", original.text.toString())
            val searchGeneration = FcitxDaemon.currentInputSession
            result.performClick()
            assertFalse(FcitxDaemon.isCurrentInputSession(searchGeneration))
            assertSame(service.applicationInputConnection, service.currentInputConnection)
            assertEquals("原应用🇨🇳", original.text.toString())
        }

    @Test fun aResultFromThePreviousEditorCannotCommit() = withSearch { service, original, result ->
        service.editorSession.start(EditorSessionTracker.Editor("fixture.app", 2, 1, 0), false)
        result.performClick()
        assertEquals("原应用", original.text.toString())
        assertSame(service.applicationInputConnection, service.currentInputConnection)
    }

    @Test fun aBoundResultCannotCommitAfterTheQueryChanges() = withSearch { service, original, result ->
        assertTrue(service.currentInputConnection!!.commitText("另一个查询", 1))
        result.performClick()
        assertEquals("原应用", original.text.toString())
        requireNotNull(service.jsAppDismiss).invoke()
    }

    private fun withSearch(check: (FcitxInputMethodService, EditText, View) -> Unit) {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val context = activity.get()
        val service = Robolectric.buildService(FcitxInputMethodService::class.java).get()
        val engineJobs = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val style = AppPrefs.getInstance().symbols.symbolPanelStyle
        val previousStyle = style.getValue()
        val original = EditText(context).apply { setText("原应用"); setSelection(text.length) }
        val keyboard = View(context)
        context.setContentView(FrameLayout(context).apply {
            addView(original, FrameLayout.LayoutParams(-1, 100))
            addView(keyboard, FrameLayout.LayoutParams(-1, 300, Gravity.BOTTOM))
        })
        var dialog: JsAppDialog? = null
        try {
            val editorInfo = EditorInfo().apply {
                packageName = "fixture.app"
                fieldId = 1
                inputType = InputType.TYPE_CLASS_TEXT
            }
            ReflectionHelpers.setField(service, "mInputEditorInfo", editorInfo)
            ReflectionHelpers.setField(service, "mStartedInputConnection", original.onCreateInputConnection(editorInfo))
            service.editorSession.start(EditorSessionTracker.Editor(
                editorInfo.packageName, editorInfo.fieldId, editorInfo.inputType, 0), false)
            val originalGeneration = FcitxDaemon.invalidateInputSession()
            service.fcitx = object : FcitxConnection {
                override val lifecycleScope get() = engineJobs
                override fun <T> runImmediately(block: org.fcitx.fcitx5.android.core.FcitxImmediateState.() -> T): T = error("No native engine")
                override suspend fun <T> runOnReady(block: suspend FcitxAPI.() -> T): T = error("No native engine")
                override fun runIfReady(block: suspend FcitxAPI.() -> Unit) = Unit
            }
            style.setValue(SymbolPanelStyle.Swan)
            val panel = SymbolPanelUi(context, ThemeManager.DefaultTheme, SymbolCatalogType.Emoji,
                6, 22f, DefaultPickerPolicy(), KeyActionListener { action, _ ->
                    if (action is KeyAction.CommitAction) service.currentInputConnection?.commitText(action.text, 1)
                }, PopupActionListener {})
            PickerSearch(service, SymbolCatalogType.Emoji, panel, keyboardView = { keyboard },
                present = { dialog = it; it.show() }, onClosed = {}).show()
            assertFalse(FcitxDaemon.isCurrentInputSession(originalGeneration))
            val window = requireNotNull(dialog)
            val view = window.window!!.decorView as ViewGroup
            val query = view.descendants.filterIsInstance<EditText>().single()
            assertTrue(service.currentInputConnection!!.commitText("中国", 1))
            assertEquals("中国", query.text.toString())
            assertEquals("原应用", original.text.toString())

            val grid = view.descendants.filterIsInstance<RecyclerView>().single()
            @Suppress("UNCHECKED_CAST")
            val adapter = grid.adapter as RecyclerView.Adapter<RecyclerView.ViewHolder>
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (adapter.itemCount == 0 && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            val result = (0 until adapter.itemCount).firstNotNullOf { position ->
                val holder = adapter.createViewHolder(grid, adapter.getItemViewType(position))
                adapter.bindViewHolder(holder, position)
                (holder.itemView as? TextKeyView)?.takeIf { it.mainText.text.toString() == "🇨🇳" }
            }
            check(service, original, result)
            assertFalse(window.isShowing)
        } finally {
            dialog?.dismiss()
            FcitxDaemon.invalidateInputSession()
            ReflectionHelpers.getField<Channel<Job>>(service, "jobs").cancel()
            engineJobs.cancel()
            style.setValue(previousStyle)
            activity.pause().stop().destroy()
        }
    }
}
