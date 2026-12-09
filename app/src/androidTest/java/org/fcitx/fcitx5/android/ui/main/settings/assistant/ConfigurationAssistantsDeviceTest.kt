/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.ui.main.settings.assistant

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.ContextThemeWrapper
import android.os.SystemClock
import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.widget.NestedScrollView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.button.MaterialButton
import com.google.android.material.tabs.TabLayout
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.input.config.UserConfigFiles
import org.fcitx.fcitx5.android.input.voice.js.JsVoiceSettingsStore
import org.fcitx.fcitx5.android.ui.main.settings.assistant.layout.LayoutAssistantWorkspace
import org.fcitx.fcitx5.android.ui.main.settings.behavior.TextKeyboardLayoutEditorActivity
import org.fcitx.fcitx5.android.ui.main.settings.behavior.data.LayoutDataManager
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorKeyPosition
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.KeyboardCanvasOverlay
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.KeyboardKeyInspector
import org.fcitx.fcitx5.android.ui.main.settings.behavior.preview.KeyboardPreviewManager
import org.fcitx.fcitx5.android.ui.main.settings.assistant.rime.RimeAssistantActivity
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class ConfigurationAssistantsDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    private fun <T> main(block: () -> T): T =
        FutureTask(block).also(instrumentation::runOnMainSync).get(30, TimeUnit.SECONDS)

    private fun await(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 45_000
        do {
            if (condition()) return
            SystemClock.sleep(40)
        } while (SystemClock.elapsedRealtime() < deadline)
        fail(message)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(owner: Any, name: String): T {
        val direct = owner.javaClass.declaredFields.firstOrNull { it.name == name }
        if (direct != null) {
            direct.isAccessible = true
            return direct.get(owner) as T
        }
        val suffix = name.replaceFirstChar { it.uppercase() }
        val getterName = "get" + suffix
        val getter = generateSequence(owner.javaClass) { it.superclass }
            .mapNotNull { type -> type.declaredMethods.firstOrNull { it.name == getterName && it.parameterCount == 0 } }
            .firstOrNull() ?: error("Missing test accessor")
        getter.isAccessible = true
        return getter.invoke(owner) as T
    }

    /** Replace only non-secret connection metadata, and restore it even after a failed fixture. */
    private fun isolateAssistantConnection(): () -> Unit {
        val owner = "configuration-assistants"
        val names = listOf("endpoint", "model", "protocol", "revision", "approved")
        val original = names.associateWith { JsVoiceSettingsStore.value(owner, it) }
        val pendingDirectory = File(context.noBackupFilesDir, "assistant_pending")
        val pendingFiles = pendingDirectory.listFiles().orEmpty().associate { file ->
            check(file.isFile && file.canonicalFile.parentFile == pendingDirectory.canonicalFile)
            file.name to file.readBytes()
        }
        val history = context.getSharedPreferences("configuration_assistant_history", Context.MODE_PRIVATE)
        val historyBefore = listOf("layout", "rime").associateWith { history.getString(AssistantHistoryCodec.key(it), null) }
        val restore = {
            val preferences = context.getSharedPreferences("js_voice_plugins", android.content.Context.MODE_PRIVATE)
            val editor = preferences.edit()
            names.forEach { name ->
                val key = JsVoiceSettingsStore.valueKey(owner, name)
                val value = original[name]
                if (value == null) editor.remove(key) else editor.putString(key, value)
            }
            check(editor.commit()) { "Cannot persist restored assistant connection metadata" }
            check(names.all { JsVoiceSettingsStore.value(owner, it) == original[it] }) {
                "Assistant connection metadata did not restore"
            }
            pendingDirectory.listFiles().orEmpty().forEach { check(it.isFile && it.delete()) }
            if (pendingFiles.isNotEmpty()) check(pendingDirectory.isDirectory || pendingDirectory.mkdirs())
            pendingFiles.forEach { (name, bytes) -> File(pendingDirectory, name).writeBytes(bytes) }
            val historyEditor = history.edit()
            historyBefore.forEach { (kind, value) ->
                if (value == null) historyEditor.remove(AssistantHistoryCodec.key(kind))
                else historyEditor.putString(AssistantHistoryCodec.key(kind), value)
            }
            check(historyEditor.commit())
        }
        try {
            pendingDirectory.listFiles().orEmpty().forEach { check(it.isFile && it.delete()) }
            check(history.edit().remove(AssistantHistoryCodec.key("layout")).remove(AssistantHistoryCodec.key("rime")).commit())
            JsVoiceSettingsStore.setValue(owner, "endpoint", "https://offline.invalid/v1")
            JsVoiceSettingsStore.setValue(owner, "model", "offline-device-fixture")
            JsVoiceSettingsStore.setValue(owner, "protocol", "chat")
            JsVoiceSettingsStore.setValue(owner, "revision", UUID.randomUUID().toString())
            AssistantConfigStore.approve(AssistantConfigStore.load())
        } catch (failure: Throwable) {
            restore()
            throw failure
        }
        return restore
    }

    /** Present a locally validated proposal through the same gated controls as a model reply. */
    private fun showOfflineProposal(panel: AssistantPanel, snapshot: AssistantSnapshot, proposal: AssistantProposal, recordToken: String? = null) {
        main {
            val gate = field<AssistantRequestGate>(panel, "gate")
            val ticket = gate.begin()
            val pendingType = AssistantPanel::class.java.declaredClasses.single { it.simpleName == "Pending" }
            val constructor = pendingType.declaredConstructors.single { it.parameterCount == 4 }
                .apply { isAccessible = true }
            val pending = constructor.newInstance(snapshot, proposal, ticket, AssistantConfigStore.load())
            pendingType.getDeclaredField("recordToken").apply { isAccessible = true }.set(pending, recordToken)
            AssistantPanel::class.java.getDeclaredMethod("showProposal", pendingType)
                .apply { isAccessible = true }.invoke(panel, pending)
        }
    }

    private fun views(root: View): List<View> = buildList {
        add(root)
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) addAll(views(root.getChildAt(index)))
        }
    }

    private fun actuallyVisible(view: View): Boolean {
        val visible = Rect()
        return view.isShown && view.getGlobalVisibleRect(visible) && visible.width() > 0 && visible.height() > 0
    }

    private fun assertComposerWithIme(activity: Activity, panel: AssistantPanel, additional: List<View> = emptyList()) {
        val input = field<TextInputEditText>(panel, "input")
        val send = field<MaterialButton>(panel, "send")
        main {
            input.requestFocus()
            val ime = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            ime.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
        await("The real input method did not become visible") {
            main { ViewCompat.getRootWindowInsets(activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true }
        }
        await("The composer is clipped or hidden behind the input method") {
            main {
                val decor = activity.window.decorView
                val insets = ViewCompat.getRootWindowInsets(decor) ?: return@main false
                val keyboardTop = decor.height - insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                (listOf(input, send) + additional).all { view ->
                    val visible = Rect()
                    val location = IntArray(2).also(view::getLocationOnScreen)
                    view.width > 0 && view.height > 0 && view.isShown && view.getGlobalVisibleRect(visible) && visible.height() == view.height &&
                        visible.width() == view.width && location[1] + view.height <= keyboardTop
                }
            }
        }
        val scroll = field<NestedScrollView>(panel, "viewport")
        main { scroll.fullScroll(View.FOCUS_UP) }
        instrumentation.waitForIdleSync()
        main {
            assertTrue("The send action must not move with conversation scrolling", actuallyVisible(send))
            val ime = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            ime.hideSoftInputFromWindow(input.windowToken, 0)
            input.clearFocus()
        }
        await("The input method did not hide") {
            main { ViewCompat.getRootWindowInsets(activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) != true }
        }
    }

    private fun screenRect(view: View): Rect {
        val location = IntArray(2).also(view::getLocationOnScreen)
        return Rect(location[0], location[1], location[0] + view.width, location[1] + view.height)
    }

    private fun assertConversationChrome(activity: Activity, panel: AssistantPanel, tabs: TabLayout, profile: String) {
        val body = field<NestedScrollView>(panel, "viewport")
        val appBar = activity.findViewById<com.google.android.material.appbar.AppBarLayout>(R.id.layout_editor_app_bar)
        val controls = listOf(field<TextInputEditText>(panel, "input"), field<MaterialButton>(panel, "send"),
            field<MaterialButton>(panel, "apply"))
        main { appBar.setExpanded(true, false) }
        await("The title did not expand before the gesture check") { main { appBar.top == 0 } }
        val range = main { appBar.totalScrollRange }
        assertTrue("The real title needs a collapsible range", range > 0)
        main {
            val maximum = body.getChildAt(0).height - body.height
            assertTrue("The demo conversation must be long enough for a downward drag away from its top", maximum > range * 4)
            body.scrollTo(0, maximum / 2)
        }
        instrumentation.waitForIdleSync()
        val expandedTabs = main { screenRect(tabs) }
        val fixedFooter = main { controls.map(::screenRect) }
        fun drag(upward: Boolean) {
            val area = main { Rect().also { assertTrue(body.getGlobalVisibleRect(it)) } }
            val x = area.left + 12
            val high = area.top + area.height() / 5
            val low = area.bottom - area.height() / 5
            shell("input swipe $x " + (if (upward) low else high) + " $x " + (if (upward) high else low) + " 450")
            instrumentation.waitForIdleSync()
        }
        drag(true)
        await("An upward conversation gesture did not collapse the real title") { main { appBar.top == -range } }
        val collapsedTabs = main { screenRect(tabs) }
        main {
            assertEquals(expandedTabs.top - range, collapsedTabs.top)
            assertTrue(actuallyVisible(tabs))
            assertEquals(fixedFooter, controls.map(::screenRect))
            assertTrue(controls.all(::actuallyVisible))
        }
        saveScreenEvidence(profile, "title-collapsed")
        drag(true)
        main { assertEquals("The three tabs must stay fixed as the body continues scrolling", collapsedTabs, screenRect(tabs)) }
        drag(false)
        await("A downward conversation gesture did not reveal the real title") { main { appBar.top == 0 } }
        main {
            assertTrue("The title must return before the conversation reaches its beginning", body.scrollY > 0)
            assertEquals(expandedTabs, screenRect(tabs))
            assertEquals(fixedFooter, controls.map(::screenRect))
        }
        saveScreenEvidence(profile, "title-expanded")
    }

    private fun alphabet(main: String, alt: String) = mutableMapOf<String, Any?>(
        "type" to "AlphabetKey", "main" to main, "alt" to alt, "width" to 1.0
    )

    private var previousPreviewTapCompletedAt = 0L

    private fun tapPreview(preview: NestedScrollView, overlay: KeyboardCanvasOverlay, position: EditorKeyPosition) {
        // Programmatic tab changes emit no pointer events between these independent taps.
        // Keep the platform from treating the second tap as a double tap on the canvas.
        val remaining = previousPreviewTapCompletedAt + android.view.ViewConfiguration.getDoubleTapTimeout() + 1 -
            SystemClock.uptimeMillis()
        if (remaining > 0) SystemClock.sleep(remaining)
        instrumentation.waitForIdleSync()
        val (screenX, screenY) = main {
            val bounds = android.graphics.RectF(overlay.boundsProvider().single { it.position == position }.rect)
            val visible = Rect()
            assertTrue(overlay.getLocalVisibleRect(visible) && bounds.intersect(android.graphics.RectF(visible)))
            val overlayOrigin = IntArray(2).also(overlay::getLocationOnScreen)
            val x = bounds.centerX() + overlayOrigin[0]
            val y = bounds.centerY() + overlayOrigin[1]
            val viewport = Rect()
            assertTrue(preview.getGlobalVisibleRect(viewport) && viewport.contains(x.toInt(), y.toInt()))
            x to y
        }
        shell("input tap ${screenX.toInt()} ${screenY.toInt()}")
        previousPreviewTapCompletedAt = SystemClock.uptimeMillis()
        instrumentation.waitForIdleSync()
    }

    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
        instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes() }

    private fun swipe(startX: Int, startY: Int, endX: Int, endY: Int) {
        val downTime = SystemClock.uptimeMillis()
        fun send(action: Int, x: Float, y: Float) {
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { instrumentation.sendPointerSync(event) }
            finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN, startX.toFloat(), startY.toFloat())
        // Deliver the full distance even if a frame takes longer than expected on the emulator.
        val steps = 12
        for (step in 1..steps) {
            SystemClock.sleep(24)
            val fraction = step.toFloat() / steps
            send(MotionEvent.ACTION_MOVE, startX + (endX - startX) * fraction, startY + (endY - startY) * fraction)
        }
        // Settle at the endpoint before release so the assertions measure a drag without a fling.
        SystemClock.sleep(80)
        send(MotionEvent.ACTION_MOVE, endX.toFloat(), endY.toFloat())
        send(MotionEvent.ACTION_UP, endX.toFloat(), endY.toFloat())
    }

    private fun awaitDraw(view: View) {
        val drawn = CountDownLatch(1)
        val observer = main { view.viewTreeObserver }
        val listener = object : android.view.ViewTreeObserver.OnDrawListener {
            override fun onDraw() {
                drawn.countDown()
            }
        }
        main {
            observer.addOnDrawListener(listener)
            view.invalidate()
        }
        assertTrue("The assistant preview did not draw", drawn.await(10, TimeUnit.SECONDS))
        main {
            if (observer.isAlive) observer.removeOnDrawListener(listener)
        }
        instrumentation.waitForIdleSync()
    }

    private fun savePreviewEvidence(view: View, profile: String) {
        val parent = File(requireNotNull(context.getExternalFilesDir(null)),
            "test-evidence/configuration-assistants/" + profile)
        check(parent.isDirectory || parent.mkdirs())
        val preview = main {
            assertTrue("The proposal view is not attached to the visible assistant", view.isShown)
            assertTrue("The proposal view has no measured size", view.width > 0 && view.height > 0)
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
        }
        try {
            val image = File(parent, "layout-proposal-preview.png")
            check(image.createNewFile())
            image.outputStream().use { check(preview.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { preview.recycle() }

        val screen = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            val image = File(parent, "layout-proposal-screen.png")
            check(image.createNewFile())
            image.outputStream().use { check(screen.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { screen.recycle() }
    }
    private fun saveScreenEvidence(profile: String, state: String) {
        val parent = File(requireNotNull(context.getExternalFilesDir(null)),
            "test-evidence/configuration-assistants/" + profile)
        check(parent.isDirectory || parent.mkdirs())
        val screen = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            val image = File(parent, "layout-preview-" + state + ".png")
            check(image.createNewFile())
            image.outputStream().use { check(screen.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { screen.recycle() }
    }

    private fun assertDiffColors(root: View) {
        val code = views(root).filterIsInstance<TextView>().single { text ->
            (text.text as? Spanned)?.let { source ->
                source.getSpans(0, source.length, AssistantMarkdownView.DiffLineBackgroundSpan::class.java).isNotEmpty()
            } == true
        }
        val source = code.text as Spanned
        val rows = source.getSpans(0, source.length, AssistantMarkdownView.DiffLineBackgroundSpan::class.java)
        assertTrue("Deleted source rows need their own background", rows.any { source[source.getSpanStart(it)] == '-' })
        assertTrue("Added source rows need their own background", rows.any { source[source.getSpanStart(it)] == '+' })
        assertTrue("Diff rows must retain independently colored syntax", source.getSpans(0, source.length,
            ForegroundColorSpan::class.java).map { it.foregroundColor }.distinct().size >= 3)
    }

    /** Native Android rendering of demo-only content, without changing the device theme or clipboard. */
    private fun saveDiffThemeEvidence(source: String, language: String, profile: String) {
        val parent = File(requireNotNull(context.getExternalFilesDir(null)),
            "test-evidence/configuration-assistants/" + profile)
        check(parent.isDirectory || parent.mkdirs())
        for ((name, theme) in listOf("light" to R.style.Theme_FcitxSettings_Base_Light,
            "dark" to R.style.Theme_FcitxSettings_Base_Dark)) {
            val bitmap = main {
                val view = AssistantMarkdownView(ContextThemeWrapper(context, theme)).apply { setDiff(source, language) }
                view.measure(View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                view.layout(0, 0, view.measuredWidth, view.measuredHeight)
                assertDiffColors(view)
                Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
            }
            try {
                val image = File(parent, "diff-" + language + "-" + name + ".png")
                check(image.createNewFile())
                image.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { bitmap.recycle() }
        }
    }

    @Test fun layoutTabReturnsToSameKeyAndOfflineProposalPreviewsAppliesAndUndoesWithoutSaving() {
        check(context.packageName.endsWith(".debug"))
        val profile = "assistant-device-" + UUID.randomUUID()
        check(UserConfigFiles.normalizeTextKeyboardLayoutProfile(profile) == profile)
        val file = requireNotNull(UserConfigFiles.textKeyboardLayoutJson(profile))
        check(!file.exists())
        val bytes = LayoutDataManager(context).apply {
            entries["rime"] = mutableListOf(mutableListOf(alphabet("a", "A"), alphabet("b", "B")))
        }.exportCurrentJsonCompact().toByteArray(Charsets.UTF_8)
        check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
        check(file.createNewFile())
        var page: TextKeyboardLayoutEditorActivity? = null
        var proposalNeedsUndo = false
        val restoreConnection = isolateAssistantConnection()
        try {
            file.writeBytes(bytes)
            val opened = instrumentation.startActivitySync(Intent(context, TextKeyboardLayoutEditorActivity::class.java)
                .putExtra(TextKeyboardLayoutEditorActivity.EXTRA_INITIAL_PROFILE, profile)
                .putExtra(TextKeyboardLayoutEditorActivity.EXTRA_INITIAL_LAYOUT, "rime")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)) as TextKeyboardLayoutEditorActivity
            page = opened
            val root = opened.window.decorView as ViewGroup
            val preview = main { opened.findViewById<NestedScrollView>(R.id.layout_editor_preview_scroll) }
            val overlay = main { views(root).filterIsInstance<KeyboardCanvasOverlay>().single() }
            val inspector = main { views(root).filterIsInstance<KeyboardKeyInspector>().single() }
            val tabs = main { field<TabLayout>(opened, "viewTabs") }
            val data = field<LayoutDataManager>(opened, "dataManager")
            val selectedPositions = java.util.Collections.synchronizedList(mutableListOf<EditorKeyPosition>())
            val touchEvents = java.util.Collections.synchronizedList(mutableListOf<String>())
            main {
                overlay.setOnTouchListener { _, event ->
                    val hit = overlay.boundsProvider().firstOrNull { it.rect.contains(event.x, event.y) }?.position
                    touchEvents += "action=${event.actionMasked}, time=${event.eventTime}, hit=$hit, layoutPending=${overlay.isLayoutRequested}"
                    false
                }
                val select = overlay.onSelect
                overlay.onSelect = { position ->
                    selectedPositions += position
                    select(position)
                }
            }

            await("Inactive layout fixture did not render its keyboard") {
                main { opened.hasWindowFocus() && overlay.boundsProvider().size == 2 }
            }
            tapPreview(preview, overlay, EditorKeyPosition(0, 0))
            await("The fixture key inspector did not open") {
                main {
                    field<EditorKeyPosition?>(opened, "selectedKey") != null && inspector.isShown &&
                        views(inspector).filterIsInstance<TextInputLayout>().any { it.editText?.text?.toString() == "a" }
                }
            }

            main { tabs.getTabAt(2)!!.select() }
            await("The layout assistant tab did not hide the main keyboard preview") {
                main { tabs.selectedTabPosition == 2 && field<AssistantPanel>(opened, "layoutAssistantPanel").isShown && preview.visibility == View.GONE && actuallyVisible(tabs) }
            }
            main { tabs.getTabAt(1)!!.select() }
            await("The structure tab did not become active") { main { tabs.selectedTabPosition == 1 } }
            tapPreview(preview, overlay, EditorKeyPosition(0, 0))
            try {
                await("Tapping the already selected key did not return to its KEY editor") {
                    main {
                        tabs.selectedTabPosition == 0 && field<EditorKeyPosition?>(opened, "selectedKey") != null && inspector.isShown &&
                            views(inspector).filterIsInstance<TextInputLayout>().any { it.editText?.text?.toString() == "a" }
                    }
                }
            } catch (failure: AssertionError) {
                val pageState = main {
                    "tab=${tabs.selectedTabPosition}, editor=${field<Any>(opened, "editorPanel")}, " +
                        "selected=${field<EditorKeyPosition?>(opened, "selectedKey")}, " +
                        "inspectorVisibility=${inspector.visibility}, inspectorShown=${inspector.isShown}, " +
                        "fields=${views(inspector).filterIsInstance<TextInputLayout>().map { it.editText?.text?.toString() }}"
                }
                val taps = synchronized(selectedPositions) { selectedPositions.toList() }
                val touches = synchronized(touchEvents) { touchEvents.toList() }
                throw AssertionError("${failure.message}; state=[$pageState]; canvasSelectionCallbacks=$taps; touches=$touches", failure)
            }

            main { tabs.getTabAt(2)!!.select() }
            await("The assistant workspace did not return with its fixed tabs after navigation") {
                main { tabs.selectedTabPosition == 2 && field<AssistantPanel>(opened, "layoutAssistantPanel").isShown && preview.visibility == View.GONE && actuallyVisible(tabs) }
            }
            val workspace = field<LayoutAssistantWorkspace>(opened, "layoutAssistantWorkspace")
            val previewManager = main { field<KeyboardPreviewManager>(opened, "previewManager") }
            val keyboardBeforeApply = main { requireNotNull(field<View?>(previewManager, "previewKeyboard")) }
            assertFalse("AI conversations use their detached comparison instead of the main keyboard", main { actuallyVisible(keyboardBeforeApply) })
            val snapshot = runBlocking { workspace.capture() }
            val response = buildJsonObject {
                put("message", "Change the isolated fixture's alternate character.")
                put("operations", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "update_key"); put("row", 0); put("column", 0)
                        put("set", buildJsonObject { put("alt", "C") })
                    })
                })
            }
            val proposal = requireNotNull(runBlocking { workspace.propose(response, snapshot) })
            val renderedPreview = requireNotNull(proposal.preview)
            val panel = field<AssistantPanel>(opened, "layoutAssistantPanel")
            assertComposerWithIme(opened, panel)
            val assistantPageScroll = field<NestedScrollView>(panel, "viewport")
            val proposalHost = field<LinearLayout>(panel, "proposalView")
            showOfflineProposal(panel, snapshot, proposal)
            main { assertDiffColors(proposalHost) }
            saveDiffThemeEvidence(proposal.diff, "json", profile)
            val primaryApply = field<MaterialButton>(panel, "apply")
            main {
                assertEquals("Only the footer may offer initial apply", 1, views(panel).filterIsInstance<MaterialButton>()
                    .count { it.isShown && it.text.toString() == opened.getString(R.string.assistant_apply) })
                assertTrue("The proposal reply must not duplicate the initial apply button", views(proposalHost)
                    .filterIsInstance<MaterialButton>().none { it.isShown })
                assistantPageScroll.post { assistantPageScroll.fullScroll(View.FOCUS_DOWN) }
            }
            await("The detached workspace proposal preview was not actually visible") {
                main { actuallyVisible(renderedPreview) }
            }
            val previewLabels = main {
                views(renderedPreview).filterIsInstance<TextView>().map { it.text.toString() }.toSet()
            }
            assertTrue("The before label is missing from the proposal", opened.getString(R.string.layout_assistant_before) in previewLabels)
            assertTrue("The after label is missing from the proposal", opened.getString(R.string.layout_assistant_after) in previewLabels)
            val previewFrames = main {
                views(renderedPreview).filterIsInstance<FrameLayout>().filter { it.tag is KeyboardPreviewManager }
            }
            assertEquals("The proposal must render both before and after keyboards", 2, previewFrames.size)
            await("The before/after keyboard previews did not finish layout") {
                main {
                    previewFrames.all { frame ->
                        val keyboard = field<View?>(frame.tag as KeyboardPreviewManager, "previewKeyboard")
                        keyboard != null && keyboard.isShown && keyboard.width > 0 && keyboard.height > 0
                    }
                }
            }
            awaitDraw(renderedPreview)
            savePreviewEvidence(renderedPreview, profile)

            assertEquals("A", data.entries.getValue("rime")[0][0]["alt"])
            proposalNeedsUndo = true
            main { assertTrue("The footer must apply the reviewed proposal", primaryApply.performClick()) }
            await("Applying the offline proposal did not update the hidden editor draft") {
                main { data.entries.getValue("rime")[0][0]["alt"] == "C" && preview.visibility == View.GONE }
            }
            val keyboardAfterApply = main { requireNotNull(field<View?>(previewManager, "previewKeyboard")) }
            main { assistantPageScroll.scrollTo(0, 0) }
            assertFalse("The main keyboard must remain hidden after applying", main { actuallyVisible(keyboardAfterApply) })
            saveScreenEvidence(profile, "after-apply")
            assertEquals("C", main { data.entries.getValue("rime")[0][0]["alt"] })
            assertArrayEquals("Assistant proposal must remain an in-memory draft", bytes, file.readBytes())

            val undo = field<View>(panel, "undoDraft")
            assertTrue("The assistant footer must offer undo for the applied draft", main { undo.isEnabled && actuallyVisible(undo) })
            main {
                val input = field<TextInputEditText>(panel, "input")
                input.setText("A long draft question that must wrap without covering the bottom actions.\n".repeat(12))
                input.setSelection(input.text!!.length)
            }
            assertComposerWithIme(opened, panel, listOf(undo))
            main { assertTrue(undo.performClick()) }
            await("One undo did not restore the draft while keeping the main keyboard hidden") {
                main { data.entries.getValue("rime")[0][0]["alt"] == "A" && preview.visibility == View.GONE }
            }
            saveScreenEvidence(profile, "after-undo")
            assertArrayEquals("Undo must not persist the isolated draft", bytes, file.readBytes())
            assertFalse("One bottom undo must consume the whole assistant proposal", main { undo.isEnabled })
            proposalNeedsUndo = false
            await("The last reply did not offer re-apply after undo") {
                main { views(proposalHost).filterIsInstance<MaterialButton>().any {
                    it.isShown && it.isEnabled && it.text.toString() == opened.getString(R.string.assistant_reapply)
                } }
            }
            val reapply = main { views(proposalHost).filterIsInstance<MaterialButton>().single {
                it.text.toString() == opened.getString(R.string.assistant_reapply)
            } }
            main {
                assertEquals("Do not duplicate re-apply in the footer", View.GONE, primaryApply.visibility)
                reapply.requestRectangleOnScreen(Rect(0, 0, reapply.width, reapply.height), true)
            }
            await("The reply re-apply action is not reachable") { main { actuallyVisible(reapply) } }
            saveScreenEvidence(profile, "reapply-available")
            proposalNeedsUndo = true
            main { assertTrue(reapply.performClick()) }
            await("Re-apply did not restore the reviewed change") { main {
                data.entries.getValue("rime")[0][0]["alt"] == "C" && undo.isEnabled
            } }
            assertArrayEquals("Re-apply must remain an in-memory draft", bytes, file.readBytes())
            saveScreenEvidence(profile, "after-reapply")
            main { assertTrue(undo.performClick()) }
            await("The re-applied proposal was not one undoable draft operation") {
                main { data.entries.getValue("rime")[0][0]["alt"] == "A" && !undo.isEnabled }
            }
            proposalNeedsUndo = false
        } finally {
            try {
                page?.let { opened ->
                    if (proposalNeedsUndo && !opened.isFinishing && !opened.isDestroyed) {
                        runCatching {
                            main {
                                val undo = field<View>(opened, "undoButton")
                                if (undo.isEnabled) undo.performClick()
                            }
                            instrumentation.waitForIdleSync()
                        }
                    }
                    main { if (!opened.isFinishing && !opened.isDestroyed) opened.finish() }
                    instrumentation.waitForIdleSync()
                }
                if (file.exists()) assertTrue("The test may delete only its unique fixture", file.delete())
            } finally { restoreConnection() }
        }
    }

    @Test fun unappliedLayoutProposalSurvivesExitAndReopensThroughTheOriginalValidatorsWithoutNetwork() {
        check(context.packageName.endsWith(".debug"))
        val profile = "assistant-reopen-" + UUID.randomUUID()
        val file = requireNotNull(UserConfigFiles.textKeyboardLayoutJson(profile))
        val bytes = LayoutDataManager(context).apply {
            entries["rime"] = mutableListOf(mutableListOf(alphabet("a", "A"), alphabet("b", "B")))
        }.exportCurrentJsonCompact().toByteArray(Charsets.UTF_8)
        check(!file.exists())
        check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
        check(file.createNewFile())
        file.writeBytes(bytes)
        val restoreConnection = isolateAssistantConnection()
        var page: TextKeyboardLayoutEditorActivity? = null
        fun open(): TextKeyboardLayoutEditorActivity = instrumentation.startActivitySync(
            Intent(context, TextKeyboardLayoutEditorActivity::class.java)
                .putExtra(TextKeyboardLayoutEditorActivity.EXTRA_INITIAL_PROFILE, profile)
                .putExtra(TextKeyboardLayoutEditorActivity.EXTRA_INITIAL_LAYOUT, "rime")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)) as TextKeyboardLayoutEditorActivity
        try {
            val original = open().also { page = it }
            val originalTabs = main { field<TabLayout>(original, "viewTabs") }
            val originalPreview = main { original.findViewById<NestedScrollView>(R.id.layout_editor_preview_scroll) }
            val overlay = main { views(original.window.decorView).filterIsInstance<KeyboardCanvasOverlay>().single() }
            await("The isolated reopen fixture did not render") { main { overlay.boundsProvider().size == 2 && original.hasWindowFocus() } }
            // Reopening has no selected inspector key; it must still retain the exact source identity.
            tapPreview(originalPreview, overlay, EditorKeyPosition(0, 0))
            await("The reopen source key did not become selected") { main { field<EditorKeyPosition?>(original, "selectedKey") != null } }
            main { originalTabs.getTabAt(2)!!.select() }
            val originalPanel = field<AssistantPanel>(original, "layoutAssistantPanel")
            await("The initial pending-store check did not settle") { main { !field<Boolean>(originalPanel, "busy") } }
            val workspace = field<LayoutAssistantWorkspace>(original, "layoutAssistantWorkspace")
            val snapshot = runBlocking { workspace.capture() }
            val explanation = "### 离线待审示例\n\n" + (1..32).joinToString("\n\n") { index ->
                "说明 $index：此处只修改示例按键的副标签。**普通正文沿用页面底色**，`alt` 等行内代码单独标记。没有调用模型，也没有保存布局文件。"
            }
            val response = buildJsonObject {
                put("message", explanation)
                put("operations", buildJsonArray { add(buildJsonObject {
                    put("type", "update_key"); put("row", 0); put("column", 0)
                    put("set", buildJsonObject { put("alt", "C") })
                }) })
            }
            val proposal = requireNotNull(runBlocking { workspace.propose(response, snapshot) })
            val store = AssistantPendingStore(context, "layout")
            val token = runBlocking { store.begin() }
            assertTrue(runBlocking { store.save(token, AssistantPendingRecord(snapshot.target, snapshot.recoveryFingerprint,
                AssistantConfigStore.load(), response, emptyList(), proposal.summary, proposal.diff)) })
            AssistantHistory(context, "layout").append("Update this isolated example.", explanation)
            showOfflineProposal(originalPanel, snapshot, proposal, token)
            assertArrayEquals(bytes, file.readBytes())
            main { original.finish() }
            await("The original assistant page did not close") { main { original.isDestroyed } }
            assertNotNull(runBlocking { store.read() })

            val reopened = open().also { page = it }
            val tabs = main { field<TabLayout>(reopened, "viewTabs") }
            main { tabs.getTabAt(2)!!.select() }
            val panel = field<AssistantPanel>(reopened, "layoutAssistantPanel")
            val apply = field<MaterialButton>(panel, "apply")
            val preview = main { reopened.findViewById<NestedScrollView>(R.id.layout_editor_preview_scroll) }
            await("Reopening did not restore the validated, applicable proposal") { main { apply.isEnabled && actuallyVisible(apply) } }
            main {
                assertNull(field<EditorKeyPosition?>(reopened, "selectedKey"))
                assertEquals(View.GONE, preview.visibility)
                assertTrue(actuallyVisible(tabs))
                assertDiffColors(field<LinearLayout>(panel, "proposalView"))
            }
            saveScreenEvidence(profile, "restored-pending")
            assertConversationChrome(reopened, panel, tabs, profile)
            val data = field<LayoutDataManager>(reopened, "dataManager")
            assertEquals("A", main { data.entries.getValue("rime")[0][0]["alt"] })
            main { assertTrue(apply.performClick()) }
            await("The restored proposal did not apply as one draft") { main { data.entries.getValue("rime")[0][0]["alt"] == "C" } }
            assertArrayEquals(bytes, file.readBytes())
            assertNull(runBlocking { store.read() })
            val undo = field<MaterialButton>(panel, "undoDraft")
            await("The restored proposal did not offer its single undo") { main { undo.isEnabled } }
            main { assertTrue(undo.performClick()) }
            await("Undo did not restore the isolated source") { main { data.entries.getValue("rime")[0][0]["alt"] == "A" } }
            assertArrayEquals(bytes, file.readBytes())

            // An intentionally incomplete connection stops before any client/network request.
            JsVoiceSettingsStore.setValue("configuration-assistants", "model", "")
            val request = "A local send-state check; no model request is allowed."
            main {
                field<TextInputEditText>(panel, "input").setText(request)
                assertTrue(field<MaterialButton>(panel, "send").performClick())
                assertTrue(field<TextInputEditText>(panel, "input").text.isNullOrEmpty())
                assertTrue(views(field<LinearLayout>(panel, "transcript")).filterIsInstance<TextView>()
                    .any { it.text.toString() == request })
            }
            await("The local configuration guard did not finish") { main { !field<Boolean>(panel, "busy") } }
            assertNull(runBlocking { store.read() })
            saveScreenEvidence(profile, "send-visible")
        } finally {
            try {
                page?.let { opened -> main { if (!opened.isFinishing && !opened.isDestroyed) opened.finish() } }
                instrumentation.waitForIdleSync()
                if (file.exists()) assertTrue("Only the isolated reopen fixture may be deleted", file.delete())
            } finally { restoreConnection() }
        }
    }

    @Test fun rimeConversationCanStopPartwayAcrossAProposalDiff() {
        val restoreConnection = isolateAssistantConnection()
        var page: RimeAssistantActivity? = null
        try {
            val request = "请检查当前配置的标点设置，并说明建议修改哪些项目。"
            val reply = "我会先核对当前配置，再列出建议修改和差异。"
            AssistantHistory(context, "rime").append(request, reply)
            val opened = instrumentation.startActivitySync(Intent(context, RimeAssistantActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)) as RimeAssistantActivity
            page = opened
            await("The Rime assistant did not open") {
                main { opened.hasWindowFocus() && field<AssistantPanel?>(opened, "panel") != null }
            }
            val panel = main { requireNotNull(field<AssistantPanel?>(opened, "panel")) }
            val viewport = opened.findViewById<NestedScrollView>(R.id.assistant_conversation_scroll)
            val header = opened.findViewById<AppBarLayout>(R.id.assistant_app_bar)
            val messages = main { views(panel).filterIsInstance<TextView>() }
            val bubble = messages.single { it.text.toString() == request }
            val answer = messages.single { it.text.toString() == reply }
            await("The saved conversation did not finish layout") { main { bubble.width > 0 && answer.width > 0 } }
            main {
                val bubbleBounds = screenRect(bubble)
                val answerBounds = screenRect(answer)
                assertEquals(answerBounds.right, bubbleBounds.right)
                assertTrue("The user bubble must be inset from the start of the reply", bubbleBounds.left > answerBounds.left)
                viewport.scrollTo(0, viewport.scrollY + bubbleBounds.top - screenRect(viewport).top - viewport.height / 4)
                assertTrue(actuallyVisible(bubble) && actuallyVisible(answer))
            }
            saveScreenEvidence("rime-chat-device-" + UUID.randomUUID(), "outgoing-message")

            val explanation = "Review these settings before applying the changes.\n\n".repeat(12)
            val source = buildString {
                appendLine("--- assistant-scroll.yaml")
                appendLine("+++ assistant-scroll.yaml")
                appendLine("@@ -1,96 +1,96 @@")
                repeat(96) { appendLine("+setting_$it: \"${"wide diff line ".repeat(7)}\"") }
            }.trimEnd()
            showOfflineProposal(panel, AssistantSnapshot("scroll-fixture", "fixture-source", buildJsonObject {}),
                AssistantProposal(explanation, source) { error("The scrolling fixture must not be applied") })
            val diff = main { views(panel).filterIsInstance<TextView>().single { it.text.toString() == source } }
            val horizontal = diff.parent as HorizontalScrollView
            val proposal = field<LinearLayout>(panel, "proposalView")
            val summary = main { proposal.getChildAt(0) }
            await("The proposal did not finish its initial scroll") {
                main { diff.height > viewport.height && viewport.scrollY == proposal.top }
            }
            fun mixedContentPosition(): Int = main {
                val top = screenRect(diff).top - screenRect(viewport).top
                assertTrue("The explanation and diff must both be visible at scrollY=${viewport.scrollY}",
                    top in 1 until viewport.height && actuallyVisible(summary) && actuallyVisible(diff))
                top
            }
            fun visibleDiff(): Rect = main { Rect().also { assertTrue(horizontal.getGlobalVisibleRect(it)) } }
            fun drag(upward: Boolean) {
                val area = main { screenRect(viewport) }
                val x = area.centerX()
                val y = visibleDiff().centerY()
                val distance = main { header.totalScrollRange } + ViewConfiguration.get(context).scaledTouchSlop + area.height() / 10
                swipe(x, y, x, if (upward) y - distance else y + distance)
            }
            main {
                viewport.scrollTo(0, viewport.scrollY + screenRect(diff).top - screenRect(viewport).top - viewport.height / 2)
            }
            val initialPosition = mixedContentPosition()
            val beforeTap = main { viewport.scrollY }
            val touch = visibleDiff()
            shell("input tap ${touch.centerX()} ${touch.centerY()}")
            instrumentation.waitForIdleSync()
            main {
                assertTrue("Tapping the diff must still focus its selectable text", diff.hasFocus())
                assertEquals("Focusing a partly visible diff must preserve the vertical position", beforeTap, viewport.scrollY)
            }

            drag(upward = true)
            await("The conversation drag did not collapse its title") {
                main { header.top == -header.totalScrollRange }
            }
            val upwardPosition = mixedContentPosition()
            assertTrue("The diff did not move up with the drag", upwardPosition < initialPosition)
            drag(upward = false)
            await("The reverse drag did not reveal the title") { main { header.top == 0 } }
            assertTrue("The diff did not move down with the reverse drag", mixedContentPosition() > upwardPosition)

            val wide = visibleDiff()
            val beforeHorizontal = main { viewport.scrollY }
            swipe(wide.right - wide.width() / 4, wide.centerY(), wide.left + wide.width() / 4, wide.centerY())
            await("The long diff line did not scroll horizontally") { main { horizontal.scrollX > 0 } }
            main {
                assertEquals("Horizontal movement must preserve the conversation position", beforeHorizontal, viewport.scrollY)
                horizontal.scrollTo(0, 0)
            }
            shell("input swipe ${wide.centerX()} ${wide.centerY()} ${wide.centerX()} ${wide.centerY()} 800")
            await("A long press did not select diff text for copying") { main { diff.hasSelection() } }
            mixedContentPosition()
        } finally {
            try {
                page?.let { opened ->
                    main { if (!opened.isFinishing && !opened.isDestroyed) opened.finish() }
                    instrumentation.waitForIdleSync()
                }
            } finally { restoreConnection() }
        }
    }

    @Test fun rimeAssistantLoadsCurrentTargetAndConnectionFoldReturnsWithoutNetwork() {
        val intent = Intent(context, RimeAssistantActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
                Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
        var page: RimeAssistantActivity? = null
        val restoreConnection = isolateAssistantConnection()
        try {
            val opened = instrumentation.startActivitySync(intent) as RimeAssistantActivity
            page = opened
            val target = field<com.google.android.material.textview.MaterialTextView>(opened, "targetLabel")
            await("Rime assistant did not finish its read-only current-target load") {
                main { field<AssistantPanel?>(opened, "panel") != null && actuallyVisible(target) }
            }
            val panel = requireNotNull(field<AssistantPanel?>(opened, "panel"))
            val configure = field<MaterialButton>(panel, "configure")
            val configuration = field<LinearLayout>(panel, "configuration")
            val key = field<TextInputEditText>(panel, "key")
            val cancel = field<MaterialButton>(panel, "cancel")

            assertTrue("Rime assistant panel is not displayed", main { actuallyVisible(panel) })
            assertTrue("The current-directory target label is not displayed", main { actuallyVisible(target) })
            main { assertTrue(configure.performClick()) }
            await("Connection fields did not open in the Rime assistant") {
                main { configuration.visibility == View.VISIBLE && configuration.width > 0 && configuration.height > 0 }
            }
            main { configuration.requestRectangleOnScreen(Rect(0, 0, configuration.width, configuration.height), true) }
            await("Connection fields are not actually visible on screen") { main { actuallyVisible(configuration) } }
            main { key.requestRectangleOnScreen(Rect(0, 0, key.width, key.height), true) }
            await("The credential input is not on screen") { main { actuallyVisible(key) } }
            main {
                assertTrue("A saved key must never be read back into the UI", key.text.isNullOrEmpty())
                assertFalse("The idle assistant unexpectedly enabled cancel", cancel.isEnabled)
                assertTrue(configure.performClick())
            }
            await("Connection fields did not fold closed") { main { configuration.visibility == View.GONE } }
            assertComposerWithIme(opened, panel)
            val yamlDiff = """
                --- assistant-demo.yaml
                +++ assistant-demo.yaml
                @@ -1,7 +1,7 @@
                 # 独立显示示例，不写入用户配置
                 assistant_demo:
                   title: "差异示例"
                -  enabled: false
                +  enabled: true
                -  limit: 5 # 示例数量
                +  limit: 9 # 示例数量
                   styles: ["light", "dark"]
                   expression: 'a # b'
            """.trimIndent()
            saveDiffThemeEvidence(yamlDiff, "yaml", "assistant-colors-device-" + UUID.randomUUID())
            main { opened.onBackPressedDispatcher.onBackPressed() }
            await("Back did not close the Rime assistant page") { main { opened.isFinishing || opened.isDestroyed } }
        } finally {
            try {
                page?.let { opened ->
                    main { if (!opened.isFinishing && !opened.isDestroyed) opened.finish() }
                    instrumentation.waitForIdleSync()
                }
            } finally { restoreConnection() }
        }
    }
}
