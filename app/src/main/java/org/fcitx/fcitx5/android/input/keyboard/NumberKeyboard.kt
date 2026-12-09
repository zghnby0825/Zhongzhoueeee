/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.keyboard

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.Drawable
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.input.picker.PickerWindow
import org.fcitx.fcitx5.android.input.popup.PopupAction
import splitties.views.imageResource

@SuppressLint("ViewConstructor")
class NumberKeyboard(
    context: Context,
    theme: Theme,
) : BaseKeyboard(context, theme, { Layout }, themeKeyGroup = "number") {

    override fun currentLayoutSignature(): String = Name

    // Digit keys can start strokes when the shared preference and composition gates allow it.
    override val supportsStrokeGesture: Boolean get() = true

    companion object {
        const val Name = "Number"

        /**
         * 数字键盘布局：4 行 × 5 键，与自用 fcitx5-android 定制版（vgh）保持一致。
         *
         * 与后者的唯一差别：`+` `-` `*` 沿用 [NumPadKey]（发出对应 keysym），
         * 上滑符号（= / %）通过 [NumPadKey] 新增的 swipe 参数实现；
         * `@` 用 [MacroKey] 直接上屏，因为本仓库的 [SymbolKey] 点按恒发「.」，
         * 只把 symbol 当键帽文字用。
         */
        val Layout: List<List<KeyDef>> = listOf(
            listOf(
                NumPadKey(
                    "+", 0xffab, 23f, 0.15f, KeyDef.Appearance.Variant.Alternative,
                    swipeUpLabel = "=",
                    swipeUp = MacroAction(listOf(MacroStep.Text("=")))
                ),
                NumPadKey("1", 0xffb1, 30f, 0f),
                NumPadKey("2", 0xffb2, 30f, 0f),
                NumPadKey("3", 0xffb3, 30f, 0f),
                BackspaceKey()
            ),
            listOf(
                NumPadKey(
                    "-", 0xffad, 23f, 0.15f, KeyDef.Appearance.Variant.Alternative,
                    swipeUpLabel = "/",
                    swipeUp = MacroAction(listOf(MacroStep.Text("/")))
                ),
                NumPadKey("4", 0xffb4, 30f, 0f),
                NumPadKey("5", 0xffb5, 30f, 0f),
                NumPadKey("6", 0xffb6, 30f, 0f),
                MiniSpaceKey()
            ),
            listOf(
                NumPadKey(
                    "*", 0xffaa, 23f, 0.15f, KeyDef.Appearance.Variant.Alternative,
                    swipeUpLabel = "%",
                    swipeUp = MacroAction(listOf(MacroStep.Text("%")))
                ),
                NumPadKey("7", 0xffb7, 30f, 0f),
                NumPadKey("8", 0xffb8, 30f, 0f),
                NumPadKey("9", 0xffb9, 30f, 0f),
                MacroKey(
                    "@",
                    tap = MacroAction(listOf(MacroStep.Text("@"))),
                    percentWidth = 0.15f,
                    variant = KeyDef.Appearance.Variant.Alternative
                )
            ),
            listOf(
                // 与右侧的 ABC 用同一种外观，避免第四行两个功能键一深一浅。
                LayoutSwitchKey("!?#", PickerWindow.Key.Symbol.name, 0.15f),
                LayoutSwitchKey("ABC", TextKeyboard.Name, 0f),
                NumPadKey("0", 0xffb0, 30f, 0f),
                NumPadKey(".", 0xffae, 23f, 0f, KeyDef.Appearance.Variant.Alternative),
                ReturnKey()
            )
        )
    }

    val backspace: ImageKeyView? by lazy { findKeyViewById<ImageKeyView>(R.id.button_backspace) }
    val space: ImageKeyView? by lazy { findKeyViewById<ImageKeyView>(R.id.button_mini_space) }
    val `return`: ImageKeyView? by lazy { findKeyViewById<ImageKeyView>(R.id.button_return) }

    override fun onReturnDrawableUpdate(returnDrawable: Int) {
        `return`?.img?.imageResource = returnDrawable
    }

    override fun onReturnDrawableOverride(drawable: Drawable?) {
        if (drawable != null) {
            `return`?.img?.setImageDrawable(drawable)
        }
    }

    @SuppressLint("MissingSuperCall")
    override fun onPopupAction(action: PopupAction) {
        // leave empty on purpose to disable popup in NumberKeyboard
    }

}
