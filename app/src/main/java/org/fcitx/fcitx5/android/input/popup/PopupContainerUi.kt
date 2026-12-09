/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.popup

import android.content.Context
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.view.View
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.input.keyboard.KeyAction
import splitties.dimensions.dp
import splitties.views.dsl.core.Ui
import kotlin.math.roundToInt

abstract class PopupContainerUi(
    final override val ctx: Context,
    val theme: Theme,
    val outerBounds: Rect,
    val triggerBounds: Rect,
    val onDismissSelf: PopupContainerUi.() -> Unit
) : Ui {

    /**
     * Popup container view
     */
    abstract override val root: View

    /**
     * Offset on X axis to put this [PopupKeyboardUi] relative to popup trigger view [triggerBounds]
     */
    abstract val offsetX: Int

    /**
     * Offset on Y axis to put this [PopupKeyboardUi] relative to popup trigger view [triggerBounds]
     */
    abstract val offsetY: Int

    protected val cardGap = ctx.dp(7)
    protected val optionHeight = ctx.dp(48)

    protected fun columnWidth(columnCount: Int): Int =
        minOf(triggerBounds.width().coerceIn(ctx.dp(40), ctx.dp(64)),
            (outerBounds.width() / columnCount).coerceAtLeast(1))

    protected fun initialColumn(columnCount: Int, width: Int): Int {
        val firstCenter = outerBounds.left + width / 2
        val lastCenter = outerBounds.right - (columnCount * width - width / 2)
        val min = ((triggerBounds.centerX() - lastCenter + width - 1) / width).coerceIn(0, columnCount - 1)
        val max = ((triggerBounds.centerX() - firstCenter) / width).coerceIn(min, columnCount - 1)
        return ((columnCount - 1) / 2).coerceIn(min, max)
    }

    protected fun cardOffsetX(columnCount: Int, width: Int, focus: Int): Int =
        (triggerBounds.centerX() - width / 2 - width * focus)
            .coerceIn(outerBounds.left, (outerBounds.right - columnCount * width).coerceAtLeast(outerBounds.left)) -
            triggerBounds.left

    protected fun View.styleCard() {
        background = GradientDrawable().apply {
            setColor(theme.popupBackgroundColor)
            cornerRadius = ctx.dp(14f)
        }
        elevation = ctx.dp(4f)
    }

    protected fun optionHighlight() = InsetDrawable(
        GradientDrawable().apply {
            setColor(theme.accentKeyBackgroundColor)
            cornerRadius = ctx.dp(10f)
        },
        ctx.dp(3)
    )

    /**
     * column order priority: center, right, left. eg.
     * ```
     * | 6 | 4 | 2 | 0 | 1 | 3 | 5 |
     * ```
     * in case free space is not enough in right (left), just skip that cell. eg.
     * ```
     *    | 3 | 2 | 1 | 0 |(no free space)
     * (no free space)| 0 | 1 | 2 | 3 |
     * ```
     */
    fun createColumnOrder(columnCount: Int, initialFocus: Int) = IntArray(columnCount).also {
        var order = 0
        it[initialFocus] = order++
        for (i in 1 until columnCount * 2) {
            val sign = if (i % 2 == 0) -1 else 1
            val delta = (i / 2f).roundToInt()
            val nextColumn = initialFocus + sign * delta
            if (nextColumn < 0 || nextColumn >= columnCount) continue
            it[nextColumn] = order++
        }
    }

    fun changeFocus(x: Float, y: Float): Boolean {
        return onChangeFocus(x - offsetX, y - offsetY)
    }

    /**
     * Handle focus change of this [PopupKeyboardUi].
     * [x], [y] axis are relative to container itself.
     *
     * @return Whether the gesture should be consumed, ie. no more gesture events should
     * be dispatched to the trigger view.
     */
    abstract fun onChangeFocus(x: Float, y: Float): Boolean

    abstract fun onTrigger(): KeyAction?

    companion object {
        fun limitIndex(i: Int, limit: Int) = if (i < 0) 0 else if (i >= limit) limit - 1 else i
    }
}
