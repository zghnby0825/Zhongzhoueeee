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

internal fun themeGridHeightAfterActionPanelExpansion(
    maxGridHeightPx: Int,
    visibleActionPanelHeightPx: Int,
    desiredActionPanelHeightPx: Int,
): Int = (maxGridHeightPx - (desiredActionPanelHeightPx - visibleActionPanelHeightPx).coerceAtLeast(0))
    .coerceAtLeast(0)

/** Caps the custom dialog content so its title and action row remain inside short windows. */
internal class ThemeGridRecyclerView(
    context: Context,
    maxHeightPx: Int,
) : RecyclerView(context) {
    private var maxHeightPx = maxHeightPx.coerceAtLeast(0)

    fun updateMaxHeight(heightPx: Int) {
        val nextMaxHeight = heightPx.coerceAtLeast(0)
        if (maxHeightPx == nextMaxHeight) return
        maxHeightPx = nextMaxHeight
        requestLayout()
    }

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
