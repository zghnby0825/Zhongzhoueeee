/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.keyboard

import android.content.Context
import android.content.res.Configuration
import android.graphics.drawable.InsetDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.widget.LinearLayout
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.StrokeActionTarget
import org.fcitx.fcitx5.android.core.StrokeFilterState
import org.fcitx.fcitx5.android.core.StrokeOperation
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.AutoScaleTextView
import org.fcitx.fcitx5.android.input.font.FontProviders
import org.fcitx.fcitx5.android.input.strokeSequenceGlyphs
import org.fcitx.fcitx5.android.utils.pressHighlightDrawable
import splitties.dimensions.dp

/** Shared ordinary/expanded renderer. No syllable IDs, candidate indexes, or local sequence. */
class StrokeFilterBar(
    context: Context,
    private val theme: Theme,
    vertical: Boolean,
    private val style: Style = Style.AUXILIARY,
    private val keyTextSize: Float = 16f,
    private val dispatch: (StrokeActionTarget) -> Unit
) : LinearLayout(context) {
    enum class Style { AUXILIARY, EXPANDED, ABOVE_PREEDIT }

    private var state = StrokeFilterState()
    private val controls = linkedMapOf<StrokeOperation, AutoScaleTextView>()
    private val cancelTouches = mutableListOf<() -> Unit>()
    private val operations = listOf(
        StrokeOperation.HORIZONTAL to R.string.stroke_filter_horizontal,
        StrokeOperation.VERTICAL to R.string.stroke_filter_vertical,
        StrokeOperation.LEFT_FALLING to R.string.stroke_filter_left_falling,
        StrokeOperation.DOT to R.string.stroke_filter_dot,
        StrokeOperation.TURN to R.string.stroke_filter_turn
    )
    private val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    private val horizontalMargin = if (style == Style.AUXILIARY) dp(
        (if (landscape) ThemeManager.prefs.keyHorizontalMarginLandscape
        else ThemeManager.prefs.keyHorizontalMargin).getValue()
    ) else 0
    private val verticalMargin = if (style == Style.AUXILIARY) dp(
        (if (landscape) ThemeManager.prefs.keyVerticalMarginLandscape
        else ThemeManager.prefs.keyVerticalMargin).getValue()
    ) else 0
    private val horizontalPadding = when (style) {
        Style.AUXILIARY -> horizontalMargin + if (vertical) 0 else dp(12)
        Style.EXPANDED -> 0
        Style.ABOVE_PREEDIT -> dp(8)
    }

    init {
        orientation = if (vertical) VERTICAL else HORIZONTAL
        // Keep a second finger in the same stream so it cancels rather than starts another key.
        isMotionEventSplittingEnabled = false
        background = null
        operations.forEach { (operation, _) ->
            val params = when {
                style == Style.ABOVE_PREEDIT -> LayoutParams(
                    LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT
                ).apply {
                    // Keep natural width, but let all five shrink together in a narrow host.
                    weight = if (vertical) 0f else 1f
                    topMargin = dp(2)
                    bottomMargin = dp(2)
                    marginEnd = dp(4)
                }
                style == Style.EXPANDED -> if (vertical) {
                    LayoutParams(LayoutParams.MATCH_PARENT, dp(36))
                } else {
                    LayoutParams(0, dp(36), 1f)
                }
                // In a vertical auxiliary ScrollView, keep a natural minimum for every
                // category. Weight still fills a roomy viewport with five equal slots;
                // WRAP_CONTENT prevents an UNSPECIFIED short viewport collapsing the rows.
                vertical -> LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, 1f)
                else -> LayoutParams(0, LayoutParams.MATCH_PARENT, 1f)
            }
            addView(button(operation), params)
        }
        bind(state)
    }

    private fun button(operation: StrokeOperation): AutoScaleTextView =
        AutoScaleTextView(context).apply {
            scaleMode = AutoScaleTextView.Mode.Proportional
            gravity = Gravity.CENTER
            isSingleLine = true
            // TextView's single-line transformation reapplies its own empty backing text.
            // Assign the AutoScaleTextView glyph afterwards so it is not cleared again.
            text = strokeSequenceGlyphs(operation.code)
            setPadding(horizontalPadding, verticalMargin, horizontalPadding, verticalMargin)
            setTextColor(if (style == Style.EXPANDED) theme.candidateTextColor else theme.keyTextColor)
            isFocusable = false
            background = null
            foreground = if (style == Style.AUXILIARY) {
                InsetDrawable(pressHighlightDrawable(theme.keyPressHighlightColor),
                    horizontalMargin, verticalMargin, horizontalMargin, verticalMargin)
            } else {
                pressHighlightDrawable(theme.keyPressHighlightColor)
            }
            // Capture on DOWN, not on release: a new composition must never inherit an old tap.
            // Complete touch clicks synchronously so a cancelled stream cannot fall back to
            // the accessibility/non-touch click path with the newest context.
            var pressedTarget: StrokeActionTarget? = null
            var touching = false
            val cancelTouch = {
                touching = false
                pressedTarget = null
                isPressed = false
            }
            cancelTouches += cancelTouch
            setOnClickListener {
                val target = if (touching) pressedTarget else StrokeActionTarget(state.context, operation)
                if (isEnabled && target != null) dispatch(target)
            }
            setOnTouchListener { _, event ->
                val inside = event.x >= 0 && event.x < width && event.y >= 0 && event.y < height
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        touching = true
                        pressedTarget = StrokeActionTarget(state.context, operation)
                            .takeIf { isEnabled && inside && event.pointerCount == 1 }
                        isPressed = pressedTarget != null
                    }
                    MotionEvent.ACTION_MOVE -> if (!inside || event.pointerCount != 1) {
                        pressedTarget = null
                        isPressed = false
                    }
                    MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN,
                    MotionEvent.ACTION_POINTER_UP -> cancelTouch()
                    MotionEvent.ACTION_UP -> {
                        if (touching && pressedTarget != null && inside && event.pointerCount == 1 &&
                            (event.flags and MotionEvent.FLAG_CANCELED) == 0) {
                            performClick()
                        }
                        cancelTouch()
                    }
                }
                true
            }
            controls[operation] = this
        }

    override fun onDetachedFromWindow() {
        cancelTouches.forEach { it() }
        super.onDetachedFromWindow()
    }

    fun bind(value: StrokeFilterState) {
        state = value
        if (!value.available) cancelTouches.forEach { it() }
        val warning = if (value.truncated) ", " + context.getString(R.string.stroke_filter_truncated) else ""
        operations.forEach { (operation, label) ->
            val button = controls.getValue(operation)
            button.contentDescription = context.getString(label) + warning
            button.isEnabled = value.available
            button.alpha = if (value.available) 1f else 0.4f
            when (style) {
                Style.EXPANDED -> button.textSize = 16f
                Style.AUXILIARY -> {
                    button.textSize = FontProviders.getFontSize("key_main_font", keyTextSize)
                    button.setFontTypeFace("key_main_font")
                }
                Style.ABOVE_PREEDIT -> {
                    button.textSize = FontProviders.getFontSize("preedit_font", 16f)
                    button.setFontTypeFace("preedit_font")
                }
            }
        }
    }
}
