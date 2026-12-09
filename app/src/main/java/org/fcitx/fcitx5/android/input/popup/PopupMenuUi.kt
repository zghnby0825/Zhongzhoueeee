/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.popup

import android.content.Context
import android.graphics.Rect
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.input.AutoScaleTextView
import org.fcitx.fcitx5.android.input.font.FontProviders
import org.fcitx.fcitx5.android.input.keyboard.KeyDef
import splitties.dimensions.dp
import splitties.resources.drawable
import splitties.views.dsl.core.add
import splitties.views.dsl.core.horizontalLayout
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.lParams
import splitties.views.imageDrawable
import kotlin.math.floor

class PopupMenuUi(
    ctx: Context,
    theme: Theme,
    outerBounds: Rect,
    triggerBounds: Rect,
    onDismissSelf: PopupContainerUi.() -> Unit = {},
    private val items: Array<KeyDef.Popup.Menu.Item>
) : PopupContainerUi(ctx, theme, outerBounds, triggerBounds, onDismissSelf) {

    private val columnCount = items.size
    private val keyWidth = columnWidth(columnCount)
    private val focusColumn = initialColumn(columnCount, keyWidth)

    override val offsetX = cardOffsetX(columnCount, keyWidth, focusColumn)
    override val offsetY = -cardGap - optionHeight

    private val columnOrder = createColumnOrder(columnCount, focusColumn)
    private var focusedIndex = columnOrder[focusColumn]

    private val keyViews: List<View> = items.map { item ->
        if (item.icon == 0) AutoScaleTextView(ctx).apply {
            text = item.label
            contentDescription = item.label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, FontProviders.getFontSize("popup_key_font", 20f))
            setFontTypeFace("popup_key_font")
            scaleMode = AutoScaleTextView.Mode.Proportional
            setPadding(dp(6), 0, dp(6), 0)
            setTextColor(theme.popupTextColor)
        } else imageView {
            contentDescription = item.label
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            imageDrawable = drawable(item.icon)?.mutate()?.apply { setTint(theme.popupTextColor) }
        }
    }

    init {
        setFocused(focusedIndex, true)
    }

    override val root = horizontalLayout {
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        styleCard()
        for (index in columnOrder) {
            add(keyViews[index], lParams(keyWidth, optionHeight))
        }
    }

    private fun setFocused(index: Int, focused: Boolean) {
        val view = keyViews[index]
        view.background = if (focused) optionHighlight() else null
        val color = if (focused) theme.accentKeyTextColor else theme.popupTextColor
        when (view) {
            is AutoScaleTextView -> view.setTextColor(color)
            is ImageView -> view.drawable?.setTint(color)
        }
    }

    override fun onChangeFocus(x: Float, y: Float): Boolean {
        val column = floor(x / keyWidth).toInt()
        if (column < -2 || column > columnCount + 1) {
            onDismissSelf(this)
            return true
        }
        val next = columnOrder[limitIndex(column, columnCount)]
        if (next != focusedIndex) {
            setFocused(focusedIndex, false)
            setFocused(next, true)
            focusedIndex = next
        }
        return false
    }

    override fun onTrigger() = items[focusedIndex].action
}
