/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.input.floating.FloatingKeyboardChrome
import org.fcitx.fcitx5.android.input.keyboard.KeyDef
import org.fcitx.fcitx5.android.input.keyboard.KeyView
import org.fcitx.fcitx5.android.ui.main.settings.im.RimeImportActivity
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/** Real window gestures; restores only the preferences it can change and never replaces a profile. */
@SdkSuppress(minSdkVersion = 29)
class FloatingKeyboardDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val chromeField = InputView::class.java.getDeclaredField("floatingChrome").apply { isAccessible = true }

    private fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)
    private fun <T> value(block: () -> T): T {
        val result = AtomicReference<T>()
        main { result.set(block()) }
        return result.get()
    }
    private fun shell(command: String): String = instrumentation.uiAutomation.executeShellCommand(command).use {
        FileInputStream(it.fileDescriptor).bufferedReader().use { reader -> reader.readText().trim() }
    }
    private fun await(message: String, condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 15_000L
        while (SystemClock.uptimeMillis() < end) {
            if (value(condition)) return
            SystemClock.sleep(40L)
        }
        fail(message)
    }
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }
    private fun input(): InputView? = WindowInspector.getGlobalWindowViews().asSequence()
        .flatMap(::descendants).filterIsInstance<InputView>()
        .firstOrNull { it.isShown && it.service.isInputViewShown }
    private fun chrome(): FloatingKeyboardChrome = chromeField.get(checkNotNull(input())) as FloatingKeyboardChrome
    private fun bounds(view: View): Rect {
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        return Rect(location[0], location[1], location[0] + view.width, location[1] + view.height)
    }
    private fun card() = value { bounds(checkNotNull(input()).keyboardView) }
    private fun assertCornersAligned() = main {
        val current = checkNotNull(input())
        val frame = chrome().frame
        val target = frame.javaClass.getDeclaredField("target").apply { isAccessible = true }.get(frame) as Rect
        val actual = Rect(target)
        val location = IntArray(2)
        frame.getLocationOnScreen(location)
        actual.offset(location[0], location[1])
        assertEquals("Corner drawing and touch targets must follow the laid-out card without another touch",
            bounds(current.keyboardView), actual)
        assertFalse("Visible brackets must have redrawn their current geometry",
            frame.javaClass.getDeclaredField("pathDirty").apply { isAccessible = true }.getBoolean(frame))
    }
    private fun stable() {
        instrumentation.waitForIdleSync()
        SystemClock.sleep(180L)
    }
    private fun event(action: Int, x: Float, y: Float, down: Long) {
        val motion = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        try { assertTrue("Touch injection must reach the window", instrumentation.uiAutomation.injectInputEvent(motion, true)) }
        finally { motion.recycle() }
    }
    private fun tap(x: Float, y: Float) {
        val down = SystemClock.uptimeMillis()
        event(MotionEvent.ACTION_DOWN, x, y, down)
        SystemClock.sleep(35L)
        event(MotionEvent.ACTION_UP, x, y, down)
    }
    private fun tap(view: () -> View) {
        val rect = value { bounds(view()) }
        tap(rect.exactCenterX(), rect.exactCenterY())
    }
    private fun drag(x: Float, y: Float, dx: Int, dy: Int, cancel: Boolean = false) {
        val down = SystemClock.uptimeMillis()
        event(MotionEvent.ACTION_DOWN, x, y, down)
        for (step in 1..12) {
            SystemClock.sleep(24L)
            event(MotionEvent.ACTION_MOVE, x + dx * step / 12f, y + dy * step / 12f, down)
        }
        event(if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, x + dx, y + dy, down)
        stable()
    }
    private fun dragGrip(dx: Int, dy: Int, cancel: Boolean = false) {
        val grip = value { bounds(chrome().dragHandle) }
        drag(grip.exactCenterX(), grip.exactCenterY(), dx, dy, cancel)
    }
    private fun systemBack(cancel: Boolean) {
        val screen = value { checkNotNull(input()).resources.displayMetrics }
        val y = screen.heightPixels * .45f
        val distance = screen.widthPixels * .4f
        val down = SystemClock.uptimeMillis()
        event(MotionEvent.ACTION_DOWN, 1f, y, down)
        for (step in 1..12) {
            SystemClock.sleep(25L)
            event(MotionEvent.ACTION_MOVE, 1f + distance * step / 12, y, down)
        }
        if (cancel) for (step in 11 downTo 0) {
            SystemClock.sleep(25L)
            event(MotionEvent.ACTION_MOVE, 1f + distance * step / 12, y, down)
        }
        event(MotionEvent.ACTION_UP, if (cancel) 1f else distance + 1f, y, down)
        stable()
    }
    private fun screenshot(name: String) {
        val destination = File(context.getExternalFilesDir(null), "floating-keyboard-device/$name.png")
        check(destination.parentFile!!.isDirectory || destination.parentFile!!.mkdirs())
        val image = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        destination.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        image.recycle()
    }
    private fun record(message: String) = Log.i("FloatingKeyboardDevice", message)
    private fun near(expected: Int, actual: Int) = assertTrue("Expected $expected, got $actual", abs(expected - actual) <= 2)
    private fun trackedKey(key: String): Boolean = key.startsWith("floating_keyboard_") ||
        key.startsWith("one_hand_") || key in setOf("floating_mode_enabled", "auto_floating_landscape", "auto_hide_floating_move_handle")
    private fun restorePreferences(prefs: SharedPreferences, saved: Map<String, *>) {
        val editor = prefs.edit()
        prefs.all.keys.filter(::trackedKey).forEach(editor::remove)
        saved.forEach { (key, item) -> when (item) {
            is Boolean -> editor.putBoolean(key, item)
            is Float -> editor.putFloat(key, item)
            is Int -> editor.putInt(key, item)
            is Long -> editor.putLong(key, item)
            is String -> editor.putString(key, item)
            else -> error("Unexpected floating preference type: $key")
        } }
        assertTrue("Restoring floating preferences must persist", editor.commit())
        assertEquals(saved, prefs.all.filterKeys(::trackedKey))
    }
    private fun restoreRotation(key: String, saved: String) {
        if (saved == "null") shell("settings delete system $key") else shell("settings put system $key $saved")
        assertEquals(saved, shell("settings get system $key"))
    }

    @Test fun realWindowGesturesAndRotationPreserveUserSettings() {
        val prefs = AppPrefs.getInstance().internal
        val storage = prefs.floatingModeEnabled.sharedPreferences
        val saved = value { storage.all.filterKeys(::trackedKey) }
        val autoRotation = shell("settings get system accelerometer_rotation")
        val userRotation = shell("settings get system user_rotation")
        val originalIme = shell("settings get secure default_input_method")
        assertTrue("Select this app's IME before running", originalIme.startsWith(context.packageName + "/"))
        var activity: RimeImportActivity? = null
        var imeService: FcitxInputMethodService? = null
        var failure: Throwable? = null
        try {
            // Instrumentation restarts the target process; reset the system's stale IME binding.
            assertTrue(Regex("[A-Za-z0-9_./]+/[A-Za-z0-9_.$]+").matches(originalIme))
            shell("ime set $originalIme")
            shell("settings put system accelerometer_rotation 0")
            shell("settings put system user_rotation 0")
            main {
                prefs.floatingModeEnabled.setValue(false)
                prefs.oneHandModeEnabled.setValue(false)
                prefs.autoFloatingLandscape.setValue(false)
                prefs.autoHideFloatingMoveHandle.setValue(false)
            }
            activity = instrumentation.startActivitySync(Intent(context, RimeImportActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as RimeImportActivity
            val host = checkNotNull(activity)
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            var outsideTaps = 0
            lateinit var outside: Button
            lateinit var editor: EditText
            fun bindEditor(currentHost: RimeImportActivity) {
                main {
                    val root = FrameLayout(currentHost)
                    editor = EditText(currentHost).apply {
                        id = R.id.direct_rime_test_editor
                        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                        imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
                        isSaveEnabled = false
                    }
                    outside = Button(currentHost).apply { text = "Floating window touch target"; setOnClickListener { outsideTaps++ } }
                    root.addView(editor, FrameLayout.LayoutParams(-1, 160, Gravity.TOP))
                    root.addView(outside, FrameLayout.LayoutParams(-1, 160, Gravity.TOP).apply { topMargin = 220 })
                    currentHost.setContentView(root)
                    editor.requestFocus()
                }
                await("Disposable editor should be attached and focused") {
                    editor.hasWindowFocus() && editor.hasFocus() && editor.width > 0 && imm.isActive(editor)
                }
                main { imm.showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT) }
                await("The real editor should bind the docked IME") { input() != null && editor.hasFocus() }
                main { imeService = checkNotNull(input()).service }
            }
            bindEditor(host)
            main { checkNotNull(input()).toggleFloatingMode() }
            await("Floating footer should be laid out") { input()?.isFloating == true && chrome().footer.height > 0 }
            stable()
            val start = card()
            screenshot("01-portrait")
            dragGrip(70, -160)
            val moved = card()
            near(start.left + 70, moved.left); near(start.top - 160, moved.top)
            assertEquals(start.width(), moved.width()); assertEquals(start.height(), moved.height())
            record("grip_move preserves_size=true before=$start after=$moved")
            tap { outside }
            assertEquals("Outside touch should reach the host", 1, value { outsideTaps })

            // Use the permanent 10 dp inner corner strip after the visual brackets fade.
            for (corner in 0..3) {
                val before = card()
                val left = corner == 0 || corner == 2
                val top = corner < 2
                drag(if (left) before.left + 8f else before.right - 8f,
                    if (top) before.top + 8f else before.bottom - 8f,
                    if (left) 30 else -30, if (top) 35 else -35)
                val after = card()
                near(before.width() - 30, after.width()); near(before.height() - 35, after.height())
                near(if (left) before.right else before.left, if (left) after.right else after.left)
                near(if (top) before.bottom else before.top, if (top) after.bottom else after.top)
                record("corner=$corner opposite_fixed=true before=$before after=$after")
            }
            screenshot("02-four-corners")
            SystemClock.sleep(2_000L)
            assertEquals(0f, value { chrome().frame.alpha })
            tap { chrome().resetButton }
            stable()
            val reset = card()
            near((value { context.resources.displayMetrics.widthPixels } * .8f).toInt(), reset.width())
            screenshot("02a-portrait-reset")
            assertCornersAligned()
            record("reset_current_orientation=true bounds=$reset")

            main { prefs.autoHideFloatingMoveHandle.setValue(true) }
            await("Footer controls should auto-hide") { !chrome().controlsVisible }
            val hidden = card()
            dragGrip(-50, -60)
            assertEquals("First hidden gesture must only reveal", hidden, card())
            assertTrue(value { chrome().controlsVisible })
            record("hidden_footer_first_gesture reveal_only=true")
            main { prefs.autoHideFloatingMoveHandle.setValue(false) }
            stable()
            val cancelled = card()
            dragGrip(-30, -30, cancel = true)
            assertTrue("Cancelled move must release the window gesture", card().left < cancelled.left)
            tap { outside }
            assertEquals(2, value { outsideTaps })

            // Exercise actual key dispatch after moving, then cancel a held press without input.
            val key = value { descendants(checkNotNull(input()).keyboardView).filterIsInstance<KeyView>()
                .first { it.isShown && (it.def as? KeyDef.Appearance.ToolbarText)?.displayText == "1" } }
            tap { key }
            await("The translated keyboard must commit to the real editor") { editor.text.toString() == "1" }
            main { editor.text.clear() }
            record("translated_keyboard_commits=true password_editor_no_learning=true")
            val keyBounds = value { bounds(key) }
            val down = SystemClock.uptimeMillis()
            event(MotionEvent.ACTION_DOWN, keyBounds.exactCenterX(), keyBounds.exactCenterY(), down)
            SystemClock.sleep(90L)
            screenshot("03-translated-key-preview")
            event(MotionEvent.ACTION_CANCEL, keyBounds.exactCenterX(), keyBounds.exactCenterY(), down)
            assertEquals("Cancelled preview must not type into the disposable editor", "", value { editor.text.toString() })

            val grip = value { bounds(chrome().dragHandle) }
            tap(grip.exactCenterX(), grip.exactCenterY())
            SystemClock.sleep(70L)
            tap(grip.exactCenterX(), grip.exactCenterY())
            await("Double-tap should dock") { input()?.isFloating == false }
            record("double_tap_docks=true")
            main { checkNotNull(input()).toggleOneHandMode() }
            assertTrue(value { checkNotNull(input()).isOneHanded })
            main { checkNotNull(input()).toggleFloatingMode() }
            assertFalse(value { checkNotNull(input()).isOneHanded })
            main { checkNotNull(input()).toggleFloatingMode() }
            stable()

            // Rotate the actual application/window; automatic floating must not persist the manual flag.
            main { prefs.autoFloatingLandscape.setValue(true) }
            main {
                storage.edit().remove("floating_keyboard_width_landscape_ratio")
                    .remove("floating_keyboard_height_landscape_ratio")
                    .remove("floating_keyboard_width_ratio").remove("floating_keyboard_height_ratio")
                    .remove("floating_keyboard_width").remove("floating_keyboard_height").commit()
            }
            shell("settings put system user_rotation 1")
            fun bindRotatedEditor(orientation: Int) {
                await("The rotated application should resume") {
                    val current = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<RimeImportActivity>().firstOrNull()
                    if (current != null && current.resources.configuration.orientation == orientation && current.hasWindowFocus()) {
                        activity = current
                        true
                    } else false
                }
                bindEditor(checkNotNull(activity))
            }
            bindRotatedEditor(Configuration.ORIENTATION_LANDSCAPE)
            await("Landscape should auto-float") {
                input()?.resources?.configuration?.orientation == Configuration.ORIENTATION_LANDSCAPE && input()?.isFloating == true
            }
            stable()
            assertFalse(value { prefs.floatingModeEnabled.getValue() })
            val landscape = card()
            assertTrue("Landscape footer should fit the window", landscape.bottom <= value { context.resources.displayMetrics.heightPixels })
            screenshot("04-landscape-auto")
            near((value { checkNotNull(input()).resources.displayMetrics.let { minOf(it.widthPixels, it.heightPixels) } } * .8f).toInt(),
                landscape.width())
            dragGrip(-45, 25)
            assertEquals(landscape.width(), card().width())
            assertEquals(landscape.height(), card().height())
            val beforeLandscapeResize = card()
            drag(beforeLandscapeResize.left + 8f, beforeLandscapeResize.top + 8f, 35, 35)
            assertTrue(card().width() < landscape.width())
            SystemClock.sleep(2_000L)
            assertEquals(0f, value { chrome().frame.alpha })
            tap { chrome().resetButton }
            stable()
            screenshot("05-landscape-reset")
            near(landscape.width(), card().width())
            near(landscape.height(), card().height())
            assertCornersAligned()
            record("landscape_reset_compact=true corners_aligned=true bounds=${card()}")
            shell("settings put system user_rotation 0")
            bindRotatedEditor(Configuration.ORIENTATION_PORTRAIT)
            await("Portrait should return to docked mode") {
                input()?.resources?.configuration?.orientation == Configuration.ORIENTATION_PORTRAIT && input()?.isFloating == false
            }
            assertFalse(value { prefs.floatingModeEnabled.getValue() })
            record("automatic_landscape_float portrait_restore=true manual_preference=false")

            assertEquals("System back checks require gestural navigation", "2", shell("settings get secure navigation_mode"))
            assertNotEquals("System back checks require animations", "0.0", shell("settings get global animator_duration_scale"))
            main { checkNotNull(input()).toggleFloatingMode() }
            stable()
            val beforeBack = card()
            systemBack(cancel = true)
            assertEquals("Cancelled system back keeps the floating keyboard", beforeBack, card())
            systemBack(cancel = false)
            await("Completed system back hides the IME") { input() == null }
            main { imm.showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT) }
            await("Floating controls should recover after showing the IME again") {
                input()?.isFloating == true && chrome().footer.isShown
            }
            record("system_back_cancel_and_complete=true floating_reopen=true")
        } catch (error: Throwable) {
            failure = error
            runCatching { screenshot("99-failure") }.onFailure(error::addSuppressed)
            throw error
        } finally {
            val restoreFailures = mutableListOf<Throwable>()
            fun restore(action: () -> Unit) { try { action() } catch (error: Throwable) { restoreFailures += error } }
            restore { main { activity?.finish() }; stable() }
            restore { restoreRotation("user_rotation", userRotation) }
            restore { restoreRotation("accelerometer_rotation", autoRotation) }
            restore { main { restorePreferences(storage, saved) } }
            restore { main {
                // Internal mode preferences are read at InputView creation. Restore the
                // retained, hidden IME too so its next show cannot retain a fixture mode.
                imeService?.onCreateInputView()
                assertEquals(saved, storage.all.filterKeys(::trackedKey))
            } }
            restore { assertEquals(originalIme, shell("settings get secure default_input_method")) }
            if (restoreFailures.isNotEmpty()) {
                val error = AssertionError("Floating device fixture could not fully restore settings")
                restoreFailures.forEach(error::addSuppressed)
                if (failure != null) failure.addSuppressed(error) else throw error
            }
            record("restoration prefs=${restoreFailures.isEmpty()} profile_unchanged=true clipboard_untouched=true")
        }
    }
}
