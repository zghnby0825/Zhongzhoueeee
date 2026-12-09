/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.keyboard

import android.content.Context
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.StrokeActionContext
import org.fcitx.fcitx5.android.core.StrokeActionTarget
import org.fcitx.fcitx5.android.core.StrokeFilterState
import org.fcitx.fcitx5.android.core.StrokeOperation
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.data.theme.ThemePreset
import org.fcitx.fcitx5.android.input.AutoScaleTextView
import org.fcitx.fcitx5.android.input.candidates.expanded.CandidateTabActionsAdapter
import org.fcitx.fcitx5.android.input.font.FontProviderApi
import org.fcitx.fcitx5.android.input.font.FontProviders
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import splitties.dimensions.dp

/** Focused widget/source regressions; no native engine or keyboard construction is needed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 28], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class StrokeFilterBarStyleTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val theme = ThemePreset.MaterialLight
    private val first = StrokeActionContext(21, 8)
    private val next = StrokeActionContext(22, 1)
    private val glyphs = listOf("㇐", "㇑", "㇓", "㇔", "㇖")
    private val operations = listOf(StrokeOperation.HORIZONTAL, StrokeOperation.VERTICAL,
        StrokeOperation.LEFT_FALLING, StrokeOperation.DOT, StrokeOperation.TURN)
    private val descriptions = listOf(R.string.stroke_filter_horizontal, R.string.stroke_filter_vertical,
        R.string.stroke_filter_left_falling, R.string.stroke_filter_dot, R.string.stroke_filter_turn)

    @Test fun everyStyleHasOnlyFiveGlyphsAndNoPersistentBackgroundEvenWithKeyBorders() = fixture {
        val border = ThemeManager.prefs.keyBorder
        val oldBorder = border.getValue()
        try {
            for (borderEnabled in listOf(false, true)) {
                border.setValue(borderEnabled)
                for (style in StrokeFilterBar.Style.values()) {
                    val bar = StrokeFilterBar(context, theme, style != StrokeFilterBar.Style.ABOVE_PREEDIT, style) {}
                    val keys = buttons(bar)
                    assertEquals("$style must have glyphs immediately after construction",
                        glyphs, keys.map { it.text.toString() })
                    bar.bind(StrokeFilterState("hs", true, false, first))
                    assertEquals(glyphs, keys.map { it.text.toString() })
                    assertEquals(descriptions.map(context::getString), keys.map { it.contentDescription.toString() })
                    assertNull(bar.background)
                    assertFalse(bar.isClickable)
                    keys.forEach { key ->
                        assertTrue(key.isClickable)
                        assertTrue(key.isEnabled)
                        assertEquals(1, key.maxLines)
                        assertEquals(AutoScaleTextView.Mode.Proportional, key.scaleMode)
                        assertNull(key.background)
                        val feedback = key.foreground.let { if (it is InsetDrawable) it.drawable else it }
                        assertTrue(feedback is StateListDrawable)
                        requireNotNull(feedback)
                        feedback.state = intArrayOf()
                        assertNull("No drawable is painted while idle", feedback.current)
                        feedback.state = intArrayOf(android.R.attr.state_pressed)
                        assertEquals(theme.keyPressHighlightColor, (feedback.current as ColorDrawable).color)
                        feedback.state = intArrayOf()
                        assertNull(feedback.current)
                    }
                }
            }
        } finally { border.setValue(oldBorder) }
    }

    @Test fun expandedMatchesTheSyllableLabelSizeColorAndThirtySixDpRows() = fixture {
        val syllable = CandidateTabActionsAdapter.TabActionUi(context, theme)
        val reference = syllable.root.getChildAt(0) as AutoScaleTextView
        val bar = StrokeFilterBar(context, theme, true, StrokeFilterBar.Style.EXPANDED, keyTextSize = 32f) {}
        layout(bar, context.dp(60), context.dp(240))
        buttons(bar).forEachIndexed { index, key ->
            assertEquals(reference.textSize, key.textSize, 0.01f)
            assertEquals(16f * context.resources.displayMetrics.scaledDensity, key.textSize, 0.01f)
            assertEquals(reference.currentTextColor, key.currentTextColor)
            assertEquals(reference.typeface, key.typeface)
            assertEquals(reference.layoutParams.height, key.height)
            assertEquals(context.dp(36), key.height)
            assertEquals(index * context.dp(36), key.top)
            assertEquals(bar.width, key.width)
            assertEquals(0, key.paddingLeft)
            assertEquals(0, key.paddingTop)
        }
    }

    @Test fun shortExpandedViewportCanScrollToTheFifthPlainItem() = fixture {
        val bar = StrokeFilterBar(context, theme, true, StrokeFilterBar.Style.EXPANDED) {}
        val scroll = ScrollView(context).apply {
            addView(bar, android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        layout(scroll, context.dp(60), context.dp(72))
        assertEquals(context.dp(180), bar.height)
        assertTrue(scroll.canScrollVertically(1))
        scroll.scrollTo(0, bar.height)
        assertEquals(bar.height - scroll.height, scroll.scrollY)
        val last = buttons(bar).last()
        assertTrue(last.bottom - scroll.scrollY <= scroll.height)
        assertNull(last.background)
    }

    @Test fun auxiliaryUsesLayoutFontSizeConfiguredMarginsAndOneRowOrFiveEqualSlots() = fixture {
        for (orientation in listOf(Configuration.ORIENTATION_PORTRAIT, Configuration.ORIENTATION_LANDSCAPE)) {
            val cfg = Configuration(context.resources.configuration).apply { this.orientation = orientation }
            val ctx = context.createConfigurationContext(cfg)
            val prefs = ThemeManager.prefs
            val landscape = orientation == Configuration.ORIENTATION_LANDSCAPE
            val h = ctx.dp((if (landscape) prefs.keyHorizontalMarginLandscape else prefs.keyHorizontalMargin).getValue())
            val v = ctx.dp((if (landscape) prefs.keyVerticalMarginLandscape else prefs.keyVerticalMargin).getValue())
            for (vertical in listOf(false, true)) {
                val bar = StrokeFilterBar(ctx, theme, vertical, keyTextSize = 25f) {}
                val width = ctx.dp(if (vertical) 72 else 400)
                val height = ctx.dp(if (vertical) 250 else 48)
                layout(bar, width, height)
                val keys = buttons(bar)
                assertEquals(if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL, bar.orientation)
                assertEquals(if (vertical) height else width, keys.sumOf { if (vertical) it.height else it.width })
                assertTrue(keys.all { it.width > 0 && it.height > 0 })
                keys.forEach { key ->
                    assertEquals(25f * ctx.resources.displayMetrics.scaledDensity, key.textSize, 0.01f)
                    assertEquals(Typeface.MONOSPACE, key.typeface)
                    assertEquals("key_main_font", key.fontKey)
                    assertEquals(theme.keyTextColor, key.currentTextColor)
                    assertEquals(h + if (vertical) 0 else ctx.dp(12), key.paddingLeft)
                    assertEquals(key.paddingLeft, key.paddingRight)
                    assertEquals(v, key.paddingTop)
                    assertEquals(v, key.paddingBottom)
                    if (vertical) {
                        assertEquals(width, key.width)
                        assertTrue(kotlin.math.abs(key.height - height / 5) <= 1)
                    } else {
                        assertEquals(0, key.top)
                        assertEquals(height, key.height)
                    }
                }
            }
        }
    }

    @Test fun abovePreeditUsesItsFontEightDpPaddingAndNaturalSingleRowHeight() = fixture {
        val bar = StrokeFilterBar(context, theme, false, StrokeFilterBar.Style.ABOVE_PREEDIT) {}
        bar.measure(View.MeasureSpec.makeMeasureSpec(context.dp(500), View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        bar.layout(0, 0, bar.measuredWidth, bar.measuredHeight)
        assertEquals(LinearLayout.HORIZONTAL, bar.orientation)
        val keys = buttons(bar)
        keys.forEach { key ->
            assertEquals(21f * context.resources.displayMetrics.scaledDensity, key.textSize, 0.01f)
            assertEquals(Typeface.SERIF, key.typeface)
            assertEquals("preedit_font", key.fontKey)
            assertEquals(theme.keyTextColor, key.currentTextColor)
            assertEquals(context.dp(8), key.paddingLeft)
            assertEquals(context.dp(8), key.paddingRight)
            assertEquals(0, key.paddingTop)
            assertEquals(0, key.paddingBottom)
            val params = key.layoutParams as LinearLayout.LayoutParams
            assertEquals(LinearLayout.LayoutParams.WRAP_CONTENT, params.height)
            assertEquals(context.dp(2), params.topMargin)
            assertEquals(context.dp(2), params.bottomMargin)
            assertEquals(context.dp(4), params.marginEnd)
        }
        assertEquals(keys.first().height + context.dp(2) * 2, bar.height)
        assertTrue(bar.height < context.dp(76))
        assertEquals(1, keys.map { it.top }.distinct().size)
        assertTrue(keys.last().right <= bar.width)
        // A narrower host must keep all five in one row, not clip away the final category.
        layout(bar, context.dp(160), bar.height)
        assertTrue(keys.all { it.width > 0 && it.right <= bar.width })
        assertEquals(1, keys.map { it.top }.distinct().size)
    }

    @Test fun configuredFontsRefreshOnBindWithoutReplacingControls() = fixture {
        val auxiliary = StrokeFilterBar(context, theme, false, keyTextSize = 25f) {}
        val above = StrokeFilterBar(context, theme, false, StrokeFilterBar.Style.ABOVE_PREEDIT) {}
        val oldAuxiliary = buttons(auxiliary)
        val oldAbove = buttons(above)
        installFonts(mainSize = 31f, preeditSize = 27f, main = Typeface.SERIF, preedit = Typeface.MONOSPACE)
        listOf(auxiliary, above).forEach { it.bind(StrokeFilterState("hs", true, false, first)) }
        buttons(auxiliary).forEachIndexed { index, key ->
            assertSame(oldAuxiliary[index], key)
            assertEquals(glyphs[index], key.text.toString())
            assertEquals(31f * context.resources.displayMetrics.scaledDensity, key.textSize, 0.01f)
            assertEquals(Typeface.SERIF, key.typeface)
        }
        buttons(above).forEachIndexed { index, key ->
            assertSame(oldAbove[index], key)
            assertEquals(glyphs[index], key.text.toString())
            assertEquals(27f * context.resources.displayMetrics.scaledDensity, key.textSize, 0.01f)
            assertEquals(Typeface.MONOSPACE, key.typeface)
        }
    }

    @Test fun bindOnlyEnablesFiveCategoriesAndKeepsTruncationInAccessibleDescriptions() = fixture {
        val calls = mutableListOf<StrokeActionTarget>()
        val bar = StrokeFilterBar(context, theme, true) { calls += it }
        val keys = buttons(bar)
        for (sequence in listOf("", "hspnz")) {
            bar.bind(StrokeFilterState(sequence, false, true, first))
            assertEquals(View.VISIBLE, bar.visibility)
            keys.forEachIndexed { index, key ->
                assertFalse(key.isEnabled)
                assertEquals(0.4f, key.alpha, 0f)
                assertEquals(glyphs[index], key.text.toString())
                assertTrue(key.contentDescription.toString().startsWith(context.getString(descriptions[index])))
                assertTrue(key.contentDescription.toString().contains(context.getString(R.string.stroke_filter_truncated)))
                key.performClick()
            }
        }
        assertTrue(calls.isEmpty())
        bar.bind(StrokeFilterState("", true, false, next))
        buttons(bar).forEachIndexed { index, key ->
            assertSame(keys[index], key)
            assertTrue(key.isEnabled)
            assertEquals(1f, key.alpha, 0f)
            assertEquals(context.getString(descriptions[index]), key.contentDescription)
            key.performClick()
        }
        assertEquals(operations.map { StrokeActionTarget(next, it) }, calls)
    }

    @Test fun heldTapKeepsDownContextButAccessibilityUsesCurrentContext() = fixture {
        val calls = mutableListOf<StrokeActionTarget>()
        val bar = StrokeFilterBar(context, theme, false) { calls += it }
        layout(bar, 500, 80)
        bar.bind(StrokeFilterState("", true, false, first))
        val key = buttons(bar).first()
        val touch = Touch(key)
        touch.send(MotionEvent.ACTION_DOWN)
        assertTrue(key.isPressed)
        bar.bind(StrokeFilterState("h", true, false, next))
        touch.send(MotionEvent.ACTION_UP)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(StrokeActionTarget(first, StrokeOperation.HORIZONTAL)), calls)
        assertFalse(key.isPressed)
        key.performClick()
        assertEquals(StrokeActionTarget(next, StrokeOperation.HORIZONTAL), calls.last())
        assertEquals(2, calls.size)
    }

    @Test fun cancelledMovedOutDisabledAndFlaggedTouchesNeverSendAReplacementEpoch() = fixture {
        for (cancellation in listOf("cancel", "outside", "disabled", "flagged")) {
            val calls = mutableListOf<StrokeActionTarget>()
            val bar = StrokeFilterBar(context, theme, false) { calls += it }
            layout(bar, 500, 80)
            bar.bind(StrokeFilterState("", true, false, first))
            val key = buttons(bar).first()
            val touch = Touch(key)
            touch.send(MotionEvent.ACTION_DOWN)
            when (cancellation) {
                "cancel" -> touch.send(MotionEvent.ACTION_CANCEL)
                "outside" -> {
                    touch.send(MotionEvent.ACTION_MOVE, x = -1f)
                    touch.send(MotionEvent.ACTION_MOVE)
                }
                "disabled" -> bar.bind(StrokeFilterState("h", false, false, first))
                "flagged" -> Unit
            }
            bar.bind(StrokeFilterState("", true, false, next))
            touch.send(MotionEvent.ACTION_UP,
                flags = if (cancellation == "flagged") MotionEvent.FLAG_CANCELED else 0)
            touch.send(MotionEvent.ACTION_UP) // Stray release cannot become a non-touch click.
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(cancellation, calls.isEmpty())
            assertFalse(key.isPressed)
            touch.send(MotionEvent.ACTION_DOWN)
            touch.send(MotionEvent.ACTION_UP)
            assertEquals(listOf(StrokeActionTarget(next, StrokeOperation.HORIZONTAL)), calls)
        }
    }

    @Test fun secondFingerOverAnotherCategoryCancelsTheWholeTouchStream() = fixture {
        val calls = mutableListOf<StrokeActionTarget>()
        val bar = StrokeFilterBar(context, theme, false) { calls += it }
        layout(bar, 500, 80)
        bar.bind(StrokeFilterState("", true, false, first))
        assertFalse(bar.isMotionEventSplittingEnabled)
        val touch = Touch(bar)
        touch.send(MotionEvent.ACTION_DOWN, x = 50f)
        touch.send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            x = 50f, fingers = 2)
        bar.bind(StrokeFilterState("", true, false, next))
        touch.send(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            x = 50f, fingers = 2)
        touch.send(MotionEvent.ACTION_UP, x = 50f)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(calls.isEmpty())
        assertTrue(buttons(bar).none { it.isPressed })
        touch.send(MotionEvent.ACTION_DOWN, x = 50f)
        touch.send(MotionEvent.ACTION_UP, x = 50f)
        assertEquals(listOf(StrokeActionTarget(next, StrokeOperation.HORIZONTAL)), calls)
    }

    private fun buttons(bar: StrokeFilterBar): List<AutoScaleTextView> {
        assertEquals("No heading, sequence row, undo or clear controls", 5, bar.childCount)
        return (0 until bar.childCount).map { bar.getChildAt(it) as AutoScaleTextView }
    }

    private fun layout(view: View, width: Int, height: Int) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, width, height)
    }

    private fun fixture(block: () -> Unit) {
        val originalFonts = FontProviders.provider
        try {
            installFonts()
            block()
        } finally { FontProviders.provider = originalFonts }
    }

    private fun installFonts(
        mainSize: Float? = null,
        preeditSize: Float = 21f,
        main: Typeface = Typeface.MONOSPACE,
        preedit: Typeface = Typeface.SERIF
    ) {
        FontProviders.provider = object : FontProviderApi {
            override fun clearCache() {}
            override val fontTypefaceMap = mutableMapOf<String, Typeface?>(
                "key_main_font" to main, "preedit_font" to preedit, "font" to Typeface.MONOSPACE)
            override val fontSizeMap = mutableMapOf("preedit_font" to preeditSize).apply {
                mainSize?.let { put("key_main_font", it) }
            }
        }
    }

    private class Touch(private val view: View) {
        private var down = 0L

        fun send(action: Int, x: Float = view.width / 2f, y: Float = view.height / 2f,
                 fingers: Int = 1, flags: Int = 0) {
            val now = SystemClock.uptimeMillis()
            if (action == MotionEvent.ACTION_DOWN) down = now
            val properties = Array(fingers) { index ->
                MotionEvent.PointerProperties().apply {
                    id = index
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                }
            }
            val coordinates = Array(fingers) { index ->
                MotionEvent.PointerCoords().apply {
                    this.x = x + index * 100f
                    this.y = y
                    pressure = 1f
                    size = 1f
                }
            }
            val event = MotionEvent.obtain(down, now, action, fingers, properties, coordinates,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, flags)
            try { view.dispatchTouchEvent(event) } finally { event.recycle() }
        }
    }
}
