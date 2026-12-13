/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.content.Context
import android.view.View
import androidx.recyclerview.widget.RecyclerView
import splitties.dimensions.dp

internal fun themeGridMaxHeight(context: Context): Int {
    val screenHeightDp = context.resources.configuration.screenHeightDp
        .takeIf { it > 0 }
        ?: (context.resources.displayMetrics.heightPixels / context.resources.displayMetrics.density).toInt()
    return (context.dp(screenHeightDp) * 0.45f).toInt()
}

/** Compact grid for choosing a light or dark theme when pairing skins. */
internal class ThemeGridRecyclerView(
    context: Context,
    private val maxHeightPx: Int,
) : RecyclerView(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxHeight = maxHeightPx.coerceAtLeast(0)
        val heightMode = View.MeasureSpec.getMode(heightMeasureSpec)
        val availableHeight = if (heightMode == View.MeasureSpec.UNSPECIFIED) {
            maxHeight
        } else {
            minOf(maxHeight, View.MeasureSpec.getSize(heightMeasureSpec))
        }
        super.onMeasure(
            widthMeasureSpec,
            View.MeasureSpec.makeMeasureSpec(availableHeight, View.MeasureSpec.AT_MOST),
        )
    }
}
