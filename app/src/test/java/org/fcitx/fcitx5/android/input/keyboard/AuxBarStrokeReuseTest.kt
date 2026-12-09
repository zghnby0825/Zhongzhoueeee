/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.keyboard

import android.graphics.drawable.Drawable
import android.view.MotionEvent
import android.view.View
import androidx.recyclerview.widget.RecyclerView
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.core.AuxBarAction
import org.fcitx.fcitx5.android.core.CandidateTabActionContext
import org.fcitx.fcitx5.android.core.CandidateTabActionTarget
import org.fcitx.fcitx5.android.core.StrokeActionContext
import org.fcitx.fcitx5.android.core.StrokeActionTarget
import org.fcitx.fcitx5.android.core.StrokeFilterState
import org.fcitx.fcitx5.android.core.StrokeOperation
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.data.theme.ThemePreset
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** One renderer for syllables and strokes; only label, action and availability differ. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class AuxBarStrokeReuseTest {
    private val first = StrokeActionContext(31, 1)
    private val next = StrokeActionContext(31, 2)
    private val context get() = RuntimeEnvironment.getApplication()
    private val syllable = AuxBarAction(1, "ni", tabTarget = CandidateTabActionTarget(
        CandidateTabActionContext(31, 9), 1))

    private fun stroke(epoch: StrokeActionContext = first, enabled: Boolean = true) = AuxBarAction(
        -1, "㇐", strokeTarget = StrokeActionTarget(epoch, StrokeOperation.HORIZONTAL),
        accessibilityLabel = "横", enabled = enabled)

    private class Fixture(val owner: AuxBarStrokeReuseTest, position: AuxBarPosition = AuxBarPosition.Left) {
        var state = StrokeFilterState(available = true, context = owner.first)
        val calls = mutableListOf<AuxBarAction>()
        val parent = RecyclerView(owner.context)
        val adapter = AuxBarAdapter(ThemePreset.PixelLight, 3, 4, position, 23f,
            strokeState = { state }) { calls += it }
        val holder = adapter.createViewHolder(parent, 0)
        val view get() = holder.view
        fun bind(value: AuxBarAction) {
            adapter.updateActions(listOf(value))
            adapter.setVerticalItemHeights(intArrayOf(90))
            adapter.bindViewHolder(holder, 0)
            view.measure(View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(90, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, 120, 90)
        }
        fun touch(action: Int, x: Float = 60f, flags: Int = 0, fingers: Int = 1) {
            val properties = Array(fingers) { index -> MotionEvent.PointerProperties().apply { id = index } }
            val coords = Array(fingers) { MotionEvent.PointerCoords().apply {
                this.x = x; y = 40f; pressure = 1f; size = 1f
            } }
            val event = MotionEvent.obtain(0, 20, action, fingers, properties, coords,
                0, 0, 1f, 1f, 0, 0, 0, flags)
            try { view.dispatchTouchEvent(event) } finally { event.recycle() }
        }
    }

    @Test fun strokeAndSyllableUseTheSameHolderTypographyPaddingAndThemeDrawables() {
        val border = ThemeManager.prefs.keyBorder
        val outline = ThemeManager.prefs.keyBorderStroke
        val oldBorder = border.getValue()
        val oldOutline = outline.getValue()
        try {
            for ((keyBorder, keyOutline) in listOf(false to false, true to false, true to true)) {
                border.setValue(keyBorder)
                outline.setValue(keyOutline)
                for (position in listOf(AuxBarPosition.Left, AuxBarPosition.Right, AuxBarPosition.Top, AuxBarPosition.Bottom)) {
                    val f = Fixture(this, position)
                    f.bind(syllable)
                    val label = f.holder.label
                    val fontSize = label.textSize
                    val face = label.typeface
                    val background: Drawable? = f.view.background
                    val foreground: Drawable? = f.view.foreground
                    val padding = listOf(f.view.paddingLeft, f.view.paddingTop, f.view.paddingRight, f.view.paddingBottom)
                    val width = f.view.layoutParams.width
                    val height = f.view.layoutParams.height
                    f.bind(stroke())
                    assertSame(label, f.holder.label)
                    assertEquals("㇐", label.text.toString())
                    assertEquals(fontSize, label.textSize, 0f)
                    assertEquals(face, label.typeface)
                    assertSame(background, f.view.background)
                    assertSame(foreground, f.view.foreground)
                    assertEquals(padding, listOf(f.view.paddingLeft, f.view.paddingTop, f.view.paddingRight, f.view.paddingBottom))
                    assertEquals(width, f.view.layoutParams.width)
                    assertEquals(height, f.view.layoutParams.height)
                    assertEquals("横", f.view.contentDescription)
                    assertEquals(keyBorder, f.view.background != null)
                }
            }
        } finally {
            border.setValue(oldBorder)
            outline.setValue(oldOutline)
        }
    }

    @Test fun strokeClicksDispatchTheirTargetAndRebindingSyllablesKeepsTheTabTarget() {
        val f = Fixture(this)
        f.bind(stroke())
        f.touch(MotionEvent.ACTION_DOWN)
        f.touch(MotionEvent.ACTION_UP)
        assertEquals(listOf(stroke()), f.calls)
        f.bind(syllable)
        assertNull(f.view.contentDescription)
        assertTrue(f.view.performClick())
        assertEquals(listOf(stroke(), syllable), f.calls)
        assertEquals(syllable.tabTarget, f.calls.last().tabTarget)
        assertNull(f.calls.last().strokeTarget)
    }

    @Test fun changedContextBeforeOrAfterRebindCannotRetargetAnOldRelease() {
        for (rebind in listOf(false, true)) {
            val f = Fixture(this)
            f.bind(stroke())
            f.touch(MotionEvent.ACTION_DOWN)
            f.state = f.state.copy(context = next)
            if (rebind) f.bind(stroke(next))
            f.touch(MotionEvent.ACTION_UP)
            f.touch(MotionEvent.ACTION_UP)
            assertTrue(f.calls.isEmpty())
            f.bind(stroke(next))
            f.touch(MotionEvent.ACTION_DOWN)
            f.touch(MotionEvent.ACTION_UP)
            assertEquals(listOf(stroke(next)), f.calls)
        }
    }

    @Test fun cancelOutsideFlaggedAndSecondFingerNeverLeakAnExtraStroke() {
        for (kind in listOf("cancel", "outside", "flagged", "second")) {
            val f = Fixture(this)
            f.bind(stroke())
            f.touch(MotionEvent.ACTION_DOWN)
            when (kind) {
                "cancel" -> f.touch(MotionEvent.ACTION_CANCEL)
                "outside" -> {
                    f.touch(MotionEvent.ACTION_MOVE, x = -1f)
                    f.touch(MotionEvent.ACTION_MOVE)
                }
                "second" -> {
                    f.touch(MotionEvent.ACTION_POINTER_DOWN or
                        (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), fingers = 2)
                    f.touch(MotionEvent.ACTION_POINTER_UP or
                        (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), fingers = 2)
                }
            }
            f.touch(MotionEvent.ACTION_UP,
                flags = if (kind == "flagged") MotionEvent.FLAG_CANCELED else 0)
            f.touch(MotionEvent.ACTION_UP)
            assertTrue(kind, f.calls.isEmpty())
            assertFalse(f.view.isPressed)
            f.touch(MotionEvent.ACTION_DOWN)
            f.touch(MotionEvent.ACTION_UP)
            assertEquals(listOf(stroke()), f.calls)
        }
    }

    @Test fun unavailableThenAvailableBeforeLayoutCannotReviveAPressedStroke() {
        val f = Fixture(this)
        f.bind(stroke())
        f.touch(MotionEvent.ACTION_DOWN)
        f.state = f.state.copy(available = false)
        f.adapter.updateActions(listOf(stroke(enabled = false)))
        f.state = f.state.copy(available = true)
        f.adapter.updateActions(listOf(stroke()))
        f.touch(MotionEvent.ACTION_UP)
        assertTrue(f.calls.isEmpty())
        f.bind(stroke())
        f.touch(MotionEvent.ACTION_DOWN)
        f.touch(MotionEvent.ACTION_UP)
        assertEquals(listOf(stroke()), f.calls)
    }

    @Test fun recycleOrSwitchToSyllablesCancelsResidualStrokeButAllowsFreshInput() {
        for (recycle in listOf(false, true)) {
            val f = Fixture(this)
            f.bind(stroke())
            f.touch(MotionEvent.ACTION_DOWN)
            if (recycle) f.adapter.onViewRecycled(f.holder)
            f.bind(syllable)
            f.touch(MotionEvent.ACTION_UP)
            f.touch(MotionEvent.ACTION_UP)
            assertTrue(f.calls.isEmpty())
            assertTrue(f.view.performClick())
            assertEquals(listOf(syllable), f.calls)
            f.bind(stroke())
            f.touch(MotionEvent.ACTION_DOWN)
            f.touch(MotionEvent.ACTION_UP)
            assertEquals(listOf(syllable, stroke()), f.calls)
        }
    }

    @Test fun heldSyllableCannotBecomeAStrokeBeforeOrAfterRebind() {
        for (rebind in listOf(false, true)) {
            val f = Fixture(this)
            f.bind(syllable)
            f.touch(MotionEvent.ACTION_DOWN)
            if (rebind) f.bind(stroke()) else f.adapter.updateActions(listOf(stroke()))
            f.touch(MotionEvent.ACTION_UP)
            f.touch(MotionEvent.ACTION_UP)
            assertTrue(f.calls.isEmpty())
            f.bind(stroke())
            f.touch(MotionEvent.ACTION_DOWN)
            f.touch(MotionEvent.ACTION_UP)
            assertEquals(listOf(stroke()), f.calls)
        }
    }

    @Test fun sequenceUpdatesDoNotReplaceActionsAndDisabledItemsKeepLabelsAndDescriptions() {
        val f = Fixture(this)
        f.bind(stroke())
        f.touch(MotionEvent.ACTION_DOWN)
        f.state = f.state.copy(sequence = "s")
        assertFalse(f.adapter.updateActions(listOf(stroke())))
        f.touch(MotionEvent.ACTION_UP)
        assertEquals(listOf(stroke()), f.calls)
        f.calls.clear()
        val unavailable = stroke(enabled = false).copy(accessibilityLabel = "横, 结果不全")
        f.state = f.state.copy(available = false)
        f.bind(unavailable)
        assertEquals("㇐", f.holder.label.text.toString())
        assertEquals("横, 结果不全", f.view.contentDescription)
        assertEquals(0.4f, f.view.alpha, 0f)
        assertFalse(f.view.isEnabled)
        f.view.performClick()
        assertTrue(f.calls.isEmpty())
    }
}
