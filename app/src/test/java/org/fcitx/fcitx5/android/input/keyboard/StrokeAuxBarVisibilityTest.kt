/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.keyboard

import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.core.view.allViews
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.AuxBarAction
import org.fcitx.fcitx5.android.core.StrokeFilterState
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.SplitKeyboardStateManager
import org.fcitx.fcitx5.android.data.theme.ThemePreset
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class StrokeAuxBarVisibilityTest {
    private val positions = listOf(AuxBarPosition.Left, AuxBarPosition.Right, AuxBarPosition.Top, AuxBarPosition.Bottom)
    private val syllables = listOf(AuxBarAction(1, "ni"), AuxBarAction(2, "hao"))
    private val pinned = listOf(AuxBarAction(3, "首字笔画"))
    private val tabs = syllables + AuxBarAction(0, "", isSeparator = true) + pinned

    private class Layout(position: AuxBarPosition, mode: CandidateFilterMode) {
        var config = AuxBarConfig(position, 15f, pinLastKey = true, filterMode = mode)
        var keys = listOf(AlphabetKey("x", "!"), AlphabetKey("y", "?"))
        val rows = List(4) { listOf(AlphabetKey("q", "!")) }
    }

    // Real BaseKeyboard, preferences and adapters, but no activity, IME service or native engine.
    private fun withKeyboard(
        position: AuxBarPosition,
        mode: CandidateFilterMode = CandidateFilterMode.STROKE,
        block: (BaseKeyboard, Layout) -> Unit
    ) {
        val context = RuntimeEnvironment.getApplication()
        val splitEnabled = AppPrefs.getInstance().keyboard.splitKeyboardEnabled
        val previousSplitEnabled = splitEnabled.getValue()
        val previousManager = ReflectionHelpers.getStaticField<SplitKeyboardStateManager?>(
            SplitKeyboardStateManager::class.java, "instance"
        )
        try {
            ReflectionHelpers.setStaticField(SplitKeyboardStateManager::class.java, "instance", null)
            SplitKeyboardStateManager.init(context)
            splitEnabled.setValue(false)
            val layout = Layout(position, mode)
            val keyboard = object : BaseKeyboard(context, ThemePreset.PixelLight,
                { layout.rows }, { layout.config }, { layout.keys }) {
                override fun currentLayoutSignature() = "stroke-aux-visibility"
            }
            try {
                block(keyboard, layout)
            } finally {
                keyboard.onDetach()
            }
        } finally {
            splitEnabled.setValue(previousSplitEnabled)
            ReflectionHelpers.setStaticField(SplitKeyboardStateManager::class.java, "instance", previousManager)
        }
    }

    private fun assertNoStandaloneStrokeBar(keyboard: BaseKeyboard) {
        assertTrue("ordinary auxiliary bars must reuse syllable items", keyboard.allViews.none { it is StrokeFilterBar })
    }
    private fun recycler(keyboard: BaseKeyboard): RecyclerView = ReflectionHelpers.getField(keyboard, "auxBarScrollableRv")
    private fun pinnedRecycler(keyboard: BaseKeyboard): RecyclerView = ReflectionHelpers.getField(keyboard, "auxBarPinnedRv")
    private fun customContainer(keyboard: BaseKeyboard): LinearLayout? = ReflectionHelpers.getField(keyboard, "auxBarScrollableContainer")
    private fun lastKeyHolder(keyboard: BaseKeyboard): LinearLayout? = ReflectionHelpers.getField(keyboard, "auxBarLastKeyHolder")

    // isShown would be false for this deliberately unattached tree. Respect every ancestor's visibility.
    private fun visibleViews(root: View): List<View> = if (root.visibility != View.VISIBLE) emptyList() else buildList {
        add(root)
        if (root is ViewGroup) for (index in 0 until root.childCount) addAll(visibleViews(root.getChildAt(index)))
    }

    @Suppress("UNCHECKED_CAST")
    private fun boundItems(rv: RecyclerView): List<View> {
        val adapter = requireNotNull(rv.adapter) as RecyclerView.Adapter<RecyclerView.ViewHolder>
        return (0 until adapter.itemCount).map { index ->
            val holder = adapter.createViewHolder(rv, adapter.getItemViewType(index))
            adapter.bindViewHolder(holder, index)
            holder.itemView
        }
    }

    private fun assertStrokeHidden(keyboard: BaseKeyboard) {
        assertFalse("${keyboard.auxBarPosition()}: stroke gate", keyboard.showsStrokeControls)
        assertNoStandaloneStrokeBar(keyboard)
        val adapter = ReflectionHelpers.getField<AuxBarAdapter?>(keyboard, "auxBarScrollableAdapter")
        if (adapter != null) {
            val actions = ReflectionHelpers.getField<List<AuxBarAction>>(adapter, "actions")
            assertTrue(actions.none { it.strokeTarget != null })
        }
    }

    private fun assertNoLastKey(keyboard: BaseKeyboard) {
        lastKeyHolder(keyboard)?.let {
            assertEquals(View.GONE, it.visibility)
            assertEquals(0, it.childCount)
        }
    }

    private fun assertFallback(keyboard: BaseKeyboard, layout: Layout) {
        assertStrokeHidden(keyboard)
        assertNoLastKey(keyboard)
        assertEquals(0, pinnedRecycler(keyboard).adapter!!.itemCount)
        val tabAdapter = ReflectionHelpers.getField<AuxBarAdapter>(keyboard, "auxBarScrollableAdapter")
        assertEquals("stale syllables must not replace idle keys", 0, tabAdapter.itemCount)
        val container = customContainer(keyboard)
        val items = if (container != null) {
            assertEquals(View.GONE, recycler(keyboard).visibility)
            assertEquals(View.VISIBLE, container.visibility)
            (0 until container.childCount).map { container.getChildAt(it) }
        } else {
            val rv = recycler(keyboard)
            assertEquals(View.VISIBLE, rv.visibility)
            assertSame(ReflectionHelpers.getField<AuxBarKeyAdapter>(keyboard, "auxBarKeyAdapter"), rv.adapter)
            boundItems(rv)
        }
        val keys = items.map { item -> visibleViews(item).filterIsInstance<KeyView>().single() }
        assertEquals(layout.keys.map { (it.appearance as KeyDef.Appearance.Text).displayText },
            keys.map { (it.def as KeyDef.Appearance.Text).displayText })
        val actions = mutableListOf<KeyAction>()
        keyboard.keyActionListener = KeyActionListener { action, _ -> actions += action }
        keys.forEach { assertTrue(it.isEnabled); assertTrue(it.performClick()) }
        assertEquals("configured keys must retain their actual actions", layout.keys.map { it.character },
            actions.map { (it as KeyAction.FcitxKeyAction).act })
    }

    private fun assertFiveStrokeItems(keyboard: BaseKeyboard, layout: Layout, enabled: Boolean) {
        assertTrue("${keyboard.auxBarPosition()}: real preedit must keep stroke items", keyboard.showsStrokeControls)
        assertNoStandaloneStrokeBar(keyboard)
        val controls = recycler(keyboard)
        assertEquals(View.VISIBLE, controls.visibility)
        assertSame(ReflectionHelpers.getField<AuxBarAdapter>(keyboard, "auxBarScrollableAdapter"), controls.adapter)
        assertEquals(5, controls.adapter!!.itemCount)
        assertEquals(0, pinnedRecycler(keyboard).adapter!!.itemCount)
        customContainer(keyboard)?.let {
            assertEquals(View.GONE, it.visibility)
            assertEquals("hidden fallback keys must release their registrations", 0, it.childCount)
        }
        val root = ReflectionHelpers.getField<ViewGroup>(keyboard, "auxBarInnerContainer")
        val visible = visibleViews(root)
        assertTrue(visible.contains(controls))
        val strokeItems = boundItems(controls)
        val descriptions = listOf(R.string.stroke_filter_horizontal, R.string.stroke_filter_vertical,
            R.string.stroke_filter_left_falling, R.string.stroke_filter_dot, R.string.stroke_filter_turn)
            .map { keyboard.context.getString(it) }
        assertEquals("the filter itself has five categories, never undo/clear or a heading", descriptions,
            strokeItems.map { it.contentDescription?.toString() })
        // Same adapter and themed item styling as syllables, not a second set of buttons.
        strokeItems.forEach { assertEquals(enabled, it.isEnabled); assertTrue(it is CustomGestureView) }
        val labels = strokeItems.flatMap { visibleViews(it) }.filterIsInstance<TextView>().filter { it.text.isNotEmpty() }
        assertEquals(listOf("㇐", "㇑", "㇓", "㇔", "㇖"), labels.map { it.text.toString() })
        val vertical = layout.config.position == AuxBarPosition.Left || layout.config.position == AuxBarPosition.Right
        val last = layout.keys.take(layout.rows.size).lastOrNull()?.takeIf { vertical && layout.config.pinLastKey }
        val fixedKey = if (last != null) {
            val holder = requireNotNull(lastKeyHolder(keyboard))
            assertEquals(View.VISIBLE, holder.visibility)
            val key = visibleViews(holder).filterIsInstance<KeyView>().single()
            assertEquals((last.appearance as KeyDef.Appearance.Text).displayText,
                (key.def as KeyDef.Appearance.Text).displayText)
            assertTrue("the shortcut must not inherit stroke availability", key.isEnabled)
            key
        } else {
            assertNoLastKey(keyboard)
            null
        }
        assertEquals("no residual idle or automatic shortcut outside the shared list",
            listOfNotNull(fixedKey).toSet(), visible.filter { it.isClickable }.toSet())
        val actions = ReflectionHelpers.getField<List<AuxBarAction>>(controls.adapter!!, "actions")
        assertEquals(listOf("h", "s", "p", "n", "z"), actions.map { it.strokeTarget!!.operation.code })
        assertTrue(actions.all { it.tabTarget == null })
    }

    private fun assertPinyinTabs(keyboard: BaseKeyboard, layout: Layout) {
        assertStrokeHidden(keyboard)
        val rv = recycler(keyboard)
        assertEquals(View.VISIBLE, rv.visibility)
        assertTrue(rv.adapter is AuxBarAdapter)
        fun labels(recycler: RecyclerView) = boundItems(recycler).flatMap { item ->
            visibleViews(item).filterIsInstance<TextView>().map { it.text.toString() }
        }
        assertEquals(syllables.map { it.text }, labels(rv))
        assertEquals(View.VISIBLE, pinnedRecycler(keyboard).visibility)
        assertEquals(pinned.map { it.text }, labels(pinnedRecycler(keyboard)))
        customContainer(keyboard)?.let { assertEquals(View.GONE, it.visibility) }
        lastKeyHolder(keyboard)?.let { holder ->
            assertEquals(View.VISIBLE, holder.visibility)
            val key = visibleViews(holder).filterIsInstance<KeyView>().single()
            assertEquals((layout.keys.last().appearance as KeyDef.Appearance.Text).displayText,
                (key.def as KeyDef.Appearance.Text).displayText)
        }
        assertTrue("pinLastKey configuration must survive stroke filtering", layout.config.pinLastKey)
    }

    @Test fun idleStartEndAndRestartRefreshOnPreeditOnlyChangesAtEveryPosition() {
        positions.forEach { position ->
            withKeyboard(position) { keyboard, layout ->
                assertFallback(keyboard, layout)
                // Equal to the initial state: only the required hasPreedit argument changes.
                val state = StrokeFilterState()
                assertEquals(state, keyboard.strokeFilterState)
                keyboard.updateStrokeFilter(state, hasPreedit = true)
                assertFiveStrokeItems(keyboard, layout, enabled = false)
                keyboard.updateStrokeFilter(state, hasPreedit = false)
                assertFallback(keyboard, layout)
                keyboard.updateStrokeFilter(state, hasPreedit = true)
                assertFiveStrokeItems(keyboard, layout, enabled = false)
                keyboard.refreshStyle() // Exercises reloadLayout while the preedit is still present.
                assertFiveStrokeItems(keyboard, layout, enabled = false)
                keyboard.updateStrokeFilter(state.copy(available = true), hasPreedit = true)
                assertFiveStrokeItems(keyboard, layout, enabled = true)
                keyboard.updateStrokeFilter(state.copy(available = true), hasPreedit = false)
                assertFallback(keyboard, layout)
                assertTrue(layout.config.pinLastKey)
            }
        }
    }

    @Test fun candidateOnlyComposingCannotKeepResidualStrokeControlsVisible() {
        for (position in positions) for (mode in CandidateFilterMode.entries) {
            withKeyboard(position, mode) { keyboard, layout ->
                val residual = StrokeFilterState(sequence = "h", available = true)
                keyboard.onCompositionStateChanged(true)
                keyboard.updateStrokeFilter(residual, hasPreedit = true)
                assertFiveStrokeItems(keyboard, layout, enabled = true)
                // Candidates may keep BaseKeyboard.composing true after both preedits are empty.
                keyboard.updateStrokeFilter(residual, hasPreedit = false)
                assertTrue(ReflectionHelpers.getField<Boolean>(keyboard, "composing"))
                assertFallback(keyboard, layout)
                keyboard.refreshStyle()
                assertFallback(keyboard, layout)
                keyboard.onCompositionStateChanged(false)
                assertFallback(keyboard, layout)
            }
        }
    }

    @Test fun zeroMatchAndEmptyTabsDoNotHideFiveItemsWhileRealPreeditRemains() {
        for (position in positions) for (mode in CandidateFilterMode.entries) {
            withKeyboard(position, mode) { keyboard, layout ->
                keyboard.onCompositionStateChanged(true)
                keyboard.updateStrokeFilter(StrokeFilterState(sequence = "zz", available = false), hasPreedit = true)
                keyboard.updateAuxBarActions(emptyList())
                assertFiveStrokeItems(keyboard, layout, enabled = false)
                // Neither the broad composition flag nor an empty tab list is the preedit gate.
                keyboard.onCompositionStateChanged(false)
                keyboard.refreshStyle()
                assertFiveStrokeItems(keyboard, layout, enabled = false)
            }
        }
    }

    @Test fun strokeModeRejectsCachedSyllablesAndReloadRestoresCurrentConfiguredKeys() {
        positions.forEach { position ->
            withKeyboard(position, CandidateFilterMode.PINYIN) { keyboard, layout ->
                val state = StrokeFilterState(available = true)
                keyboard.updateStrokeFilter(state, hasPreedit = true)
                keyboard.updateAuxBarActions(tabs)
                assertPinyinTabs(keyboard, layout)
                // A layout switch leaves lastAuxBarActions populated with real pinyin tabs.
                layout.config = layout.config.copy(filterMode = CandidateFilterMode.STROKE)
                keyboard.refreshStyle()
                assertFiveStrokeItems(keyboard, layout, enabled = true)
                keyboard.updateStrokeFilter(state, hasPreedit = false)
                assertFallback(keyboard, layout)
                keyboard.updateAuxBarActions(tabs) // A late old-tab callback cannot defeat the gate.
                assertFallback(keyboard, layout)
                layout.keys = listOf(AlphabetKey("z", "!"))
                keyboard.refreshStyle()
                assertFallback(keyboard, layout)
                keyboard.updateStrokeFilter(state, hasPreedit = true)
                assertFiveStrokeItems(keyboard, layout, enabled = true)
                keyboard.updateAuxBarActions(tabs)
                assertFiveStrokeItems(keyboard, layout, enabled = true)
                keyboard.updateStrokeFilter(state, hasPreedit = false)
                assertFallback(keyboard, layout)
            }
        }
    }

    @Test fun pinyinKeepsSyllablesAndPinLastKeyExceptDuringAnActiveStrokeGesture() {
        positions.forEach { position ->
            withKeyboard(position, CandidateFilterMode.PINYIN) { keyboard, layout ->
                assertFallback(keyboard, layout)
                val state = StrokeFilterState(available = true)
                keyboard.updateStrokeFilter(state, hasPreedit = true)
                keyboard.updateAuxBarActions(tabs)
                assertPinyinTabs(keyboard, layout)
                keyboard.updateStrokeFilter(state.copy(available = false), hasPreedit = true)
                assertPinyinTabs(keyboard, layout)
                keyboard.refreshStyle()
                assertPinyinTabs(keyboard, layout)
                val gesture = state.copy(sequence = "h")
                keyboard.updateStrokeFilter(gesture, hasPreedit = true)
                assertFiveStrokeItems(keyboard, layout, enabled = true)
                keyboard.refreshStyle()
                assertFiveStrokeItems(keyboard, layout, enabled = true)
                keyboard.updateStrokeFilter(state, hasPreedit = true)
                assertPinyinTabs(keyboard, layout)
                // Ending a gesture restores fallback keys once the host clears syllables.
                keyboard.updateStrokeFilter(gesture, hasPreedit = true)
                keyboard.updateAuxBarActions(emptyList())
                assertFiveStrokeItems(keyboard, layout, enabled = true)
                keyboard.updateStrokeFilter(gesture, hasPreedit = false)
                assertFallback(keyboard, layout)
                keyboard.updateStrokeFilter(gesture, hasPreedit = true)
                assertFiveStrokeItems(keyboard, layout, enabled = true)
                keyboard.updateStrokeFilter(state, hasPreedit = true)
                assertFallback(keyboard, layout)
            }
        }
    }

    @Test fun strokePinLastKeyCanBeDisabledAndReenabledWithoutLeavingAStaleHolder() {
        for (position in listOf(AuxBarPosition.Left, AuxBarPosition.Right)) {
            withKeyboard(position) { keyboard, layout ->
                val state = StrokeFilterState(available = true)
                keyboard.updateStrokeFilter(state, hasPreedit = true)
                assertFiveStrokeItems(keyboard, layout, enabled = true)
                val original = requireNotNull(lastKeyHolder(keyboard)).getChildAt(0)
                layout.config = layout.config.copy(pinLastKey = false)
                keyboard.updateAuxBarActions(tabs)
                assertFiveStrokeItems(keyboard, layout, enabled = true)
                keyboard.refreshStyle()
                assertFiveStrokeItems(keyboard, layout, enabled = true)
                layout.config = layout.config.copy(pinLastKey = true)
                keyboard.updateAuxBarActions(emptyList())
                assertFiveStrokeItems(keyboard, layout, enabled = true)
                assertNotSame(original, requireNotNull(lastKeyHolder(keyboard)).getChildAt(0))
                keyboard.updateStrokeFilter(state, hasPreedit = false)
                assertFallback(keyboard, layout)
                keyboard.updateStrokeFilter(state, hasPreedit = true)
                assertFiveStrokeItems(keyboard, layout, enabled = true)
            }
        }
    }

    @Test fun noCustomKeysNeverInventsAPinnedShortcutAndNewKeysReplaceTheOldOne() {
        positions.forEach { position ->
            withKeyboard(position) { keyboard, layout ->
                val state = StrokeFilterState(available = true)
                layout.keys = emptyList()
                keyboard.refreshStyle()
                keyboard.updateStrokeFilter(state, hasPreedit = true)
                assertFiveStrokeItems(keyboard, layout, enabled = true)
                keyboard.refreshStyle()
                assertFiveStrokeItems(keyboard, layout, enabled = true)
                layout.keys = listOf(AlphabetKey("z", "!"))
                keyboard.updateAuxBarActions(emptyList())
                assertFiveStrokeItems(keyboard, layout, enabled = true)
                layout.keys = emptyList()
                keyboard.updateAuxBarActions(tabs)
                assertFiveStrokeItems(keyboard, layout, enabled = true)
                keyboard.updateStrokeFilter(state, hasPreedit = false)
                assertFallback(keyboard, layout)
            }
        }
    }

    @Test fun pinyinAndStrokeReuseTheSamePinnedShortcutAndItsOriginalAction() {
        for (position in listOf(AuxBarPosition.Left, AuxBarPosition.Right)) {
            withKeyboard(position, CandidateFilterMode.PINYIN) { keyboard, layout ->
                val state = StrokeFilterState(available = true)
                val actions = mutableListOf<KeyAction>()
                keyboard.keyActionListener = KeyActionListener { action, _ -> actions += action }
                keyboard.updateStrokeFilter(state, hasPreedit = true)
                keyboard.updateAuxBarActions(tabs)
                assertPinyinTabs(keyboard, layout)
                val original = requireNotNull(lastKeyHolder(keyboard)).getChildAt(0)
                val shortcut = original.tag as KeyView
                keyboard.updateStrokeFilter(state.copy(sequence = "h", available = false), hasPreedit = true)
                assertFiveStrokeItems(keyboard, layout, enabled = false)
                assertSame(original, requireNotNull(lastKeyHolder(keyboard)).getChildAt(0))
                assertTrue(shortcut.performClick())
                assertEquals(listOf(layout.keys.last().character),
                    actions.map { (it as KeyAction.FcitxKeyAction).act })
                keyboard.updateStrokeFilter(state, hasPreedit = true)
                assertPinyinTabs(keyboard, layout)
                assertSame(original, requireNotNull(lastKeyHolder(keyboard)).getChildAt(0))
                layout.config = layout.config.copy(filterMode = CandidateFilterMode.STROKE)
                keyboard.updateAuxBarActions(tabs)
                assertFiveStrokeItems(keyboard, layout, enabled = true)
                assertSame(original, requireNotNull(lastKeyHolder(keyboard)).getChildAt(0))
            }
        }
    }

    @Test fun abovePreeditClearsHostOnIdleEndAndReloadWithoutInstallingALocalBar() {
        withKeyboard(AuxBarPosition.AbovePreedit, CandidateFilterMode.PINYIN) { keyboard, layout ->
            val updates = mutableListOf<Pair<List<AuxBarAction>, List<AuxBarAction>>>()
            keyboard.auxBarListener = { scrollable, pinned -> updates += scrollable to pinned }
            val empty = emptyList<AuxBarAction>() to emptyList<AuxBarAction>()
            val state = StrokeFilterState(sequence = "h", available = true)
            fun expectHostCleared(change: () -> Unit) {
                updates.clear()
                change()
                assertTrue("AbovePreedit must tell its host to clear old content", updates.isNotEmpty())
                assertEquals(empty, updates.last())
                assertStrokeHidden(keyboard)
                assertNoStandaloneStrokeBar(keyboard)
            }
            expectHostCleared { keyboard.updateAuxBarActions(emptyList()) }
            // Existing pinyin forwarding is unchanged, including its separate pinned actions.
            keyboard.updateStrokeFilter(StrokeFilterState(available = true), hasPreedit = true)
            keyboard.updateAuxBarActions(tabs)
            assertEquals(syllables to pinned, updates.last())
            assertFalse(keyboard.showsStrokeControls)
            layout.config = layout.config.copy(filterMode = CandidateFilterMode.STROKE)
            keyboard.refreshStyle()
            keyboard.updateStrokeFilter(state, hasPreedit = true)
            assertTrue(keyboard.showsStrokeControls)
            assertNoStandaloneStrokeBar(keyboard)
            // Leave stale tabs cached and only toggle hasPreedit on an identical state.
            expectHostCleared { keyboard.updateStrokeFilter(state, hasPreedit = false) }
            expectHostCleared { keyboard.updateAuxBarActions(tabs) }
            expectHostCleared { keyboard.refreshStyle() }
            keyboard.updateStrokeFilter(state, hasPreedit = true)
            assertTrue(keyboard.showsStrokeControls)
            assertNoStandaloneStrokeBar(keyboard)
            expectHostCleared { keyboard.updateStrokeFilter(state, hasPreedit = false) }

            layout.config = layout.config.copy(filterMode = CandidateFilterMode.PINYIN)
            keyboard.updateAuxBarActions(emptyList())
            keyboard.updateStrokeFilter(state, hasPreedit = true)
            assertTrue(keyboard.showsStrokeControls)
            expectHostCleared { keyboard.updateStrokeFilter(state, hasPreedit = false) }
        }
    }
}
