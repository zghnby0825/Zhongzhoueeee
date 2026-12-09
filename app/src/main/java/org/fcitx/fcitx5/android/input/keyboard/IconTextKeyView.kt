/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.keyboard

import android.annotation.SuppressLint
import android.content.Context
import android.view.View
import android.widget.ImageView
import androidx.constraintlayout.widget.ConstraintLayout
import org.fcitx.fcitx5.android.data.theme.Theme

/** A plain text key whose theme icon can replace its label, including numpad keys. */
@SuppressLint("ViewConstructor")
class IconTextKeyView(
    context: Context,
    theme: Theme,
    appearance: KeyDef.Appearance.Text,
    horizontalGapScale: Float = 1f,
    override val themedIconSlot: String,
    override val canWidenIconSlot: Boolean = true
) : TextKeyView(context, theme, appearance, horizontalGapScale) {
    val img = ImageView(context).apply {
        isClickable = false
        isFocusable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        scaleType = ImageView.ScaleType.FIT_CENTER
    }
    internal override val iconLayer = KeyFaceIconLayer(this, img)

    init {
        appearanceView.addView(img, ConstraintLayout.LayoutParams(0, 0).apply {
            startToStart = ConstraintLayout.LayoutParams.PARENT_ID
            endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
            topToTop = ConstraintLayout.LayoutParams.PARENT_ID
            bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
        })
        reapplyIconThemeOverride()
    }

    fun reapplyIconThemeOverride() {
        iconLayer.refresh(beforeMeasurement = true)
    }

    override fun onAppearanceMeasured(width: Int, height: Int): Boolean = iconLayer.measure(width, height)

    override fun updateTheme(newTheme: Theme) {
        super.updateTheme(newTheme)
        iconLayer.refresh(force = false)
    }
}
