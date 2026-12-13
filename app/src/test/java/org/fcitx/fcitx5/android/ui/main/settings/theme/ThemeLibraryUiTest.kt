/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.allViews
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.data.BundledPresets
import org.fcitx.fcitx5.android.data.prefs.SplitKeyboardStateManager
import org.fcitx.fcitx5.android.data.theme.ThemeFamily
import org.fcitx.fcitx5.android.data.theme.ThemeFilesManager
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.data.theme.ThemePreset
import org.fcitx.fcitx5.android.ui.common.SettingsUiActivity
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "zh-rCN-w360dp-h800dp-mdpi", application = FcitxApplication::class,
    shadows = [EditorApplicationShadow::class])
class ThemeLibraryUiTest {
    class Host : SettingsUiActivity()

    @Before fun initializePreviewKeyboard() { SplitKeyboardStateManager.init(RuntimeEnvironment.getApplication()) }

    private fun layout(view: View, width: Int, height: Int) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, width, height)
    }

    private fun openLibrary(host: Host): AlertDialog {
        ReflectionHelpers.callInstanceMethod<Unit>(BundledPresets, "install")
        ThemeManager.refreshThemes(ThemeFilesManager.listThemes())
        val fragment = ThemeFragment()
        host.supportFragmentManager.beginTransaction().add(android.R.id.content, fragment).commitNow()
        val link = fragment.requireView().allViews.filterIsInstance<TextView>().first { it.text == "全部皮肤" }
        (link.parent as View).performClick()
        return ShadowDialog.getLatestDialog() as AlertDialog
    }

    private fun measureLibrary(dialog: AlertDialog, availableHeight: Int): RecyclerView {
        val panel = dialog.findViewById<View>(androidx.appcompat.R.id.parentPanel)!!
        panel.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(availableHeight, View.MeasureSpec.AT_MOST))
        panel.layout(0, 0, panel.measuredWidth, panel.measuredHeight)
        return panel.allViews.filterIsInstance<RecyclerView>().single()
    }

    @Test fun libraryUsesTheRemainingWindowHeightAndKeepsTheFullActionRowWhenResized() {
        RuntimeEnvironment.setFontScale(1.6f)
        val controller = Robolectric.buildActivity(Host::class.java).setup()
        try {
            val dialog = openLibrary(controller.get())
            val insets = Rect().also { dialog.window!!.decorView.background.getPadding(it) }
            assertEquals(16, insets.top)
            assertEquals(16, insets.bottom)
            val panel = dialog.findViewById<View>(androidx.appcompat.R.id.parentPanel)!!
            val title = dialog.findViewById<View>(androidx.appcompat.R.id.topPanel)!!
            val footer = dialog.findViewById<View>(androidx.appcompat.R.id.buttonPanel)!!
            val row = dialog.getButton(AlertDialog.BUTTON_POSITIVE).parent as View
            for (height in listOf(740, 340, 740)) {
                val grid = measureLibrary(dialog, height)
                assertEquals(height, panel.height)
                assertEquals(height - title.height - footer.height, grid.height)
                assertTrue(grid.height > 0)
                assertTrue("The full action row must be visible", footer.height >= row.height && row.height >= 48)
                assertTrue(grid.canScrollVertically(1))
            }
            val grid = measureLibrary(dialog, 340)
            val last = grid.adapter!!.itemCount - 1
            grid.scrollToPosition(last)
            measureLibrary(dialog, 340)
            assertEquals(last, (grid.layoutManager as GridLayoutManager).findLastVisibleItemPosition())
            assertEquals(340, footer.bottom)
        } finally { controller.pause().stop().destroy(); RuntimeEnvironment.setFontScale(1f) }
    }

    @Test fun shortLibraryWrapsItsCardsAndActions() {
        val controller = Robolectric.buildActivity(Host::class.java).setup()
        try {
            val dialog = openLibrary(controller.get())
            val grid = measureLibrary(dialog, 740)
            grid.itemAnimator = null
            (grid.adapter as ThemeFamilyAdapter).submit(listOf(ThemeManager.activeThemeFamily()), null)
            measureLibrary(dialog, 740)
            val panel = dialog.findViewById<View>(androidx.appcompat.R.id.parentPanel)!!
            assertTrue(panel.height < 740)
            assertTrue(grid.height >= grid.getChildAt(0).height)
            assertFalse(grid.canScrollVertically(1))
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun dualCardUsesTheTwoFullSizeSinglePreviewsOnOppositeSidesOfTheDiagonal() {
        val controller = Robolectric.buildActivity(Host::class.java).setup()
        try {
            val light = ThemePreset.PixelLight
            val dark = ThemePreset.PixelDark
            val ui = ThemeFamilyCardUi(controller.get(), horizontal = false)
            fun render(family: ThemeFamily): Bitmap {
                ui.bind(family, selected = false, deletionMode = false, showMore = false, onClick = {}, onMoreClick = {})
                layout(ui.root, 168, 150)
                return Bitmap.createBitmap(ui.card.width, ui.card.height, Bitmap.Config.ARGB_8888).also { ui.card.draw(Canvas(it)) }
            }
            val singleLight = ThemeFamily("light", "light", light, null)
            val singleDark = ThemeFamily("dark", "dark", null, dark)
            val a = render(singleLight)
            val b = render(singleDark)
            val pair = render(ThemeFamily("pair", "pair", light, dark))
            var lightPixels = 0
            var darkPixels = 0
            val inset = 7
            for (y in 12 until a.height - 12 step 3) for (x in 12 until a.width - 12 step 3) {
                val edgeY = inset + (x - inset).toFloat() * (a.height - 2 * inset) / (a.width - 2 * inset)
                if (kotlin.math.abs(y - edgeY) < 3 || a.getPixel(x, y) == b.getPixel(x, y)) continue
                val expected = if (y > edgeY) { lightPixels++; a } else { darkPixels++; b }
                assertEquals("pixel ($x,$y)", expected.getPixel(x, y), pair.getPixel(x, y))
            }
            assertTrue(lightPixels > 150 && darkPixels > 150)
            assertTrue(render(singleDark).sameAs(b))
            ui.cleanup()
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun allSkinsActionsShareARowInBrowseAndSelectionModes() {
        RuntimeEnvironment.setFontScale(1.6f)
        val controller = Robolectric.buildActivity(Host::class.java).setup()
        try {
            val dialog = openLibrary(controller.get())
            val buttons = listOf(AlertDialog.BUTTON_NEUTRAL, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_POSITIVE)
                .map(dialog::getButton)
            val panel = dialog.findViewById<View>(androidx.appcompat.R.id.buttonPanel)!!
            fun assertRow() {
                panel.measure(View.MeasureSpec.makeMeasureSpec(264, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                panel.layout(0, 0, 264, panel.measuredHeight)
                assertEquals(1, buttons.map { it.top }.distinct().size)
                assertTrue(buttons.zipWithNext().all { (a, b) -> a.right <= b.left })
                for (button in buttons) {
                    assertTrue("${button.text}: ${button.width} × ${button.height}", button.width >= 48 && button.height >= 48)
                    assertTrue("${button.text} must be fully readable", button.right <= 264 && button.layout.getEllipsisCount(button.lineCount - 1) == 0)
                }
            }
            assertRow()
            buttons[1].performClick()
            assertEquals("取消", buttons[1].text.toString())
            assertRow()
            buttons[1].performClick()
            assertEquals("批量删除", buttons[1].text.toString())
            buttons[2].performClick()
            assertFalse(dialog.isShowing)
        } finally { controller.pause().stop().destroy(); RuntimeEnvironment.setFontScale(1f) }
    }

    @Test fun shrinkingOnlyTheScrollViewportKeepsTheThemePreviewAtItsOriginalSize() {
        val controller = Robolectric.buildActivity(Host::class.java).setup()
        try {
            val fragment = ThemeFragment()
            controller.get().supportFragmentManager.beginTransaction().add(android.R.id.content, fragment).commitNow()
            val scroll = fragment.requireView()
            val preview = ReflectionHelpers.getField<KeyboardPreviewUi>(fragment, "previewUi")
            fun sizeAt(width: Int, height: Int): Pair<Int, Int> {
                scroll.layoutParams = scroll.layoutParams.apply { this.width = width; this.height = height }
                layout(scroll, width, height)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(width, scroll.width)
                assertEquals(height, scroll.height)
                return preview.intrinsicWidth to preview.intrinsicHeight
            }
            val before = sizeAt(360, 720)
            assertTrue(before.first > 0 && before.second > 0)
            assertEquals(before, sizeAt(360, 340))
            assertEquals(before, sizeAt(360, 720))
            val narrower = sizeAt(250, 600)
            assertTrue("Resized preview $narrower should fit a narrower window than $before", narrower.first < before.first)
        } finally { controller.pause().stop().destroy() }
    }
}
