/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.theme

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.util.Base64
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.fcitx.fcitx5.android.ui.main.settings.icon.IconThemeQrTransferCodec
import org.fcitx.fcitx5.android.ui.main.settings.icon.SlotRowUi
import org.fcitx.fcitx5.android.utils.appContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class InlinePngIconTest {
    private val resources get() = appContext.resources

    private fun png(color: Int = Color.RED, width: Int = 8, height: Int = 4): String {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        bitmap.setPixel(0, 0, Color.TRANSPARENT)
        val output = ByteArrayOutputStream()
        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
        bitmap.recycle()
        return "data:image/png;base64," + Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
    }

    private fun withTheme(theme: IconTheme, block: () -> Unit) {
        val previous = IconThemeManager.activeTheme
        try { IconThemeManager.activeTheme = theme; block() }
        finally { IconThemeManager.activeTheme = previous }
    }

    @Test fun colorTransparencyAndExplicitTintArePreserved() {
        val raw = png()
        val bitmap = requireNotNull(InlinePngIcon.load(raw, resources)).bitmap
        assertEquals(8 to 4, bitmap.width to bitmap.height)
        assertEquals(Color.TRANSPARENT, bitmap.getPixel(0, 0))
        assertEquals(Color.RED, bitmap.getPixel(4, 2))
        assertFalse(InlinePngIcon.shouldTint(raw))
        for (flag in listOf("tint=1", "tint=true", "TINT=TRUE")) {
            val tinted = raw.replace(";base64", ";$flag;base64")
            assertTrue(InlinePngIcon.shouldTint(tinted))
            assertNotNull(InlinePngIcon.load(tinted, resources))
        }
        assertFalse(InlinePngIcon.shouldTint(raw.replace(";base64", ";tint=0;base64")))
        assertNotNull(InlinePngIcon.load("  " + raw.replace("data:image/png", "DATA:IMAGE/PNG"), resources))
    }

    @Test fun invalidAndOversizedImagesFailWithoutBecomingButtonText() {
        val signatureOnly = Base64.encodeToString(byteArrayOf(0x89.toByte(), 80, 78, 71, 13, 10, 26, 10), Base64.NO_WRAP)
        val invalid = listOf("data:image/png;base64,!!!", "data:image/png;base64,$signatureOnly",
            "data:image/png;base64," + "A".repeat(2 * 1024 * 1024 + 1), png(width = 1025, height = 1024))
        for (raw in invalid) {
            assertNull(InlinePngIcon.load(raw, resources))
            assertTrue(SlotRowUi.isGraphicContent(raw))
            assertEquals("PNG", SlotRowUi.previewSummary(raw))
            withTheme(IconTheme("bad png", icons = mapOf("toolbar.more" to raw))) {
                assertNull(IconThemeManager.resolveIconDrawableInfo("toolbar.more"))
                assertNull(IconThemeManager.resolveIconText("toolbar.more"))
                assertEquals(raw, IconThemeManager.resolveIcon("toolbar.more"))
            }
        }
        assertNull(InlinePngIcon.load(png(), resources, Int.MAX_VALUE))
    }

    @Test fun runtimeCachesIndependentDrawablesAndInvalidatesSameNameReplacement() {
        val raw = png()
        val theme = IconTheme("png cache", icons = mapOf("keys.space" to raw,
            "toolbar.more" to raw.replace(";base64", ";tint=1;base64")))
        withTheme(theme) {
            val first = requireNotNull(IconThemeManager.resolveIconDrawableInfo("keys.space"))
            val again = requireNotNull(IconThemeManager.resolveIconDrawableInfo("keys.space"))
            assertFalse(first.tintWithTheme)
            assertNotSame(first.drawable, again.drawable)
            assertSame((first.drawable as BitmapDrawable).bitmap, (again.drawable as BitmapDrawable).bitmap)
            assertTrue(requireNotNull(IconThemeManager.resolveIconDrawableInfo("toolbar.more")).tintWithTheme)
            IconThemeManager.activeTheme = theme.copy(icons = mapOf("keys.space" to png(Color.BLUE)))
            val changed = requireNotNull(IconThemeManager.resolveIconDrawableInfo("keys.space")).drawable as BitmapDrawable
            assertEquals(Color.BLUE, changed.bitmap.getPixel(4, 2))
            IconThemeManager.activeTheme = theme.copy(disabledCategories = setOf(IconTheme.CATEGORY_FUNCTION_KEYS))
            assertNull(IconThemeManager.resolveIconDrawableInfo("keys.space"))
        }
    }

    @Test fun keyFacesFitAspectRatioAndGroupedLettersUseDisplayPixelGeometry() {
        val raw = png(width = 16, height = 8)
        val tinted = png(Color.BLACK, 8, 8).replace(";base64", ";tint=true;base64")
        withTheme(IconTheme("png letters", icons = mapOf("keys.letter.a" to raw, "keys.letter.b" to tinted))) {
            for (size in listOf(24, 48)) {
                val single = requireNotNull(IconThemeManager.resolveKeyFaceIcon("keys.letter.a", null, size, 200, Color.GREEN, false))
                val bitmap = (single.drawable as BitmapDrawable).bitmap
                assertEquals(size to size, bitmap.width to bitmap.height)
                assertEquals(Color.TRANSPARENT, bitmap.getPixel(size / 2, 0))
                assertEquals(Color.RED, bitmap.getPixel(size / 2, size / 2))
                val group = requireNotNull(IconThemeManager.resolveKeyFaceIcon(null,
                    listOf("keys.letter.a", "keys.letter.b"), size, size * 2, Color.GREEN, false))
                val rendered = Bitmap.createBitmap(group.widthPx, group.heightPx, Bitmap.Config.ARGB_8888)
                group.drawable.setBounds(0, 0, group.widthPx, group.heightPx)
                group.drawable.draw(Canvas(rendered))
                assertEquals(Color.RED, rendered.getPixel(size / 2, size / 2))
                assertEquals(Color.GREEN, rendered.getPixel(size + size / 2, size / 2))
            }
        }
    }

    @Test fun jsonZipAndQrRoundTripsKeepInlinePayloadAndTint() {
        val theme = IconTheme("inline-png-roundtrip", icons = mapOf("keys.backspace" to png(),
            "system.back" to png().replace(";base64", ";tint=1;base64")))
        assertEquals(theme, Json.decodeFromString<IconTheme>(Json.encodeToString(theme)))
        val chunks = IconThemeQrTransferCodec.encodeIconThemeToChunks(theme).chunks.map { it.encode() }
        assertEquals(theme, IconThemeQrTransferCodec.decodeIconThemeFromChunks(chunks))
        val output = ByteArrayOutputStream()
        IconThemeManager.exportThemeToZip(theme, output).getOrThrow()
        try {
            val imported = IconThemeManager.importThemeFromZip(output.toByteArray().inputStream()).getOrThrow()
            assertEquals(theme.icons, imported.icons)
            withTheme(imported) { assertNotNull(IconThemeManager.resolveIconDrawableInfo("keys.backspace")) }
        } finally { IconThemeManager.deleteTheme(theme.name) }
    }
}
