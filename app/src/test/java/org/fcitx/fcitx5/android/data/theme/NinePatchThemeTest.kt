/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.theme

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.ShapeDrawable
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.Insets
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.input.bar.ui.ToolButton
import org.fcitx.fcitx5.android.input.candidates.applyFloatingCandidateWindowStyle
import org.fcitx.fcitx5.android.input.candidates.floatingWindowNinePatch
import org.fcitx.fcitx5.android.input.keyboard.AltTextKeyView
import org.fcitx.fcitx5.android.input.keyboard.ImageAltTextKeyView
import org.fcitx.fcitx5.android.input.keyboard.ImageKeyView
import org.fcitx.fcitx5.android.input.keyboard.KeyDef
import org.fcitx.fcitx5.android.input.keyboard.KeyView
import org.fcitx.fcitx5.android.input.keyboard.LayoutKeyColorResolver
import org.fcitx.fcitx5.android.input.keyboard.SwipeHintAwareKeyView
import org.fcitx.fcitx5.android.input.keyboard.SwipeSymbolDirection
import org.fcitx.fcitx5.android.input.keyboard.TextKeyView
import org.fcitx.fcitx5.android.input.preedit.PreeditUi
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.fcitx.fcitx5.android.utils.appContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NinePatchThemeTest {
    @Test fun foxyArchiveKeepsSourceMarkersAndRendersFixedCornersAfterExport() {
        val image = sourceImage()
        val imported = importTheme(archive(image)).getOrThrow().second
        try {
            val key = imported.surfaceDrawable(ThemeSurface.KEY)!!
            val rendered = Bitmap.createBitmap(30, 20, Bitmap.Config.ARGB_8888)
            key.setBounds(0, 0, rendered.width, rendered.height)
            key.draw(Canvas(rendered))
            assertEquals(Color.BLUE, rendered.getPixel(0, 0))
            assertEquals(Color.RED, rendered.getPixel(15, 10))
            assertEquals(Color.BLUE, rendered.getPixel(29, 19))
            assertNull(imported.surfaceDrawable(ThemeSurface.KEY, useNinePatch = false))

            val exported = ByteArrayOutputStream()
            ThemeFilesManager.exportTheme(imported.copy(candidateBarUsesNinePatch = false), exported).getOrThrow()
            val reimported = ThemeFilesManager.importTheme(exported.toByteArray().inputStream(), "nine-patch-copy")
                .getOrThrow().second
            try {
                assertArrayEquals(image, File(reimported.surfaceImages.getValue(ThemeSurface.KEY)).readBytes())
                assertEquals(false, reimported.candidateBarUsesNinePatch)
                assertEquals(reimported, ThemeFilesManager.listThemes().first { it.name == reimported.name })
            } finally {
                ThemeFilesManager.deleteThemeFiles(reimported)
            }

            assertTrue(importTheme(archive(byteArrayOf(1, 2, 3))).isFailure)
            assertEquals(imported, ThemeFilesManager.listThemes().first { it.name == imported.name })
            assertArrayEquals(image, File(imported.surfaceImages.getValue(ThemeSurface.KEY)).readBytes())
        } finally {
            ThemeFilesManager.deleteThemeFiles(imported)
        }
    }

    @Test fun textAndIconHintsStayInsideNinePatchContentOnFirstLayout() {
        for ((hasContentMarkers, scale) in listOf(true to 1, false to 1, false to 4)) {
            val file = File.createTempFile("key-labels", ".9.png", appContext.cacheDir)
            try {
                keyWithShadow(file, hasContentMarkers, scale)
                val skin = ThemePreset.PixelLight.deriveCustomNoBackground("key-labels")
                    .copy(surfaceImages = mapOf(ThemeSurface.KEY to file.path))
                val textKey = AltTextKeyView(appContext, skin,
                    KeyDef.Appearance.AltText("A", "1", "a", 23f, altText1 = "撤销").apply {
                        directionalSwipeLabels = true
                    })
                val iconKey = ImageAltTextKeyView(appContext, skin,
                    KeyDef.Appearance.ImageAltText(R.drawable.ic_baseline_backspace_24, "清空", altText1 = "删除").apply {
                        directionalSwipeLabels = true
                    })
                for ((key, up, down) in listOf(
                    Triple(textKey, textKey.altText, textKey.altText1),
                    Triple(iconKey, iconKey.altText, iconKey.altText1)
                )) {
                    layout(key)
                    val face = bodyRows(up.parent as View)
                    val top = if (hasContentMarkers) key.vMargin + 9 else face.first
                    val bottom = if (hasContentMarkers) key.height - key.vMargin - 16 else face.last + 1
                    assertEquals(View.VISIBLE, up.visibility)
                    assertEquals(View.VISIBLE, down.visibility)
                    assertTrue("Upper hint must clear the top of the image body at ${scale}x", up.top >= top)
                    assertTrue("Lower hint must clear the bottom shadow at ${scale}x", down.bottom <= bottom)
                    assertTrue((key as SwipeHintAwareKeyView).shouldTriggerAltBySwipe(-10, SwipeSymbolDirection.Up))
                    assertTrue(key.shouldTriggerAltBySwipe(10, SwipeSymbolDirection.Up))
                    val skinnedBottom = down.bottom
                    if (hasContentMarkers) {
                        key.setStickyActive(true)
                        layout(key)
                        assertTrue("Sticky keys use the standard background geometry", down.bottom > skinnedBottom)
                        key.setStickyActive(false)
                        layout(key)
                        assertEquals(skinnedBottom, down.bottom)
                    }
                    key.updateTheme(ThemePreset.PixelLight)
                    layout(key)
                    assertTrue("A reused key should discard the old image padding", down.bottom > skinnedBottom)
                }
            } finally {
                file.delete()
            }
        }
    }

    @Test fun compiledPatchSuppliesItsContentPadding() {
        val file = File.createTempFile("compiled-key", ".png", appContext.cacheDir)
        try {
            // AAPT2 fixture with 6 px of content padding at each side and 9/16 px at top/bottom.
            requireNotNull(javaClass.getResourceAsStream("/theme/key-label-content-aapt2.png")).use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            val drawable = ThemeSurfaceImage.drawable(file.path)
            assertEquals(Insets.of(6, 9, 6, 16), ThemeSurfaceImage.keyLabelPadding(drawable, 80, 84))
        } finally {
            file.delete()
        }
    }

    @Test fun activeTextToolButtonHighlightsBothImageStates() {
        val normal = File.createTempFile("tool-normal", ".9.png", appContext.cacheDir)
        val pressed = File.createTempFile("tool-pressed", ".9.png", appContext.cacheDir)
        try {
            normal.writeBytes(sourceImage())
            pressed.writeBytes(sourceImage(Color.MAGENTA))
            val theme = ThemePreset.PixelLight.deriveCustomNoBackground("tool-button").copy(
                surfaceImages = mapOf(ThemeSurface.TOOL to normal.path, ThemeSurface.TOOL_PRESSED to pressed.path)
            )
            val button = ToolButton(appContext, R.drawable.ic_baseline_backspace_24, theme, barStyle = true)
            button.setText("单手")
            fun centerColor(isPressed: Boolean): Int {
                button.isPressed = isPressed
                val bitmap = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888)
                return try {
                    button.background.setBounds(0, 0, bitmap.width, bitmap.height)
                    button.background.draw(Canvas(bitmap))
                    bitmap.getPixel(20, 20)
                } finally {
                    bitmap.recycle()
                }
            }

            assertEquals(Color.RED, centerColor(false))
            assertEquals(Color.MAGENTA, centerColor(true))
            button.setActive(true)
            val activeNormal = centerColor(false)
            val activePressed = centerColor(true)
            assertTrue("The active indicator must tint both skins", activeNormal != Color.RED && activePressed != Color.MAGENTA)
            assertTrue("Normal and pressed skins must still be visible", activeNormal != activePressed)
            assertEquals(255, Color.alpha(activeNormal))
            assertEquals(255, Color.alpha(activePressed))

            button.setIcon(R.drawable.ic_baseline_backspace_24)
            assertEquals(Color.RED, centerColor(false))
            button.setText("单手")
            assertEquals(activeNormal, centerColor(false))
            button.setActive(false)
            assertEquals(Color.MAGENTA, centerColor(true))
        } finally {
            normal.delete()
            pressed.delete()
        }
    }

    private fun layout(key: KeyView) {
        key.measure(View.MeasureSpec.makeMeasureSpec(80, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(84, View.MeasureSpec.EXACTLY))
        key.layout(0, 0, key.measuredWidth, key.measuredHeight)
    }

    private fun bodyRows(face: View): IntRange {
        val rendered = Bitmap.createBitmap(face.width, face.height, Bitmap.Config.ARGB_8888)
        return try {
            face.background.setBounds(0, 0, face.width, face.height)
            face.background.draw(Canvas(rendered))
            val rows = (0 until rendered.height).filter { Color.alpha(rendered.getPixel(rendered.width / 2, it)) >= 224 }
            rows.first()..rows.last()
        } finally {
            rendered.recycle()
        }
    }

    private fun keyWithShadow(file: File, hasContentMarkers: Boolean, scale: Int) {
        val width = 36 * scale
        val height = 44 * scale
        val patch = Bitmap.createBitmap(width + 2, height + 2, Bitmap.Config.ARGB_8888)
        for (y in 0 until height) for (x in 0 until width) {
            val body = x in 4 * scale until width - 4 * scale && y in 7 * scale until height - 13 * scale
            patch.setPixel(x + 1, y + 1, if (body) Color.WHITE else 0x44000000)
        }
        for (x in 11 * scale until width - 11 * scale) patch.setPixel(x + 1, 0, Color.BLACK)
        for (y in 14 * scale until height - 19 * scale) patch.setPixel(0, y + 1, Color.BLACK)
        if (hasContentMarkers) {
            for (x in 6 until width - 6) patch.setPixel(x + 1, height + 1, Color.BLACK)
            for (y in 9 until height - 16) patch.setPixel(width + 1, y + 1, Color.BLACK)
        }
        file.outputStream().use { patch.compress(Bitmap.CompressFormat.PNG, 100, it) }
        patch.recycle()
    }

    private fun importTheme(archive: ByteArray) =
        ThemeFilesManager.importTheme(archive.inputStream(), "nine-patch-test")

    private fun sourceImage(centerColor: Int = Color.RED): ByteArray {
        val markers = Bitmap.createBitmap(5, 5, Bitmap.Config.ARGB_8888)
        for (y in 1..3) for (x in 1..3) markers.setPixel(x, y, Color.BLUE)
        markers.setPixel(2, 2, centerColor)
        markers.setPixel(2, 0, Color.BLACK)
        markers.setPixel(0, 2, Color.BLACK)
        return ByteArrayOutputStream().also { markers.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private fun archive(image: ByteArray): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { out ->
            out.putNextEntry(ZipEntry("theme.json"))
            out.write(
                """{"type":"foxy.keyboard-theme","name":"nine-patch-test","light":{"keyBackgroundImage":"art/key.9.png"}}"""
                    .toByteArray()
            )
            out.closeEntry()
            out.putNextEntry(ZipEntry("art/key.9.png"))
            out.write(image)
            out.closeEntry()
        }
        return bytes.toByteArray()
    }

    @Test fun visibleEdgePaddingMeasuresPaintedBodyInsteadOfInnerContentMarkers() {
        val file = File.createTempFile("ninepatch-visible-", ".9.png")
        try {
            keyWithShadow(file, hasContentMarkers = true, scale = 1)
            val drawable = ThemeSurfaceImage.drawable(file.absolutePath, useNinePatch = true)
            assertNotNull(drawable)
            assertEquals(
                Insets.of(6, 9, 6, 16),
                ThemeSurfaceImage.keyLabelPadding(drawable, 36, 44, useVisibleEdges = false)
            )
            assertEquals(
                Insets.of(4, 7, 4, 13),
                ThemeSurfaceImage.keyLabelPadding(drawable, 36, 44, useVisibleEdges = true)
            )
        } finally {
            file.delete()
        }
    }

    @Test fun floatingWindowNinePatchFollowsSlotPriorityAndRespectsSwitch() {
        fun writePatch(color: Int, suffix: String = ".9.png"): File =
            File.createTempFile("floating-$suffix-", suffix).apply { writeBytes(sourceImage(color)) }

        fun centerPixel(drawable: android.graphics.drawable.Drawable): Int {
            val bitmap = Bitmap.createBitmap(20, 20, Bitmap.Config.ARGB_8888)
            return try {
                drawable.setBounds(0, 0, 20, 20)
                drawable.draw(Canvas(bitmap))
                bitmap.getPixel(10, 10)
            } finally {
                bitmap.recycle()
            }
        }

        val preedit = writePatch(Color.RED)
        val candidate = writePatch(Color.GREEN)
        val tool = writePatch(Color.YELLOW)
        val function = writePatch(Color.CYAN)
        val plainPng = writePatch(Color.MAGENTA, suffix = ".png")
        try {
            val base = ThemePreset.PixelLight.deriveCustomNoBackground("Floating Priority")
            val all = base.copy(
                surfaceImages = mapOf(
                    ThemeSurface.PREEDIT to preedit.absolutePath,
                    ThemeSurface.CANDIDATE to candidate.absolutePath,
                    ThemeSurface.TOOL to tool.absolutePath,
                    ThemeSurface.FUNCTION to function.absolutePath,
                )
            )
            assertNull(all.copy(floatingCandidatesUseNinePatch = false).floatingWindowNinePatch())
            assertEquals(Color.RED, centerPixel(all.floatingWindowNinePatch()!!))

            val nonPatchPreedit = all.copy(
                surfaceImages = all.surfaceImages + (ThemeSurface.PREEDIT to plainPng.absolutePath)
            )
            assertEquals(Color.GREEN, centerPixel(nonPatchPreedit.floatingWindowNinePatch()!!))

            val onlyToolAndFunction = base.copy(
                surfaceImages = mapOf(
                    ThemeSurface.TOOL to tool.absolutePath,
                    ThemeSurface.FUNCTION to function.absolutePath,
                )
            )
            assertEquals(Color.YELLOW, centerPixel(onlyToolAndFunction.floatingWindowNinePatch()!!))

            val onlyFunction = base.copy(
                surfaceImages = mapOf(ThemeSurface.FUNCTION to function.absolutePath)
            )
            assertEquals(Color.CYAN, centerPixel(onlyFunction.floatingWindowNinePatch()!!))

            assertNull(
                base.copy(surfaceImages = mapOf(ThemeSurface.PREEDIT to plainPng.absolutePath))
                    .floatingWindowNinePatch()
            )
        } finally {
            preedit.delete()
            candidate.delete()
            tool.delete()
            function.delete()
            plainPng.delete()
        }
    }

    @Test fun applyFloatingCandidateWindowStyleCompensatesShadowEdgesAndFallsBackToBarCard() {
        val patch = File.createTempFile("floating-shadow-", ".9.png")
        try {
            keyWithShadow(patch, hasContentMarkers = true, scale = 1)
            val themed = ThemePreset.PixelLight.deriveCustomNoBackground("Floating Style").copy(
                barColor = 0xffeeeedd.toInt(),
                surfaceImages = mapOf(ThemeSurface.PREEDIT to patch.absolutePath),
                floatingCandidatesUseNinePatch = true,
            )
            val view = LinearLayout(appContext).apply {
                layout(0, 0, 36, 44)
            }
            applyFloatingCandidateWindowStyle(view, themed, windowPaddingPx = 5, windowRadiusPx = 12f)
            assertNotNull(view.background)
            assertFalse(view.background is GradientDrawable)
            assertEquals(0f, view.elevation, 0.01f)
            assertFalse(view.clipToOutline)
            assertEquals(5 + 4, view.paddingLeft)
            assertEquals(5 + 7, view.paddingTop)
            assertEquals(5 + 4, view.paddingRight)
            assertEquals(5 + 13, view.paddingBottom)

            applyFloatingCandidateWindowStyle(
                view,
                themed.copy(floatingCandidatesUseNinePatch = false),
                windowPaddingPx = 5,
                windowRadiusPx = 12f,
            )
            assertTrue(view.background is GradientDrawable)
            assertTrue(view.elevation > 0f)
            assertTrue(view.clipToOutline)
            assertEquals(5, view.paddingLeft)
            assertEquals(5, view.paddingTop)
            assertEquals(5, view.paddingRight)
            assertEquals(5, view.paddingBottom)
        } finally {
            patch.delete()
        }
    }

    @Test fun independentKeyAltIconAndSpaceColorsAreResolvedAcrossResolverAndKeyViews() {
        val letterPatch = File.createTempFile("letter-patch-", ".9.png")
        try {
            keyWithShadow(letterPatch, hasContentMarkers = false, scale = 1)
            val themed = ThemePreset.PixelLight.deriveCustomNoBackground("Independent Key Colors").copy(
                keyTextColor = 0xff101010.toInt(),
                altKeyBackgroundColor = 0xff222222.toInt(),
                altKeyTextColor = 0xffefefef.toInt(),
                accentKeyTextColor = 0xff00aa00.toInt(),
                keyAltTextColor = 0xff123456.toInt(),
                keyIconColor = 0xff234567.toInt(),
                altKeyIconColor = 0xff345678.toInt(),
                accentKeyIconColor = 0xff456789.toInt(),
                spaceKeyTextColor = 0xff56789a.toInt(),
                spaceKeyIconColor = 0xff6789ab.toInt(),
            )
            assertEquals(0xff123456.toInt(), LayoutKeyColorResolver.resolveThemeTokenColor(themed, "keyAltTextColor"))
            assertEquals(0xff234567.toInt(), LayoutKeyColorResolver.resolveThemeTokenColor(themed, "keyIconColor"))
            assertEquals(0xff345678.toInt(), LayoutKeyColorResolver.resolveThemeTokenColor(themed, "altKeyIconColor"))
            assertEquals(0xff456789.toInt(), LayoutKeyColorResolver.resolveThemeTokenColor(themed, "accentKeyIconColor"))
            assertEquals(0xff56789a.toInt(), LayoutKeyColorResolver.resolveThemeTokenColor(themed, "spaceKeyTextColor"))
            assertEquals(0xff6789ab.toInt(), LayoutKeyColorResolver.resolveThemeTokenColor(themed, "spaceKeyIconColor"))

            val normalAltKey = AltTextKeyView(
                appContext,
                themed,
                KeyDef.Appearance.AltText(
                    displayText = "a",
                    altText = "1",
                    character = "a",
                    textSize = 20f,
                    variant = KeyDef.Appearance.Variant.Normal,
                )
            )
            assertEquals(0xff123456.toInt(), normalAltKey.altText.currentTextColor)
            assertEquals(0xff234567.toInt(), normalAltKey.resolveKeyFaceIconColor())

            val spaceTextKey = TextKeyView(
                appContext,
                themed,
                KeyDef.Appearance.Text(
                    displayText = " ",
                    textSize = 14f,
                    variant = KeyDef.Appearance.Variant.Alternative,
                    viewId = R.id.button_space,
                )
            )
            assertEquals(0xff56789a.toInt(), spaceTextKey.mainText.currentTextColor)
            assertEquals(0xff6789ab.toInt(), spaceTextKey.resolveKeyFaceIconColor())

            fun iconTint(variant: KeyDef.Appearance.Variant, viewId: Int = -1) = ImageKeyView(
                appContext,
                themed,
                KeyDef.Appearance.Image(
                    src = R.drawable.ic_baseline_backspace_24,
                    variant = variant,
                    viewId = viewId,
                )
            ).img.imageTintList?.defaultColor

            assertEquals(0xff234567.toInt(), iconTint(KeyDef.Appearance.Variant.Normal))
            assertEquals(0xff234567.toInt(), iconTint(KeyDef.Appearance.Variant.AltForeground))
            assertEquals(0xff345678.toInt(), iconTint(KeyDef.Appearance.Variant.Alternative))
            assertEquals(0xff456789.toInt(), iconTint(KeyDef.Appearance.Variant.Accent))
            assertEquals(0xff6789ab.toInt(), iconTint(KeyDef.Appearance.Variant.Alternative, R.id.button_space))

            val patchThemed = themed.copy(surfaceImages = mapOf(ThemeSurface.LETTER to letterPatch.absolutePath))
            val legacyPunctWithPatch = AltTextKeyView(
                appContext,
                patchThemed,
                KeyDef.Appearance.AltText(
                    displayText = ",",
                    altText = "<",
                    character = ",",
                    textSize = 20f,
                    variant = KeyDef.Appearance.Variant.Normal,
                    altTextColorMonet = "theme:altKeyTextColor",
                )
            )
            assertEquals(0xff123456.toInt(), legacyPunctWithPatch.altText.currentTextColor)

            val legacyPunctWithoutPatch = AltTextKeyView(
                appContext,
                themed,
                KeyDef.Appearance.AltText(
                    displayText = ",",
                    altText = "<",
                    character = ",",
                    textSize = 20f,
                    variant = KeyDef.Appearance.Variant.Normal,
                    altTextColorMonet = "theme:altKeyTextColor",
                )
            )
            assertEquals(0xffefefef.toInt(), legacyPunctWithoutPatch.altText.currentTextColor)
        } finally {
            letterPatch.delete()
        }
    }

    @Test fun preeditUiUsesCandidateTextColorForTextAndCursor() {
        val themed = ThemePreset.PixelLight.deriveCustomNoBackground("Preedit Color").copy(
            keyTextColor = 0xff111111.toInt(),
            candidateTextColor = 0xffaa2233.toInt(),
        )
        val ui = PreeditUi(appContext, themed)
        val upView = ReflectionHelpers.getField<TextView>(ui, "upView")
        val downView = ReflectionHelpers.getField<TextView>(ui, "downView")
        val cursorSpan = ReflectionHelpers.callInstanceMethod<PreeditUi.CursorSpan>(ui, "getCursorSpan")
        assertEquals(0xffaa2233.toInt(), upView.currentTextColor)
        assertEquals(0xffaa2233.toInt(), downView.currentTextColor)
        assertEquals(0xffaa2233.toInt(), (cursorSpan.drawable as ShapeDrawable).paint.color)
    }
}
