/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.keyboard

import android.inputmethodservice.InputMethodService
import android.os.Looper
import android.text.InputType
import android.util.LruCache
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.activity.ComponentActivity
import androidx.core.view.allViews
import java.io.File
import java.lang.reflect.Proxy
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.core.FcitxAPI
import org.fcitx.fcitx5.android.core.FcitxEvent
import org.fcitx.fcitx5.android.core.FcitxKeyMapping
import org.fcitx.fcitx5.android.core.InputKeyGate
import org.fcitx.fcitx5.android.core.InputMethodEntry
import org.fcitx.fcitx5.android.core.KeyStates
import org.fcitx.fcitx5.android.core.KeySym
import org.fcitx.fcitx5.android.core.editorUnicode
import org.fcitx.fcitx5.android.daemon.FcitxConnection
import org.fcitx.fcitx5.android.data.prefs.SplitKeyboardStateManager
import org.fcitx.fcitx5.android.data.theme.ThemePreset
import org.fcitx.fcitx5.android.input.EditorSessionTracker
import org.fcitx.fcitx5.android.input.FcitxInputMethodService
import org.fcitx.fcitx5.android.input.cursor.CursorTracker
import org.fcitx.fcitx5.android.testing.FcitxDaemonTestDelegate
import org.fcitx.fcitx5.android.testing.FcitxDaemonTestShadow
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** Exercises text and numeric macro taps through the service queue and editor fallback. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FcitxApplication::class,
    shadows = [EditorApplicationShadow::class, NumericMacroConnectionShadow::class, FcitxDaemonTestShadow::class])
class NumericMacroDeliveryTest {
    private fun fixture(relative: String): File {
        val fallback = relative.replaceFirst("src/main/assets", "src/test/resources")
        return listOf(File(relative), File("app/$relative"), File(fallback), File("app/$fallback"))
            .first { it.isFile }
    }

