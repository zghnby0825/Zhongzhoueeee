/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 TigerClaw Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.utils.settingsColor
import splitties.dimensions.dp

/**
 * 主题页统一风格的卡片式选项弹窗：带圆角暖底图标、加粗主标题、清晰副说明与点击水波纹。
 */
internal object ThemeActionSheetDialog {

    data class Option(
        val title: String,
        val subtitle: String,
        @DrawableRes val iconRes: Int,
        val onClick: () -> Unit,
    )

    fun show(context: Context, title: String, options: List<Option>) {
        var dialogRef: androidx.appcompat.app.AlertDialog? = null
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(18), context.dp(10), context.dp(18), context.dp(4))
        }

        val softBgColor = context.settingsColor(com.google.android.material.R.attr.colorSecondaryContainer)
        val accentColor = context.settingsColor(android.R.attr.colorAccent)
        val inkColor = context.settingsColor(com.google.android.material.R.attr.colorOnSurface)
        val mutedColor = context.settingsColor(com.google.android.material.R.attr.colorOnSurfaceVariant)
        val surfaceColor = context.settingsColor(com.google.android.material.R.attr.colorSurfaceContainerHigh)

        options.forEachIndexed { index, option ->
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
                background = RippleDrawable(
                    ColorStateList.valueOf(softBgColor),
                    GradientDrawable().apply {
                        cornerRadius = context.dp(14).toFloat()
                        setColor(surfaceColor)
                    },
                    null,
                )
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    dialogRef?.dismiss()
                    option.onClick()
                }
            }

            val iconBox = ImageView(context).apply {
                setImageResource(option.iconRes)
                imageTintList = ColorStateList.valueOf(accentColor)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(context.dp(8), context.dp(8), context.dp(8), context.dp(8))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = context.dp(10).toFloat()
                    setColor(softBgColor)
                }
            }

            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(context).apply {
                    text = option.title
                    textSize = 15f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(inkColor)
                })
                addView(TextView(context).apply {
                    text = option.subtitle
                    textSize = 12f
                    setTextColor(mutedColor)
                    setPadding(0, context.dp(2), 0, 0)
                })
            }

            val chevron = TextView(context).apply {
                text = "›"
                textSize = 20f
                setTextColor(mutedColor)
                setPadding(context.dp(6), 0, 0, 0)
            }

            card.addView(
                iconBox,
                LinearLayout.LayoutParams(context.dp(38), context.dp(38)).apply {
                    marginEnd = context.dp(12)
                },
            )
            card.addView(textCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            card.addView(chevron)

            container.addView(
                card,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    if (index > 0) topMargin = context.dp(8)
                },
            )
        }

        dialogRef = MaterialAlertDialogBuilder(context)
            .setTitle(title)
            .setView(container)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialogRef.show()
    }
}
