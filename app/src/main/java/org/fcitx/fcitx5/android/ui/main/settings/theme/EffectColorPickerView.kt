/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.content.Context
import android.graphics.Color
import android.widget.LinearLayout
import android.widget.TextView
import org.fcitx.fcitx5.android.R
import kotlin.math.roundToInt

internal class EffectColorPickerView(context: Context, initialColor: Int) : LinearLayout(context) {

    var color = initialColor
        private set

    private val hsv = FloatArray(3).apply { Color.colorToHSV(initialColor, this) }
    private val preview = AlphaPreviewSlider(context).apply {
        contentDescription = context.getString(R.string.key_effect_color_preview)
        setColor(initialColor)
        setAlpha(Color.alpha(initialColor))
        onAlphaChanged = { alpha ->
            color = Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
        }
    }

    init {
        orientation = VERTICAL
        setPadding(dp(24), dp(8), dp(24), dp(8))

        val saturationValue = SaturationValuePickerView(context).apply {
            contentDescription = context.getString(R.string.key_effect_color_saturation_value)
            setHue(hsv[0])
            setSaturation(hsv[1])
            setValue(hsv[2])
            onColorChanged = { saturation, value ->
                hsv[1] = saturation
                hsv[2] = value
                updateColor()
            }
        }
        val hue = HueSliderView(context).apply {
            contentDescription = context.getString(R.string.key_effect_color_hue)
            setHue(hsv[0])
            onHueChanged = { hue ->
                hsv[0] = hue
                saturationValue.setHue(hue)
                updateColor()
            }
        }
        addView(LinearLayout(context).apply {
            addView(saturationValue, LayoutParams(0, dp(176), 1f))
            addView(hue, LayoutParams(dp(48), dp(176)).apply { marginStart = dp(12) })
        }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(
            TextView(context).apply { setText(R.string.key_effect_color_preview) },
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
                bottomMargin = dp(4)
            },
        )
        addView(preview, LayoutParams(LayoutParams.MATCH_PARENT, dp(48)))
    }

    private fun updateColor() {
        color = Color.HSVToColor(Color.alpha(color), hsv)
        preview.setColor(color)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
}
