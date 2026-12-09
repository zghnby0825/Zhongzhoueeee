/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "mdpi")
class ThemeGridHeightLimitTest {
    @Test
    fun gridGivesTheActionPanelOnlyItsMissingHeight() {
        assertEquals(
            354,
            themeGridHeightAfterActionPanelExpansion(
                maxGridHeightPx = 505,
                visibleActionPanelHeightPx = 209,
                desiredActionPanelHeightPx = 360,
            ),
        )
        assertEquals(
            354,
            themeGridHeightAfterActionPanelExpansion(
                maxGridHeightPx = 505,
                visibleActionPanelHeightPx = 209,
                desiredActionPanelHeightPx = 360,
            ),
        )
    }

    @Test
    fun gridHeightNeverBecomesNegativeWhenActionsNeedMoreSpaceThanTheGridHas() {
        assertEquals(
            0,
            themeGridHeightAfterActionPanelExpansion(
                maxGridHeightPx = 80,
                visibleActionPanelHeightPx = 90,
                desiredActionPanelHeightPx = 240,
            ),
        )
    }

    @Test
    fun largeThemeGridStaysScrollableWithinTheDialogHeightLimit() {
        val context = RuntimeEnvironment.getApplication()
        val grid = ThemeGridRecyclerView(context, maxHeightPx = 280).apply {
            layoutManager = GridLayoutManager(context, 2)
            adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                override fun getItemCount() = 24

                override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
                    object : RecyclerView.ViewHolder(View(parent.context).apply {
                        layoutParams = RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            120,
                        )
                    }) {}

                override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = Unit
            }
        }

        for (heightMode in listOf(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.EXACTLY)) {
            val parentHeight = if (heightMode == View.MeasureSpec.UNSPECIFIED) 0 else 1200
            grid.measure(
                View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(parentHeight, heightMode),
            )
            assertTrue("The dialog grid must have visible content", grid.measuredHeight > 0)
            assertTrue("The dialog grid must not cover its action row", grid.measuredHeight <= 280)
        }

        grid.measure(
            View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.AT_MOST),
        )
        assertTrue("The grid must shrink with a short dialog window", grid.measuredHeight <= 200)
    }
}
