/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.keyboard

import android.os.Looper
import java.lang.reflect.Array
import java.lang.reflect.Proxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.core.Action
import org.fcitx.fcitx5.android.core.FcitxAPI
import org.fcitx.fcitx5.android.core.FcitxEvent
import org.fcitx.fcitx5.android.core.FormattedText
import org.fcitx.fcitx5.android.core.InputMethodEntry
import org.fcitx.fcitx5.android.daemon.FcitxConnection
import org.fcitx.fcitx5.android.data.prefs.SplitKeyboardStateManager
import org.fcitx.fcitx5.android.data.theme.ThemePreset
import org.fcitx.fcitx5.android.input.FcitxInputMethodService
import org.fcitx.fcitx5.android.input.InputView
import org.fcitx.fcitx5.android.input.bar.KawaiiBarComponent
import org.fcitx.fcitx5.android.input.broadcast.PreeditEmptyStateComponent
import org.fcitx.fcitx5.android.input.wm.InputWindowManager
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class KeyboardWindowLayoutNotificationTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val entry = InputMethodEntry("rime")
    private val panel = FcitxEvent.InputPanelEvent.Data()
    private val eventFlow = MutableSharedFlow<FcitxEvent<*>>()
    private var nextImmediateRead = 0
    private var activeImmediateRead = -1
    private val immediateReadProperties = mutableMapOf<Int, MutableSet<String>>()
    private val api = Proxy.newProxyInstance(
        FcitxAPI::class.java.classLoader,
        arrayOf(FcitxAPI::class.java)
    ) { _, method, args ->
        activeImmediateRead.takeIf { it >= 0 }?.let { read ->
            immediateReadProperties.getOrPut(read) { mutableSetOf() } += method.name
        }
        when (method.name) {
            "getEventFlow" -> eventFlow
            "getInputMethodEntryCached" -> entry
            "getStatusAreaActionsCached" -> emptyArray<Action>()
            "getClientPreeditCached" -> FormattedText.Empty
            "getInputPanelCached" -> panel
            "isReady", "getAcceptsInput" -> true
            "getInputSession" -> 1L
            "translate" -> args?.firstOrNull() as? String ?: ""
            else -> defaultValue(method.returnType)
        }
    } as FcitxAPI
    private val connection = object : FcitxConnection {
        override val interactiveDispatcher = Dispatchers.Unconfined
        override val lifecycleScope = scope
        override fun <T> runImmediately(block: org.fcitx.fcitx5.android.core.FcitxImmediateState.() -> T): T {
            val read = nextImmediateRead++
            activeImmediateRead = read
            return try {
                runBlocking { block(api) }
            } finally {
                activeImmediateRead = -1
            }
        }
        override suspend fun <T> runOnReady(block: suspend FcitxAPI.() -> T): T = block(api)
        override fun runIfReady(block: suspend FcitxAPI.() -> Unit) = Unit
    }

    private var inputView: InputView? = null

    @After
    fun tearDown() {
        try {
            inputView?.let {
                ReflectionHelpers.callInstanceMethod<Unit>(it, "onDetachedFromWindow")
            }
        } finally {
            inputView = null
            scope.cancel()
        }
    }

    private fun createInputView(): InputView {
        SplitKeyboardStateManager.init(RuntimeEnvironment.getApplication())
        val service = Robolectric.buildService(FcitxInputMethodService::class.java).get()
        ReflectionHelpers.setField(service, "fcitx", connection)
        val inputView = InputView(service, connection, ThemePreset.PixelLight)
            .also { this.inputView = it }
        service.inputView = inputView
        shadowOf(Looper.getMainLooper()).idle()
        return inputView
    }

    private fun resetImmediateReadTracking() {
        activeImmediateRead = -1
        nextImmediateRead = 0
        immediateReadProperties.clear()
    }

    @Test
    fun initialKeyboardViewCreationUsesOneImmediateFrameForLifecycleAndAttach() {
        SplitKeyboardStateManager.init(RuntimeEnvironment.getApplication())
        val service = Robolectric.buildService(FcitxInputMethodService::class.java).get()
        ReflectionHelpers.setField(service, "fcitx", connection)
        resetImmediateReadTracking()

        val inputView = InputView(service, connection, ThemePreset.PixelLight)
            .also { this.inputView = it }
        service.inputView = inputView

        val frameKeys = setOf("getInputMethodEntryCached", "getInputPanelCached")
        val orderedReads = immediateReadProperties.entries.sortedBy { it.key }
        val firstFullFrame = orderedReads.firstOrNull { it.value.containsAll(frameKeys) }
        assertTrue(firstFullFrame != null)
        assertFalse(orderedReads.any { read ->
            read.key < firstFullFrame!!.key &&
                read.value.any { key -> key in frameKeys } &&
                !read.value.containsAll(frameKeys)
        })
    }

    @Test
    fun startHandleFcitxEventCapturesTheInitialDisplayFrameInOneImmediateRead() {
        val inputView = createInputView()
        resetImmediateReadTracking()

        ReflectionHelpers.callInstanceMethod<Unit>(inputView, "onStartHandleFcitxEvent")

        val frameKeys = setOf(
            "getInputPanelCached",
            "getInputMethodEntryCached",
            "getStatusAreaActionsCached"
        )
        assertEquals(1, immediateReadProperties.values.count { it.containsAll(frameKeys) })
        assertFalse(immediateReadProperties.values.any { read ->
            read.any { key -> key in frameKeys } && !read.containsAll(frameKeys)
        })
    }

    @Test
    fun attachLayoutSeedsImeAndPanelFromOneImmediateRead() {
        val inputView = createInputView()
        val keyboardWindow = ReflectionHelpers.getField<KeyboardWindow>(inputView, "keyboardWindow")
        resetImmediateReadTracking()

        ReflectionHelpers.callInstanceMethod<Unit>(
            keyboardWindow,
            "attachLayout",
            ReflectionHelpers.ClassParameter.from(String::class.java, NumberKeyboard.Name)
        )

        val frameKeys = setOf("getInputMethodEntryCached", "getInputPanelCached")
        assertEquals(1, immediateReadProperties.values.count { it.containsAll(frameKeys) })
        assertFalse(immediateReadProperties.values.any { read ->
            read.any { key -> key in frameKeys } && !read.containsAll(frameKeys)
        })
    }

    @Test
    fun preeditEmptyStateDefaultsCaptureBothPreeditsInOneImmediateRead() {
        val inputView = createInputView()
        val component = ReflectionHelpers.getField<PreeditEmptyStateComponent>(inputView, "preeditEmptyState")
        resetImmediateReadTracking()

        component.updatePreeditEmptyState()

        val frameKeys = setOf("getClientPreeditCached", "getInputPanelCached")
        assertEquals(1, immediateReadProperties.values.count { it.containsAll(frameKeys) })
        assertFalse(immediateReadProperties.values.any { read ->
            read.any { key -> key in frameKeys } && !read.containsAll(frameKeys)
        })
    }

    @Test
    fun sameTargetSwitchLayoutRefreshesTheBarLayoutState() {
        SplitKeyboardStateManager.init(RuntimeEnvironment.getApplication())
        val service = Robolectric.buildService(FcitxInputMethodService::class.java).get()
        ReflectionHelpers.setField(service, "fcitx", connection)
        val inputView = InputView(service, connection, ThemePreset.PixelLight)
            .also { this.inputView = it }
        service.inputView = inputView
        shadowOf(Looper.getMainLooper()).idle()

        val keyboardWindow = ReflectionHelpers.getField<KeyboardWindow>(inputView, "keyboardWindow")
        val windowManager = ReflectionHelpers.getField<InputWindowManager>(inputView, "windowManager")
        val bar = ReflectionHelpers.getField<KawaiiBarComponent>(inputView, "kawaiiBar")
        assertTrue(windowManager.isAttached(keyboardWindow))
        assertEquals(
            TextKeyboard.Name,
            ReflectionHelpers.getField<String>(keyboardWindow, "currentKeyboardName")
        )

        // A numeric-override redirect can keep the same visible keyboard target while changing
        // whether that target is numeric. Seed the stale bar state directly; the regression is
        // whether the same-target branch publishes the current state at all.
        ReflectionHelpers.setField(bar, "isKeyboardLayoutNumber", true)
        keyboardWindow.switchLayout(
            TextKeyboard.Name,
            remember = false,
            inheritTextHeight = false,
            notifyHeightChange = false
        )
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(ReflectionHelpers.getField<Boolean>(bar, "isKeyboardLayoutNumber"))
    }

    private fun defaultValue(type: Class<*>): Any? = when {
        type == java.lang.Boolean.TYPE -> false
        type == java.lang.Integer.TYPE -> 0
        type == java.lang.Long.TYPE -> 0L
        type == java.lang.Float.TYPE -> 0f
        type == java.lang.Double.TYPE -> 0.0
        type == java.lang.Void.TYPE -> null
        type.isArray -> Array.newInstance(type.componentType!!, 0)
        type == String::class.java -> ""
        else -> null
    }
}
