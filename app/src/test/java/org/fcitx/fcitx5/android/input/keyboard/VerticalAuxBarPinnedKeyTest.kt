/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.keyboard

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.recyclerview.widget.RecyclerView
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.core.AuxBarAction
import org.fcitx.fcitx5.android.core.InputMethodEntry
import org.fcitx.fcitx5.android.core.InputMethodSubMode
import org.fcitx.fcitx5.android.core.StrokeFilterState
import org.fcitx.fcitx5.android.core.StrokeOperation
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.SplitKeyboardStateManager
import org.fcitx.fcitx5.android.data.theme.ThemePreset
import org.fcitx.fcitx5.android.input.AutoScaleTextView
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import splitties.dimensions.dp

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class VerticalAuxBarPinnedKeyTest {
    private fun withKeyboard(
        position: AuxBarPosition = AuxBarPosition.Left,
        keys: () -> List<KeyDef>,
        config: () -> AuxBarConfig = { AuxBarConfig(position, 15f, 6.5f, true) },
        block: (BaseKeyboard) -> Unit
    ) {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val splitEnabled = AppPrefs.getInstance().keyboard.splitKeyboardEnabled
        val previousSplitEnabled = splitEnabled.getValue()
        val previousManager = ReflectionHelpers.getStaticField<SplitKeyboardStateManager?>(
            SplitKeyboardStateManager::class.java, "instance"
        )
        try {
            ReflectionHelpers.setStaticField(SplitKeyboardStateManager::class.java, "instance", null)
            SplitKeyboardStateManager.init(RuntimeEnvironment.getApplication())
            splitEnabled.setValue(false)
            val mainKey = AlphabetKey("q", "!")
            val rows = List(4) { listOf(mainKey) }
            val keyboard = object : BaseKeyboard(activity.get(), ThemePreset.PixelLight,
                { rows }, config, keys) {
                override fun currentLayoutSignature() = "vertical-aux-pinned-regression"
            }
            val host = FrameLayout(activity.get())
            host.addView(keyboard, FrameLayout.LayoutParams(500, 400))
            activity.get().setContentView(host)
            keyboard.setViewTreeLifecycleOwner(activity.get())
            try {
                block(keyboard)
            } finally {
                keyboard.onDetach()
            }
        } finally {
            splitEnabled.setValue(previousSplitEnabled)
            ReflectionHelpers.setStaticField(SplitKeyboardStateManager::class.java, "instance", previousManager)
            activity.get().finish()
            activity.pause().stop().destroy()
        }
    }

    private fun layout(keyboard: BaseKeyboard, height: Int) {
        // Let ViewRootImpl honor layout requests and posted sizing work. Repeating manual
        // measure/layout with identical bounds can hit View's cache without laying out RV.
        keyboard.layoutParams = FrameLayout.LayoutParams(500, height)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(500, keyboard.width)
        assertEquals(height, keyboard.height)
        val rv = recycler(keyboard)
        if (rv.visibility == View.VISIBLE) {
            assertFalse("The shared list must finish pending adapter updates", rv.hasPendingAdapterUpdates())
        }
    }

    private fun showTabs(keyboard: BaseKeyboard, height: Int, count: Int = 8) {
        layout(keyboard, height)
        keyboard.updateAuxBarActions((1..count).map { AuxBarAction(it, "tab$it") })
        layout(keyboard, height)
    }

    private fun holder(keyboard: BaseKeyboard): LinearLayout =
        ReflectionHelpers.getField(keyboard, "auxBarLastKeyHolder")

    private fun recycler(keyboard: BaseKeyboard): RecyclerView =
        ReflectionHelpers.getField(keyboard, "auxBarScrollableRv")

    private fun strokeButtons(keyboard: BaseKeyboard): List<CustomGestureView> {
        val rv = recycler(keyboard)
        assertTrue(rv.adapter is AuxBarAdapter)
        assertEquals("same syllable list, exactly five stroke categories", 5, rv.adapter!!.itemCount)
        return (0 until 5).map { index ->
            requireNotNull(rv.findViewHolderForAdapterPosition(index)).itemView as CustomGestureView
        }
    }

    private fun showStrokes(keyboard: BaseKeyboard, height: Int) {
        layout(keyboard, height)
        keyboard.updateStrokeFilter(StrokeFilterState(available = true), hasPreedit = true)
        layout(keyboard, height)
    }

    private fun assertStrokeItemsReachableAbovePinnedKey(keyboard: BaseKeyboard) {
        val rv = recycler(keyboard)
        val fixed = holder(keyboard)
        assertEquals(View.VISIBLE, rv.visibility)
        assertEquals(View.VISIBLE, fixed.visibility)
        assertEquals(0, rv.top)
        assertTrue("shared syllable viewport cannot cover the fixed key", rv.bottom <= fixed.top)
        assertEquals(keyboard.height, fixed.bottom)
        assertTrue(rv.height > 0 && fixed.height > 0)
        val items = strokeButtons(keyboard)
        assertEquals(listOf("㇐", "㇑", "㇓", "㇔", "㇖"),
            items.map { (it.tag as AutoScaleTextView).text.toString() })
        items.forEach { item ->
            assertTrue(item.isEnabled)
            assertTrue(item.width > 0 && item.height > 0)
            assertEquals("reuse syllable sizing with a fixed count of five", rv.height / 5, item.height)
            val rect = Rect(0, 0, item.width, item.height)
            keyboard.offsetDescendantRectToMyCoords(item, rect)
            assertTrue(rect.top >= rv.top && rect.bottom <= fixed.top)
        }
    }

    @Test fun fourRowStrokeBarKeepsTheConfiguredBottomKeyAndAllFiveCategoriesReachable() {
        for (position in listOf(AuxBarPosition.Left, AuxBarPosition.Right)) {
            val custom = listOf("w", "x", "y", "z").map { AlphabetKey(it, "!") }
            withKeyboard(position, { custom }, {
                AuxBarConfig(position, 15f, pinLastKey = true, filterMode = CandidateFilterMode.STROKE)
            }) { keyboard ->
                val actions = mutableListOf<KeyAction>()
                keyboard.keyActionListener = KeyActionListener { action, _ -> actions += action }
                for (height in listOf(keyboard.dp(320), keyboard.dp(120), keyboard.dp(440))) {
                    showStrokes(keyboard, height)
                    assertEquals(height / 4, holder(keyboard).height)
                    assertStrokeItemsReachableAbovePinnedKey(keyboard)
                    val fifth = strokeButtons(keyboard).last()
                    val hit = Rect(0, 0, fifth.width, fifth.height)
                    keyboard.offsetDescendantRectToMyCoords(fifth, hit)
                    actions.clear()
                    val time = SystemClock.uptimeMillis()
                    for ((action, after) in listOf(MotionEvent.ACTION_DOWN to 0L, MotionEvent.ACTION_UP to 30L)) {
                        val event = MotionEvent.obtain(time, time + after, action, hit.exactCenterX(), hit.exactCenterY(), 0)
                        try { assertTrue(keyboard.dispatchTouchEvent(event)) } finally { event.recycle() }
                    }
                    assertEquals(listOf(StrokeOperation.TURN),
                        actions.map { (it as KeyAction.StrokeFilter).target.operation })
                    actions.clear()
                    val shortcut = holder(keyboard).getChildAt(0).tag as KeyView
                    assertTrue(shortcut.performClick())
                    assertEquals(listOf("z"), actions.map { (it as KeyAction.FcitxKeyAction).act })
                }
            }
        }
    }

    @Test fun oversizedFixedKeyStillLeavesFiveSharedSyllableSlotsAboveIt() {
        val custom = listOf(AlphabetKey("x", "!"), AlphabetKey("y", "!").apply { rowHeightPercent = 90f })
        withKeyboard(keys = { custom }, config = {
            AuxBarConfig(AuxBarPosition.Left, 15f, pinLastKey = true, filterMode = CandidateFilterMode.STROKE)
        }) { keyboard ->
            val height = keyboard.dp(120)
            showStrokes(keyboard, height)
            assertEquals(height / 2, holder(keyboard).height)
            assertStrokeItemsReachableAbovePinnedKey(keyboard)
            assertEquals(5, recycler(keyboard).adapter!!.itemCount)
            keyboard.updateStrokeFilter(StrokeFilterState(available = true), hasPreedit = false)
            layout(keyboard, height)
            assertEquals(View.GONE, holder(keyboard).visibility)
            assertEquals(View.GONE, recycler(keyboard).visibility)
        }
    }

    @Test fun updatingStrokeSequenceDoesNotReplaceAPressedFixedKey() {
        for (position in listOf(AuxBarPosition.Left, AuxBarPosition.Right)) {
            val custom = List(4) { AlphabetKey("x", "!") }
            withKeyboard(position, { custom }, {
                AuxBarConfig(position, 15f, pinLastKey = true, filterMode = CandidateFilterMode.STROKE)
            }) { keyboard ->
                val height = keyboard.dp(320)
                showStrokes(keyboard, height)
                val actions = mutableListOf<KeyAction>()
                keyboard.keyActionListener = KeyActionListener { action, _ -> actions += action }
                val original = holder(keyboard).getChildAt(0)
                val key = original.tag as KeyView
                val hit = Rect(0, 0, key.width, key.height)
                keyboard.offsetDescendantRectToMyCoords(key, hit)
                val time = SystemClock.uptimeMillis()
                fun send(action: Int, after: Long) {
                    val event = MotionEvent.obtain(time, time + after, action, hit.exactCenterX(), hit.exactCenterY(), 0)
                    try { assertTrue(keyboard.dispatchTouchEvent(event)) } finally { event.recycle() }
                }
                send(MotionEvent.ACTION_DOWN, 0)
                assertTrue(key.isPressed)
                keyboard.updateStrokeFilter(StrokeFilterState("hs", available = true), hasPreedit = true)
                assertSame(original, holder(keyboard).getChildAt(0))
                assertTrue(key.isPressed)
                send(MotionEvent.ACTION_UP, 30)
                assertEquals(listOf("x"), actions.map { (it as KeyAction.FcitxKeyAction).act })
            }
        }
    }

    @Test fun strokeFixedKeyRetainsComposeOverrideAndReleasesRegistrationsOnIdle() {
        val custom = AlphabetKey("x", "!").apply { composeOverride = SymbolKey("?") }
        withKeyboard(keys = { listOf(custom) }, config = {
            AuxBarConfig(AuxBarPosition.Left, 15f, pinLastKey = true, filterMode = CandidateFilterMode.STROKE)
        }) { keyboard ->
            showStrokes(keyboard, keyboard.dp(320))
            keyboard.onCompositionStateChanged(true)
            val composed = holder(keyboard).getChildAt(0).tag as KeyView
            assertEquals("?", (composed.def as KeyDef.Appearance.Text).displayText)
            val actions = mutableListOf<KeyAction>()
            keyboard.keyActionListener = KeyActionListener { action, _ -> actions += action }
            assertTrue(composed.performClick())
            // SymbolKey's caption is presentation only; its original tap sends period.
            assertEquals(listOf("."), actions.map { (it as KeyAction.FcitxKeyAction).act })
            keyboard.onCompositionStateChanged(false)
            keyboard.updateStrokeFilter(StrokeFilterState(available = true), hasPreedit = false)
            assertEquals(View.GONE, holder(keyboard).visibility)
            assertTrue(ReflectionHelpers.getField<List<*>>(keyboard, "composeAwareKeys").isEmpty())
        }
    }

    @Test fun pinnedKeyKeepsTheNormalHeightButCannotConsumeTheSyllableArea() {
        for (position in listOf(AuxBarPosition.Left, AuxBarPosition.Right)) {
            val oneKey = AlphabetKey("x", "!")
            withKeyboard(position, { listOf(oneKey) }) { keyboard ->
                showTabs(keyboard, 400)
                assertEquals(200, holder(keyboard).height)
                assertEquals(200, recycler(keyboard).height)
                assertTrue(recycler(keyboard).adapter!!.itemCount > 0)
            }
            val fourKeys = List(4) { AlphabetKey("x", "!") }
            withKeyboard(position, { fourKeys }) { keyboard ->
                showTabs(keyboard, 400)
                assertEquals(100, holder(keyboard).height)
                assertEquals(300, recycler(keyboard).height)
            }
        }
    }

    @Test fun sparseSyllablesKeepUpstreamFillBehaviorOnBothSides() {
        for (position in listOf(AuxBarPosition.Left, AuxBarPosition.Right)) {
            for (keyCount in listOf(0, 4)) {
                withKeyboard(position, { List(keyCount) { AlphabetKey("x", "!") } }) { keyboard ->
                    for (count in listOf(1, 3, 6)) {
                        showTabs(keyboard, 400, count)
                        val rv = recycler(keyboard)
                        assertEquals(count, rv.adapter!!.itemCount)
                        var nextTop = 0
                        repeat(count) { index ->
                            val item = requireNotNull(rv.findViewHolderForAdapterPosition(index)).itemView
                            val expectedHeight = rv.height / count + if (index < rv.height % count) 1 else 0
                            assertEquals(expectedHeight, item.height)
                            assertEquals(nextTop, item.top)
                            nextTop += expectedHeight
                        }
                        assertEquals(rv.height, nextTop)
                        assertFalse(rv.canScrollVertically(1))
                        assertEquals(if (keyCount == 0) View.GONE else View.VISIBLE,
                            holder(keyboard).visibility)
                    }
                }
            }
        }
    }

    @Test fun scrollingThenReturningToOneSyllableRestoresUpstreamFillBehavior() {
        for (position in listOf(AuxBarPosition.Left, AuxBarPosition.Right)) {
            // Match TextKeyboardLayoutState: unchanged layouts return cached key definitions.
            val customKeys = List(4) { AlphabetKey("x", "!") }
            withKeyboard(position, { customKeys }) { keyboard ->
                showTabs(keyboard, 400, 12)
                val rv = recycler(keyboard)
                val pinnedItem = holder(keyboard).getChildAt(0)
                val pinnedHeight = holder(keyboard).height
                assertTrue(rv.canScrollVertically(1))
                rv.scrollBy(0, rv.height)
                assertTrue(rv.computeVerticalScrollOffset() > 0)

                showTabs(keyboard, 400, 1)
                val single = requireNotNull(rv.findViewHolderForAdapterPosition(0)).itemView
                assertEquals(0, single.top)
                assertEquals(0, rv.computeVerticalScrollOffset())
                assertEquals(rv.height, single.height)
                assertEquals(rv.height, single.bottom)
                assertSame(pinnedItem, holder(keyboard).getChildAt(0))
                assertEquals(pinnedHeight, holder(keyboard).height)

                showTabs(keyboard, 600, 1)
                val resized = requireNotNull(rv.findViewHolderForAdapterPosition(0)).itemView
                assertEquals(0, resized.top)
                assertEquals(rv.height, resized.height)
                assertEquals(rv.height, resized.bottom)
                assertSame(pinnedItem, holder(keyboard).getChildAt(0))
            }
        }
    }

    @Test fun viewportResizeWithoutNewActionsSchedulesHeightUpdatesAfterLayout() {
        for (position in listOf(AuxBarPosition.Left, AuxBarPosition.Right)) {
            withKeyboard(position, { emptyList() }) { keyboard ->
                showTabs(keyboard, 400, 3)
                val rv = recycler(keyboard)
                val adapter = requireNotNull(rv.adapter)
                var heightUpdates = 0
                val observer = object : RecyclerView.AdapterDataObserver() {
                    override fun onChanged() {
                        assertFalse("Height updates must run after View.layout()", rv.isInLayout)
                        heightUpdates++
                    }
                }
                adapter.registerAdapterDataObserver(observer)
                try {
                    for (height in listOf(600, 240, 400)) {
                        val updatesBeforeResize = heightUpdates
                        // No updateAuxBarActions here: resizing alone must schedule another RV layout.
                        layout(keyboard, height)
                        assertTrue(heightUpdates > updatesBeforeResize)
                        assertSame(adapter, rv.adapter)
                        assertEquals(3, adapter.itemCount)
                        var nextTop = 0
                        repeat(3) { index ->
                            val item = requireNotNull(rv.findViewHolderForAdapterPosition(index)).itemView
                            val expectedHeight = rv.height / 3 + if (index < rv.height % 3) 1 else 0
                            assertEquals(expectedHeight, item.height)
                            assertEquals(nextTop, item.top)
                            nextTop += expectedHeight
                        }
                        assertEquals(rv.height, nextTop)
                        assertFalse(rv.canScrollVertically(1))
                        assertEquals(View.GONE, holder(keyboard).visibility)
                    }
                } finally {
                    adapter.unregisterAdapterDataObserver(observer)
                }
            }
        }
    }

    @Test fun scrollingASmallViewportDoesNotCrash() {
        val first = AlphabetKey("x", "!")
        val last = AlphabetKey("y", "!").apply { rowHeightPercent = 90f }
        withKeyboard(keys = { listOf(first, last) }) { keyboard ->
            showTabs(keyboard, 40)
            val rv = recycler(keyboard)
            assertEquals(20, rv.height)
            assertTrue(rv.computeVerticalScrollRange() > rv.computeVerticalScrollExtent())
            rv.scrollBy(0, 3)
            assertTrue(rv.computeVerticalScrollOffset() > 0)
            rv.draw(Canvas(Bitmap.createBitmap(500, 40, Bitmap.Config.ARGB_8888)))
        }
    }

    @Test fun updatingTabsDoesNotInterruptAPressedPinnedKey() {
        for (position in listOf(AuxBarPosition.Left, AuxBarPosition.Right)) {
            val state = TextKeyboardLayoutState().apply {
                auxBarKeys = listOf(mapOf("type" to "AlphabetKey", "main" to "x", "alt" to "!"))
            }
            withKeyboard(position, state::getAuxBarKeyDefs) { keyboard ->
                val actions = mutableListOf<KeyAction>()
                keyboard.keyActionListener = KeyActionListener { action, _ -> actions += action }
                showTabs(keyboard, 400)
                val originalItem = holder(keyboard).getChildAt(0)
                val originalKey = originalItem.tag as KeyView
                val hit = Rect(0, 0, originalKey.width, originalKey.height)
                keyboard.offsetDescendantRectToMyCoords(originalKey, hit)
                assertFalse(hit.isEmpty)
                val downTime = SystemClock.uptimeMillis()
                fun dispatch(action: Int, time: Long) {
                    val event = MotionEvent.obtain(downTime, time, action, hit.exactCenterX(), hit.exactCenterY(), 0)
                    try { assertTrue(keyboard.dispatchTouchEvent(event)) } finally { event.recycle() }
                }
                dispatch(MotionEvent.ACTION_DOWN, downTime)
                assertTrue(originalKey.isPressed)
                keyboard.updateAuxBarActions(listOf(AuxBarAction(99, "changed")))
                assertSame(originalItem, holder(keyboard).getChildAt(0))
                assertTrue(originalKey.isPressed)
                dispatch(MotionEvent.ACTION_UP, downTime + 30)
                assertTrue(actions.any { it is KeyAction.FcitxKeyAction && it.act == "x" })

                // Replacing the layout's raw definition must still update the key.
                state.auxBarKeys = listOf(mapOf("type" to "AlphabetKey", "main" to "y", "alt" to "!"))
                keyboard.updateAuxBarActions(listOf(AuxBarAction(100, "next")))
                assertNotSame(originalItem, holder(keyboard).getChildAt(0))
            }
        }
    }

    @Test fun cachedAuxiliaryDefinitionsFollowTheCurrentSubMode() {
        val state = TextKeyboardLayoutState(InputMethodEntry("preview").copy(
            subMode = InputMethodSubMode("one", "one", "")
        ))
        state.auxBarKeys = listOf(mapOf(
            "type" to "AlphabetKey", "main" to "x", "alt" to "!",
            "displayText" to mapOf("one" to "first", "two" to "second")
        ))
        assertEquals("first", (state.getAuxBarKeyDefs().single() as AlphabetKey).displayText)
        state.ime = state.ime!!.copy(subMode = InputMethodSubMode("two", "two", ""))
        assertEquals("second", (state.getAuxBarKeyDefs().single() as AlphabetKey).displayText)
    }

    @Test fun pinnedKeyTracksComposeOverridesAndCleansUpItsRegistration() {
        val key = AlphabetKey("x", "!").apply { composeOverride = SymbolKey("?") }
        withKeyboard(keys = { listOf(key) }) { keyboard ->
            showTabs(keyboard, 400)
            val container = holder(keyboard).getChildAt(0)
            val original = container.tag as KeyView
            original.isPressed = true
            keyboard.onCompositionStateChanged(true)
            assertSame(original, container.tag)
            original.isPressed = false
            ReflectionHelpers.callInstanceMethod<Unit>(keyboard, "flushDeferredComposeRecreations")
            val composed = container.tag as KeyView
            assertNotSame(original, composed)
            assertEquals("?", (composed.def as KeyDef.Appearance.Text).displayText)
            keyboard.onCompositionStateChanged(false)
            assertNotSame(composed, container.tag)
            keyboard.updateAuxBarActions(emptyList())
            assertTrue(ReflectionHelpers.getField<List<*>>(keyboard, "composeAwareKeys").isEmpty())
        }
    }

    @Test fun replacingAuxiliarySpaceViewsDoesNotLeaveThemRegistered() {
        val state = TextKeyboardLayoutState().apply { auxBarKeys = listOf(mapOf("type" to "SpaceKey")) }
        withKeyboard(keys = state::getAuxBarKeyDefs) { keyboard ->
            fun registeredSpaces() = ReflectionHelpers.getField<List<*>>(keyboard, "spaceKeys").size
            repeat(3) { index ->
                keyboard.updateAuxBarActions(listOf(AuxBarAction(index + 1, "a")))
                assertEquals(1, registeredSpaces())
                keyboard.updateAuxBarActions(emptyList())
                assertEquals(1, registeredSpaces())
            }
        }
    }
}
