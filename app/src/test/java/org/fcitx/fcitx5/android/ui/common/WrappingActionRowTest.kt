/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.ui.common

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 35], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class WrappingActionRowTest {
    private fun row(rtl: Boolean = false, alignment: Int = Gravity.END): WrappingActionRow {
        val context = RuntimeEnvironment.getApplication()
        return WrappingActionRow(context).apply {
            layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            gravity = alignment
            repeat(3) {
                addView(View(context), ViewGroup.MarginLayoutParams(80, 48))
            }
            measure(View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.AT_MOST))
            layout(0, 0, measuredWidth, measuredHeight)
        }
    }

    @Test fun existingActionsRemainEndAlignedAfterWrapping() {
        val row = row()
        assertEquals(200, row.getChildAt(1).right)
        assertEquals(200, row.getChildAt(2).right)
        assertEquals(48, row.getChildAt(0).height)
    }

    @Test fun choicesStartAtTheLeadingEdgeOnEveryWrappedRow() {
        val row = row(alignment = Gravity.START)
        assertEquals(0, row.getChildAt(0).left)
        assertEquals(0, row.getChildAt(2).left)
    }

    @Test fun rtlChoicesStartAtTheRightAndExistingActionsEndAtTheLeft() {
        val choices = row(rtl = true, alignment = Gravity.START)
        assertEquals(200, choices.getChildAt(0).right)
        assertEquals(200, choices.getChildAt(2).right)
        val actions = row(rtl = true)
        assertEquals(0, actions.getChildAt(1).left)
        assertEquals(0, actions.getChildAt(2).left)
    }
}
