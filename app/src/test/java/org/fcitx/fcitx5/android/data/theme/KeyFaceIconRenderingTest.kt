package org.fcitx.fcitx5.android.data.theme

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.data.theme.IconThemeManager.KeyFaceIconInfo
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class KeyFaceIconRenderingTest {
    private val left = "keys.letter.w"
    private val right = "keys.letter.e"
    private val custom = "keys.custom.we"
    private val ink = Color.rgb(30, 170, 224)

    private fun withIcons(icons: Map<String, String>, block: () -> Unit) {
        val previous = IconThemeManager.activeTheme
        try {
            IconThemeManager.activeTheme = IconTheme("key face regression", icons = icons)
            block()
        } finally {
            IconThemeManager.activeTheme = previous
        }
    }

    private fun svg(viewBox: String, shapes: String) =
        """<svg xmlns="http://www.w3.org/2000/svg" viewBox="$viewBox">$shapes</svg>"""

    private fun rect(start: Int, width: Int, height: Int, color: String = "#000000") =
        """<rect x="$start" width="$width" height="$height" fill="$color"/>"""

    private fun single(slot: String, available: Int = 128, wide: Boolean = false, size: Int = 32) =
        IconThemeManager.resolveKeyFaceIcon(slot, null, size, available, ink, wide)

    private fun pair(available: Int, size: Int = 32) =
        IconThemeManager.resolveKeyFaceIcon(null, listOf(left, right), size, available, ink, false)

    @Test fun keyboardAndDropdownRenderTheSameGradientAtIndependentSizes() {
        val graphic = svg("0 0 32 32", """
            <defs><linearGradient id="g"><stop offset="0" stop-color="#e06020"/>
                <stop offset="1" stop-color="#2060e0"/></linearGradient></defs>
            <path d="M2 2h28v28H2z" fill="url(#g)"/>
        """.trimIndent())
        withIcons(mapOf(left to graphic, custom to graphic)) {
            fun thumbnail(slot: String, size: Int): Bitmap =
                (requireNotNull(IconThemeManager.resolveIconDrawableInfo(slot, size, ink)).drawable as BitmapDrawable).bitmap
            val sizes = 24..35
            val references = sizes.associateWith { thumbnail(left, it) }
            thumbnail(custom, 16) // All workers share the parsed document, but each requested bitmap is new.
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(4)
            try {
                val results = sizes.map { size -> pool.submit<Bitmap> {
                    start.await()
                    if (size % 2 == 0) thumbnail(custom, size)
                    else (requireNotNull(single(custom, size = size)).drawable as BitmapDrawable).bitmap
                } }
                start.countDown()
                for ((size, result) in sizes.zip(results)) {
                    val actual = result.get(10, TimeUnit.SECONDS)
                    assertTrue("gradient at $size px", references.getValue(size).sameAs(actual))
                    assertEquals(255, Color.alpha(actual.getPixel(size / 2, size / 2)))
                }
            } finally {
                pool.shutdownNow()
            }
        }
    }

    private fun KeyFaceIconInfo.drawn(): Bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888).also {
        if (tintWithTheme) drawable.setTint(ink)
        drawable.setBounds(0, 0, widthPx, heightPx)
        drawable.draw(Canvas(it))
    }

    private fun Bitmap.columns(start: Int = 0, count: Int = width) = IntArray(count * height).also {
        getPixels(it, 0, count, start, 0, count, height)
    }

    @Test fun explicitWideSlotUsesNaturalViewportAndKeepsTheOldSquareCache() = withIcons(mapOf(
        custom to svg("0 0 64 32", rect(0, 64, 32)),
        left to svg("0 0 32 32", rect(4, 8, 32)),
        right to svg("0 0 16 32", rect(3, 8, 32)),
        "noRatio" to """<svg xmlns="http://www.w3.org/2000/svg">${rect(1, 8, 10)}</svg>""",
        "fractional" to svg("0 0 6 5", rect(0, 6, 5)),
        "androidVector" to """<vector xmlns:android="http://schemas.android.com/apk/res/android" android:width="32dp" android:height="16dp" android:viewportWidth="32" android:viewportHeight="16"><path android:fillColor="#000000" android:pathData="M0,0L32,0L32,16Z"/></vector>""",
        "tooWide" to svg("0 0 1000000 1", rect(0, 1, 1))
    )) {
        val legacy = requireNotNull(IconThemeManager.resolveIconDrawableInfo(custom, 32, ink)).drawable as BitmapDrawable
        val square = requireNotNull(single(custom))
        assertSame(legacy.bitmap, (square.drawable as BitmapDrawable).bitmap)
        assertEquals(Color.TRANSPARENT, square.drawn().getPixel(0, 0))
        val wide = requireNotNull(single(custom, available = 100, wide = true))
        assertEquals(64 to 32, wide.widthPx to wide.heightPx)
        assertEquals(ink, wide.drawn().getPixel(0, 0))
        assertSame((wide.drawable as BitmapDrawable).bitmap,
            (requireNotNull(single(custom, 64, true)).drawable as BitmapDrawable).bitmap)
        assertNull(single(custom, 63, true))
        assertNull(single("tooWide", Int.MAX_VALUE, true))
        assertEquals(24, requireNotNull(single("fractional", 24, true, 20)).widthPx)
        val vector = requireNotNull(single("androidVector", 96, true))
        assertEquals(32 to 32, vector.widthPx to vector.heightPx)
        listOf(left, right, "noRatio").forEach { slot ->
            val unchanged = requireNotNull(single(slot, 96, true))
            assertEquals(32 to 32, unchanged.widthPx to unchanged.heightPx)
            assertSame((requireNotNull(single(slot)).drawable as BitmapDrawable).bitmap,
                (unchanged.drawable as BitmapDrawable).bitmap)
        }
    }

    @Test fun anExactFitWithARepeatingAspectRatioDoesNotNeedAnExtraPixel() = withIcons(mapOf(
        custom to svg("0 0 29 14", rect(0, 29, 14))
    )) {
        val exact = requireNotNull(single(custom, available = 116, wide = true, size = 56))
        assertEquals(116 to 56, exact.widthPx to exact.heightPx)
        assertEquals(ink, exact.drawn().getPixel(115, 55))
        assertNull(single(custom, available = 115, wide = true, size = 56))
    }

    @Test fun compactCompositeKeepsBothStrokesAtFullHeightBetweenWidthBuckets() = withIcons(mapOf(
        custom to svg("0 0 87 66.4", """<path d="M12 0h8v66.4h-8z M53 0h8v66.4h-8z"/>""")
    )) {
        val square = requireNotNull(single(custom, available = 128, size = 64)).drawn()
        assertEquals(64, square.width)
        assertEquals(Color.TRANSPARENT, square.getPixel(15, 0))
        val exact = requireNotNull(single(custom, available = 84, wide = true, size = 64)).drawn()
        assertEquals(84 to 64, exact.width to exact.height)
        for (column in listOf(15, 54)) {
            assertEquals(ink, exact.getPixel(column, 0))
            assertEquals(ink, exact.getPixel(column, 63))
        }
        assertNull(single(custom, available = 83, wide = true, size = 64))
    }

    @Test fun slotDisplayRequiresAnSvgRootButNotAViewBox() {
        val withoutViewBox = """<svg xmlns="http://www.w3.org/2000/svg">${rect(1, 8, 10)}</svg>"""
        val otherNamespace = """<svg xmlns="urn:example:artwork"/>"""
        withIcons(mapOf(left to withoutViewBox, right to otherNamespace)) {
            assertTrue(IconThemeManager.isInlineSvg(withoutViewBox))
            val square = requireNotNull(single(left, wide = true))
            assertEquals(32 to 32, square.widthPx to square.heightPx)
            assertTrue(square.drawn().columns().any { Color.alpha(it) != 0 })
            assertFalse(IconThemeManager.isInlineSvg(otherNamespace))
            assertNull(single(right, wide = true))
            assertNull(single(right))
            assertNull(pair(64))
        }
    }

    @Test fun watercolorPairMatchesBothIndependentlyRenderedLetterCellsPixelForPixel() {
        val relative = "src/main/assets/bundled/icon_themes/水彩.json"
        val fallback = relative.replaceFirst("src/main/assets", "src/test/resources")
        val file = listOf(File(relative), File("app/$relative"), File(fallback), File("app/$fallback"))
            .first { it.isFile }
        val icons = Json.parseToJsonElement(file.readText()).jsonObject.getValue("icons").jsonObject
        withIcons(listOf(left, right).associateWith { icons.getValue(it).jsonPrimitive.content }) {
            val combined = requireNotNull(pair(180, 64))
            assertEquals(128 to 64, combined.widthPx to combined.heightPx)
            val bitmap = combined.drawn()
            for ((index, slot) in listOf(left, right).withIndex()) {
                val single = requireNotNull(single(slot, size = 64)).drawn()
                assertTrue(single.columns().any { Color.alpha(it) > 0 })
                assertArrayEquals(single.columns(), bitmap.columns(index * 64, 64))
            }
        }
    }

    @Test fun narrowPairRemovesOnlyTransparentColumnsAndKeepsEachInkPolicy() = withIcons(mapOf(
        left to svg("0 0 32 32", rect(10, 8, 32)),
        right to svg("0 0 32 32", rect(14, 5, 32) + rect(19, 5, 32, "#F06080"))
    )) {
        val compact = requireNotNull(pair(19))
        assertEquals(19 to 32, compact.widthPx to compact.heightPx)
        val bitmap = compact.drawn()
        assertArrayEquals(requireNotNull(single(left)).drawn().columns(10, 8), bitmap.columns(0, 8))
        assertArrayEquals(requireNotNull(single(right)).drawn().columns(14, 10), bitmap.columns(9, 10))
        assertEquals(ink, bitmap.getPixel(2, 16))
        assertEquals(ink, bitmap.getPixel(10, 16))
        assertEquals(Color.rgb(240, 96, 128), bitmap.getPixel(18, 16))
        assertTrue(bitmap.columns(8, 1).all { Color.alpha(it) == 0 })
        assertNull(pair(17))
    }

    @Test fun narrowNineKeyGroupsScaleTogetherAndKeepEveryLetterInOrder() {
        val slots = "wxyz".map { "keys.letter.$it" }
        val colors = listOf("#f06080", "#f0a050", "#50a060", "#a080f0")
        val icons = slots.zip(colors).associate { (slot, color) ->
            slot to svg("0 0 32 32", rect(0, 32, 32) + rect(0, 8, 32, color))
        }
        withIcons(icons) {
            for (letters in listOf(slots.take(3), slots)) {
                val fullSize = requireNotNull(IconThemeManager.resolveKeyFaceIcon(null, letters, 32, 160, ink, false))
                assertEquals(letters.size * 32 to 32, fullSize.widthPx to fullSize.heightPx)
                val width = letters.size * 16
                val compact = requireNotNull(IconThemeManager.resolveKeyFaceIcon(null, letters, 32, width, ink, false))
                assertEquals(width to 16, compact.widthPx to compact.heightPx)
                val bitmap = compact.drawn()
                for (index in letters.indices) {
                    assertEquals(Color.parseColor(colors[index]), bitmap.getPixel(index * 16 + 1, 15))
                    assertEquals(ink, bitmap.getPixel(index * 16 + 15, 15))
                }
            }
            IconThemeManager.activeTheme = IconThemeManager.activeTheme.copy(icons = icons - slots.last())
            assertNull(IconThemeManager.resolveKeyFaceIcon(null, slots, 32, 64, ink, false))
        }
    }

    @Test fun pairRequiresBothValidLettersFromTheCurrentlySelectedTheme() {
        val filled = svg("0 0 32 32", rect(0, 32, 32))
        withIcons(mapOf(left to filled, right to filled)) {
            assertNotNull(pair(64))
            assertNull(pair(63))
            assertNull(IconThemeManager.resolveKeyFaceIcon(custom, listOf(left, right), 32, 64, ink, true))
            for (invalid in listOf(null, "☆", "<svg><", svg("0 0 32 32", ""))) {
                val icons = if (invalid == null) mapOf(left to filled) else mapOf(left to filled, right to invalid)
                IconThemeManager.activeTheme = IconThemeManager.activeTheme.copy(icons = icons)
                assertNull(pair(64))
            }
            IconThemeManager.activeTheme = IconThemeManager.activeTheme.copy(icons = mapOf(
                left to filled, right to svg("0 0 32 32", rect(10, 2, 32))))
            assertTrue(requireNotNull(pair(64)).drawn().columns(32, 10).all { Color.alpha(it) == 0 })
        }
    }
}
