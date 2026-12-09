package org.fcitx.fcitx5.android.input.keyboard

import android.graphics.Rect
import android.view.View
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.data.theme.IconTheme
import org.fcitx.fcitx5.android.data.theme.IconThemeManager
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.data.theme.ThemePreset
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28, 35], qualifiers = "w393dp-h851dp-xhdpi", application = FcitxApplication::class,
    shadows = [EditorApplicationShadow::class])
class KeyFaceIconGeometryTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val slot = "keys.custom.wide"
    private val pair = "keys.letter.w" to "keys.letter.e"
    private val wide = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 48 24"><rect width="48" height="24"/></svg>"""
    private val letter = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><rect x="3" y="3" width="18" height="18"/></svg>"""

    private fun withIcons(block: () -> Unit) {
        val previousTheme = IconThemeManager.activeTheme
        val prefs = ThemeManager.prefs
        val previousWide = prefs.wideKeyFaceIcons.getValue()
        val previousMargin = prefs.keyHorizontalMargin.getValue()
        try {
            prefs.keyHorizontalMargin.setValue(4)
            prefs.wideKeyFaceIcons.setValue(true)
            IconThemeManager.activeTheme = IconTheme("key face geometry", icons = mapOf(
                slot to wide, pair.first to letter, pair.second to letter
            ))
            block()
        } finally {
            prefs.keyHorizontalMargin.setValue(previousMargin)
            prefs.wideKeyFaceIcons.setValue(previousWide)
            IconThemeManager.activeTheme = previousTheme
        }
    }

    private fun layout(key: KeyView, width: Int) {
        key.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.EXACTLY))
        key.layout(0, 0, width, 120)
    }

    @Test fun wideTextIconUsesTheVisibleFaceNotTheExpandedTouchAreaOnItsFirstLayout() = withIcons {
        val key = IconTextKeyView(context, ThemePreset.PixelLight,
            KeyDef.Appearance.Text("wide", textSize = 20f), themedIconSlot = slot)
        key.layoutMarginRight = 0.5f
        val faceWidth = 96 + key.hMargin
        layout(key, 2 * faceWidth)
        assertEquals(2 * faceWidth, key.width)
        assertEquals(faceWidth, key.bounds.width())
        assertEquals(View.GONE, key.img.visibility)
        assertEquals(View.VISIBLE, key.mainText.visibility)
        assertEquals("wide", key.mainText.text.toString())

        val fittingWidth = 2 * (96 + 2 * key.hMargin)
        layout(key, fittingWidth)
        assertEquals(View.VISIBLE, key.img.visibility)
        assertEquals(96, key.img.width)
        assertEquals(48, key.img.height)
        val drawable = key.img.drawable
        key.forceLayout()
        layout(key, fittingWidth)
        assertSame(drawable, key.img.drawable)

        layout(key, 2 * (120 + 2 * key.hMargin))
        assertEquals(96, key.img.width)
        assertEquals(48, key.img.height)
    }

    @Test fun wideSpaceIconFollowsTheBorderlessKeycapRatherThanTheOrdinaryKeyGap() = withIcons {
        val prefs = ThemeManager.prefs
        val previousBorder = prefs.keyBorder.getValue()
        try {
            prefs.keyBorder.setValue(false)
            for (marginDp in listOf(4, 14)) {
                prefs.keyHorizontalMargin.setValue(marginDp)
                val key = IconTextKeyView(context, ThemePreset.PixelLight,
                    SpaceKey().appearance as KeyDef.Appearance.Text, themedIconSlot = slot)
                layout(key, 160)
                val fillInset = Rect()
                (key.img.parent as View).background.getPadding(fillInset)
                assertEquals(20, fillInset.left)
                assertEquals(20, fillInset.right)
                val fittingWidth = 96 + fillInset.left + fillInset.right
                layout(key, fittingWidth - 1)
                assertEquals(View.GONE, key.img.visibility)
                assertEquals(View.VISIBLE, key.mainText.visibility)
                layout(key, fittingWidth)
                assertEquals(View.VISIBLE, key.img.visibility)
                assertEquals(fillInset.left, key.img.left)
                assertEquals(fittingWidth - fillInset.right, key.img.right)
                prefs.wideKeyFaceIcons.setValue(false)
                layout(key, fittingWidth - 1)
                assertEquals(View.VISIBLE, key.img.visibility)
                assertEquals(48, key.img.width)
                prefs.wideKeyFaceIcons.setValue(true)
            }
        } finally {
            prefs.keyBorder.setValue(previousBorder)
        }
    }

    @Test fun pairInAnEdgeKeyRestoresTheFullLabelWhenOnlyItsTouchTargetWouldFit() = withIcons {
        ThemeManager.prefs.wideKeyFaceIcons.setValue(false)
        val key = AltTextKeyView(context, ThemePreset.PixelLight,
            KeyDef.Appearance.AltText("W E", "1", "W E", 23f), letterIconSlots = pair.toList(),
            canWidenIconSlot = false)
        key.layoutMarginLeft = 0.5f
        layout(key, 2 * (128 + 2 * key.hMargin))
        assertEquals(View.VISIBLE, key.img.visibility)
        assertTrue(key.img.width > key.img.height)
        assertEquals(48, key.img.height)
        assertEquals("W E", key.contentDescription)

        val narrowFace = 48 + 2 * key.hMargin
        layout(key, 2 * narrowFace)
        assertEquals(narrowFace, key.bounds.width())
        assertEquals(View.GONE, key.img.visibility)
        assertEquals(View.VISIBLE, key.mainText.visibility)
        assertEquals("W E", key.mainText.text.toString())
        assertEquals("1", key.altText.text.toString())
        assertNull(key.contentDescription)
    }

    @Test fun remeasuringAtTheSameSizePicksUpNewContentsOfTheSameNamedTheme() = withIcons {
        val original = IconThemeManager.activeTheme
        val key = AltTextKeyView(context, ThemePreset.PixelLight,
            KeyDef.Appearance.AltText("W E", "1", "W E", 23f), letterIconSlots = pair.toList())
        val width = 128 + 2 * key.hMargin
        layout(key, width)
        assertEquals(View.VISIBLE, key.img.visibility)

        IconThemeManager.activeTheme = original.copy(icons = original.icons - pair.second)
        key.forceLayout()
        layout(key, width)
        assertEquals(View.GONE, key.img.visibility)
        assertNull(key.img.drawable)
        assertEquals(View.VISIBLE, key.mainText.visibility)
        assertEquals("W E", key.mainText.text.toString())
        assertNull(key.contentDescription)

        IconThemeManager.activeTheme = original
        key.forceLayout()
        layout(key, width)
        assertEquals(View.GONE, key.mainText.visibility)
        assertEquals(View.VISIBLE, key.img.visibility)
        assertEquals("W E", key.contentDescription)
    }
}