    private class TextOnlyConnection : BaseInputConnection(View(RuntimeEnvironment.getApplication()), false) {
        val text = StringBuilder()
        val events = mutableListOf<KeyEvent>()
        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            this.text.append(text)
            return true
        }
        override fun sendKeyEvent(event: KeyEvent): Boolean {
            events += event // Some custom editors acknowledge a key without inserting a character.
            return true
        }
    }

    private fun sandyDigitLayout(): JsonObject {
        val sandy = Json.parseToJsonElement(fixture(
            "src/main/assets/bundled/keyboard_layouts/TextKeyboardLayout.Sandy-数字行26+万象九键.json"
        ).readText()).jsonObject
        return JsonObject(mapOf("default" to sandy.getValue("数字").jsonObject.getValue("default")))
    }

    private fun letterLayout(label: String = "A", displayText: String = label): JsonObject {
        val tap = """{"macro":[{"type":"tap","keys":[{"fcitx":"A"}]}]}"""
        return Json.parseToJsonElement("""
            {"default":[[{"type":"MacroKey","label":"$label","displayText":"$displayText",
                "tap":$tap}]]}
        """).jsonObject
    }

    private fun withKeyboard(
        inputType: Int,
        layout: JsonObject = sandyDigitLayout(),
        onAction: (KeyAction) -> Unit = {},
        block: (TextKeyboard, FcitxInputMethodService, TextOnlyConnection, MutableList<FcitxEvent.KeyEvent>) -> Unit,
    ) {
        TextKeyboard.withPreviewLayout(layout) {
            val gate = InputKeyGate().apply { running(); prepare(1, true); resolve(1, true) }
            FcitxDaemonTestShadow.install(object : FcitxDaemonTestDelegate {
                override fun getCurrentInputSession() = 1L
                override fun requireInputSession() = false
                override fun captureInputKey() = gate.capture()
                override fun canDeliverInputKey(ticket: InputKeyGate.Ticket) = gate.canDeliver(ticket)
                override fun releaseInputKey(ticket: InputKeyGate.Ticket) = gate.release(ticket)
            })
            val events = mutableListOf<FcitxEvent.KeyEvent>()
            val api = Proxy.newProxyInstance(FcitxAPI::class.java.classLoader, arrayOf(FcitxAPI::class.java)) { _, method, args ->
                check(method.name.startsWith("sendKey")) { "Unexpected engine call ${method.name}" }
                val sym = KeySym(when (val key = args!![0]) {
                    is Int -> key
                    is String -> key.single().code
                    else -> error("Unexpected keysym $key")
                })
                events += FcitxEvent.KeyEvent(FcitxEvent.KeyEvent.Data(
                    sym, KeyStates((args[1] as Int).toUInt()), sym.editorUnicode, args[3] as Boolean, args[4] as Int
                ))
                Unit
            } as FcitxAPI
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val connection = object : FcitxConnection {
                override val interactiveDispatcher = null
                override val lifecycleScope = scope
                override fun <T> runImmediately(block: org.fcitx.fcitx5.android.core.FcitxImmediateState.() -> T): T = runBlocking { block(api) }
                override suspend fun <T> runOnReady(block: suspend FcitxAPI.() -> T): T = block(api)
                override fun runIfReady(block: suspend FcitxAPI.() -> Unit) = Unit
            }
            SplitKeyboardStateManager.init(RuntimeEnvironment.getApplication())
            val service = Robolectric.buildService(FcitxInputMethodService::class.java).get()
            ReflectionHelpers.setField(service, "fcitx", connection)
            ReflectionHelpers.getField<CursorTracker>(service, "selection").resetTo(-1, -1)
            service.editorSession.start(EditorSessionTracker.Editor("com.taobao.taobao", 1, inputType, 0), false)
            NumericMacroConnectionShadow.editor = EditorInfo().apply { this.inputType = inputType }
            val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
            val entry = InputMethodEntry("numeric-test")
            val keyboard = TextKeyboard(service, ThemePreset.PixelLight, entry, isPreview = true)
            val editor = TextOnlyConnection()
            try {
                keyboard.onInputMethodUpdate(entry)
                activity.get().setContentView(keyboard)
                keyboard.onAttach()
                keyboard.keyActionListener = KeyActionListener { action, _ ->
                    onAction(action)
                    if (action is KeyAction.FcitxKeyAction) service.postFcitxKeyJob {
                        sendKey(action.act, action.states.states, action.code, action.up)
                    }
                }
                block(keyboard, service, editor, events)
            } finally {
                service.macroInput.cancelAll()
                keyboard.onDetach()
                activity.get().finish()
                activity.pause().stop().destroy()
                service.editorSession.end()
                NumericMacroConnectionShadow.editor = null
                NumericMacroConnectionShadow.connection = null
                scope.cancel()
                FcitxDaemonTestShadow.reset()
            }
        }
    }

    private fun key(keyboard: TextKeyboard, label: Char): TextKeyView =
        keyboard.allViews.filterIsInstance<TextKeyView>()
            .first { it.mainText.text.toString().equals(label.toString(), ignoreCase = true) }

    private fun click(keyboard: TextKeyboard, label: Char) {
        assertTrue(key(keyboard, label).performClick())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(150))
    }

    private fun runAction(
        keyboard: TextKeyboard,
        action: KeyAction,
        source: KeyActionListener.Source = KeyActionListener.Source.Keyboard,
    ) {
        ReflectionHelpers.callInstanceMethod<Unit>(keyboard, "onAction",
            ClassParameter.from(KeyAction::class.java, action),
            ClassParameter.from(KeyActionListener.Source::class.java, source))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
    }

    private fun runQueuedKeys(service: FcitxInputMethodService, count: Int) = runBlocking {
        val jobs = ReflectionHelpers.getField<Channel<Job>>(service, "jobs")
        repeat(count) {
            val job = withTimeout(5_000) { jobs.receive() }
            job.start()
            withTimeout(5_000) { job.join() }
            assertFalse(job.isCancelled)
        }
        assertTrue(jobs.tryReceive().isFailure)
    }

    private fun deliver(service: FcitxInputMethodService, events: List<FcitxEvent.KeyEvent>) {
        events.forEach { event ->
            ReflectionHelpers.callInstanceMethod<Unit>(service, "handleFcitxEvent",
                ClassParameter.from(FcitxEvent::class.java, event))
        }
    }

    @Test fun sandyPhoneDigitsCommitOnceThroughTheVirtualEditorPath() {
        withKeyboard(InputType.TYPE_CLASS_PHONE) { keyboard, service, editor, events ->
            val digits = "1234567890"
            digits.forEach { click(keyboard, it) }
            runQueuedKeys(service, 20)
            val keypadSymbols = digits.flatMap { digit ->
                val sym = FcitxKeyMapping.FcitxKey_KP_0 + digit.digitToInt()
                listOf(sym, sym)
            }
            assertEquals(keypadSymbols, events.map { it.data.sym.sym })
            assertEquals(List(20) { index -> index % 2 == 1 }, events.map { it.data.up })
            assertTrue(events.all { it.data.states.virtual })
            assertTrue(ReflectionHelpers.getField<LruCache<Int, KeyEvent>>(service, "cachedKeyEvents").snapshot().isEmpty())
            NumericMacroConnectionShadow.connection = editor
            deliver(service, events)
            assertEquals(digits, editor.text.toString())
            assertTrue(editor.events.isEmpty())
        }
    }

    @Test fun sandyNumberEditorAlsoUsesTheVirtualDigitPath() {
        withKeyboard(InputType.TYPE_CLASS_NUMBER) { keyboard, service, editor, events ->
            click(keyboard, '9')
            runQueuedKeys(service, 2)
            assertTrue(events.all { it.data.states.virtual })
            NumericMacroConnectionShadow.connection = editor
            deliver(service, events)
            assertEquals("9", editor.text.toString())
            assertTrue(editor.events.isEmpty())
        }
    }

    @Test fun explicitDownAndUpMacroInANumberEditorKeepPhysicalKeyEvents() {
        withKeyboard(InputType.TYPE_CLASS_NUMBER) { keyboard, service, editor, events ->
            val key = KeyRef.Fcitx("KP_1")
            val macro = MacroAction(listOf(MacroStep.Down(listOf(key)), MacroStep.Up(listOf(key))))
            runAction(keyboard, macro)
            runQueuedKeys(service, 2)
            assertTrue(events.none { it.data.states.virtual })
            NumericMacroConnectionShadow.connection = editor
            deliver(service, events)
            assertEquals(listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), editor.events.map { it.action })
            assertTrue(editor.text.isEmpty())
        }
    }

    @Test fun keypadShortcutWithAnAndroidModifierKeepsPhysicalKeyEvents() {
        withKeyboard(InputType.TYPE_CLASS_NUMBER) { keyboard, service, editor, events ->
            val modifier = KeyRef.Android(KeyEvent.KEYCODE_CTRL_LEFT)
            val macro = MacroAction(listOf(MacroStep.Shortcut(listOf(modifier), KeyRef.Fcitx("KP_1"))))
            NumericMacroConnectionShadow.connection = editor
            runAction(keyboard, macro)
            runQueuedKeys(service, 2)
            assertTrue(events.none { it.data.states.virtual })
            deliver(service, events)
            val keypadEvents = editor.events.filter { it.keyCode == KeyEvent.KEYCODE_NUMPAD_1 }
            assertEquals(listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), keypadEvents.map { it.action })
            assertTrue(editor.text.isEmpty())
        }
    }

    @Test fun ordinaryEditorsAndModifiedNumpadTapsKeepPhysicalKeyEvents() {
        withKeyboard(InputType.TYPE_CLASS_TEXT) { keyboard, service, editor, events ->
            click(keyboard, '1')
            runQueuedKeys(service, 2)
            assertTrue(events.none { it.data.states.virtual })
            NumericMacroConnectionShadow.connection = editor
            deliver(service, events)
            assertEquals(listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), editor.events.map { it.action })
            assertEquals(listOf(KeyEvent.KEYCODE_NUMPAD_1, KeyEvent.KEYCODE_NUMPAD_1), editor.events.map { it.keyCode })
            assertTrue(editor.text.isEmpty())
        }
        withKeyboard(InputType.TYPE_CLASS_NUMBER) { keyboard, service, editor, events ->
            ReflectionHelpers.setField(service, "simulatedCtrlPressedCount", 1)
            click(keyboard, '1')
            runQueuedKeys(service, 2)
            assertTrue(events.none { it.data.states.virtual })
            NumericMacroConnectionShadow.connection = editor
            deliver(service, events)
            assertEquals(2, editor.events.size)
            assertTrue(editor.events.all { it.isCtrlPressed })
            assertTrue(editor.text.isEmpty())
        }
    }

    @Test fun labelledLetterTapCommitsOnceThroughTheAlphabetPath() {
        val actions = mutableListOf<KeyAction>()
        withKeyboard(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE, letterLayout(), actions::add) {
                keyboard, service, editor, events ->
            NumericMacroConnectionShadow.connection = editor
            click(keyboard, 'A')
            runQueuedKeys(service, 1)
            assertEquals(listOf(KeyAction.FcitxKeyAction("a")), actions)
            val event = events.single().data
            assertEquals('a'.code, event.sym.sym)
            assertTrue(event.states.virtual)
            assertFalse(event.up)
            deliver(service, events)
            assertEquals("a", editor.text.toString())
            assertTrue(editor.events.isEmpty())
        }
    }

    @Test fun conflictingLabelsAndPopupMacrosKeepPhysicalKeyEvents() {
        withKeyboard(InputType.TYPE_CLASS_TEXT, letterLayout(displayText = "G")) { keyboard, service, editor, events ->
            NumericMacroConnectionShadow.connection = editor
            click(keyboard, 'G')
            runQueuedKeys(service, 2)
            assertPhysicalTap(events, 'a')
        }
        withKeyboard(InputType.TYPE_CLASS_TEXT, letterLayout()) { keyboard, service, editor, events ->
            NumericMacroConnectionShadow.connection = editor
            val macro = MacroAction(listOf(MacroStep.Tap(listOf(KeyRef.Fcitx("a")))))
            runAction(keyboard, macro, KeyActionListener.Source.Popup)
            runQueuedKeys(service, 2)
            assertPhysicalTap(events, 'a')
        }
    }

    @Test fun letterTapsInSpecializedEditorsKeepPhysicalKeyEvents() {
        val editorTypes = listOf(InputType.TYPE_CLASS_NUMBER,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        editorTypes.forEach { inputType ->
            withKeyboard(inputType, letterLayout()) { keyboard, service, editor, events ->
                NumericMacroConnectionShadow.connection = editor
                click(keyboard, 'A')
                runQueuedKeys(service, 2)
                assertPhysicalTap(events, 'a')
            }
        }
    }

    @Test fun heldKeysStayPhysicalAndOneShotShiftAppliesToBothLetterEvents() {
        withKeyboard(InputType.TYPE_CLASS_TEXT, letterLayout()) { keyboard, service, editor, events ->
            NumericMacroConnectionShadow.connection = editor
            val held = KeyRef.Fcitx("b")
            runAction(keyboard, MacroAction(listOf(MacroStep.Down(listOf(held)))))
            click(keyboard, 'A')
            runAction(keyboard, MacroAction(listOf(MacroStep.Up(listOf(held)))))
            runQueuedKeys(service, 4)
            assertEquals(listOf('b', 'a', 'a', 'b').map(Char::code), events.map { it.data.sym.sym })
            assertEquals(listOf(false, false, true, true), events.map { it.data.up })
            assertTrue(events.none { it.data.states.virtual })

            events.clear()
            runAction(keyboard, KeyAction.CapsAction(lock = false))
            click(keyboard, 'A')
            runQueuedKeys(service, 2)
            assertEquals(listOf('A'.code, 'A'.code), events.map { it.data.sym.sym })
            assertEquals(listOf(false, true), events.map { it.data.up })
            assertTrue(events.all { it.data.states.virtual && it.data.states.shift })
            deliver(service, events)
            assertEquals("A", editor.text.toString())

            events.clear()
            click(keyboard, 'A')
            runQueuedKeys(service, 1)
            assertTrue(events.single().data.states.virtual)
        }
    }

    @Test fun ctrlLetterShortcutWithCapsLockKeepsPhysicalModifierAndEditorDelivery() {
        withKeyboard(InputType.TYPE_CLASS_TEXT, letterLayout()) { keyboard, service, editor, events ->
            NumericMacroConnectionShadow.connection = editor
            ReflectionHelpers.setField(service, "simulatedCapsLockOn", true)
            val shortcut = MacroStep.Shortcut(listOf(KeyRef.Fcitx("Ctrl_L")), KeyRef.Fcitx("a"))
            runAction(keyboard, MacroAction(listOf(shortcut)))
            runQueuedKeys(service, 4)
            assertEquals(listOf(FcitxKeyMapping.FcitxKey_Control_L, 'a'.code, 'a'.code, FcitxKeyMapping.FcitxKey_Control_L),
                events.map { it.data.sym.sym })
            assertTrue(events.none { it.data.states.virtual })
            deliver(service, events)
            val letters = editor.events.filter { it.keyCode == KeyEvent.KEYCODE_A }
            assertEquals(listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), letters.map { it.action })
            assertTrue(letters.all { it.isCtrlPressed })
            assertTrue(editor.text.isEmpty())
        }
    }

    private fun assertPhysicalTap(events: List<FcitxEvent.KeyEvent>, char: Char) {
        assertEquals(listOf(char.code, char.code), events.map { it.data.sym.sym })
        assertEquals(listOf(false, true), events.map { it.data.up })
        assertTrue(events.none { it.data.states.virtual })
    }
}

@Implements(InputMethodService::class)
class NumericMacroConnectionShadow {
    companion object {
        var editor: EditorInfo? = null
        var connection: InputConnection? = null
    }
    @Implementation fun getCurrentInputEditorInfo(): EditorInfo? = editor
    @Implementation fun getCurrentInputConnection(): InputConnection? = connection
}
