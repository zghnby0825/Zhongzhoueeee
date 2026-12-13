/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.theme

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.Drawable
import androidx.appcompat.content.res.AppCompatResources
import com.caverock.androidsvg.SVG
import java.io.File
import kotlinx.serialization.json.Json
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28, 35], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class LookupIconRenderingTest {
    private val assets = File("src/main/assets/bundled")
    private fun source(name: String) = File(assets, "icon_sources/$name").readText()
    // 自用版把水彩图标主题移入测试夹具（内容与 skins/watercolor.tgskin 内的一致）。
    private fun bundledIconTheme(name: String): String = listOf(
        "src/main/assets/bundled/icon_themes/$name",
        "app/src/main/assets/bundled/icon_themes/$name",
        "src/test/resources/bundled/icon_themes/$name",
        "app/src/test/resources/bundled/icon_themes/$name"
    ).map { File(it) }.first { it.isFile }.readText()

    private fun svgBitmap(svg: String, width: Int, height: Int) =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bitmap ->
            SVG.getFromString(svg).renderToCanvas(Canvas(bitmap), RectF(0f, 0f, width.toFloat(), height.toFloat()))
        }

    private fun drawableBitmap(drawable: Drawable, width: Int, height: Int) =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bitmap ->
            drawable.setBounds(0, 0, width, height)
            drawable.draw(Canvas(bitmap))
        }

    private fun assertSameVisibleShape(label: String, expected: Bitmap, actual: Bitmap) {
        var intersection = 0
        var union = 0
        for (y in 0 until expected.height) for (x in 0 until expected.width) {
            val referenceInk = Color.alpha(expected.getPixel(x, y)) >= 128
            val actualInk = Color.alpha(actual.getPixel(x, y)) >= 128
            if (referenceInk && actualInk) intersection++
            if (referenceInk || actualInk) union++
        }
        assertTrue("$label must contain visible ink", union > 100)
        // SVG arcs and VectorDrawable arcs may differ at antialiased boundaries.
        assertTrue("$label changed its outline or filled a hole: $intersection/$union",
            intersection.toDouble() / union >= 0.97)
    }

    private fun opaqueColors(bitmap: Bitmap): Set<Int> = buildSet {
        for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
            val color = bitmap.getPixel(x, y)
            if (Color.alpha(color) == 255) add(color)
        }
    }

    @Test fun defaultDrawablesKeepTheOriginalContoursTransformsAndHoles() {
        val context = RuntimeEnvironment.getApplication()
        for ((name, resource) in listOf(
            "zdic-toolbar-default.svg" to R.drawable.ic_zdic_24,
            "baidu-baike-toolbar-default.svg" to R.drawable.ic_baidu_baike_24,
            "today-toolbar-default.svg" to R.drawable.ic_today_24,
        )) {
            val expected = svgBitmap(source(name), 192, 192)
            val actual = drawableBitmap(requireNotNull(AppCompatResources.getDrawable(context, resource)), 192, 192)
            try {
                assertSameVisibleShape(name, expected, actual)
            } finally {
                expected.recycle()
                actual.recycle()
            }
        }
    }

    @Test fun watercolorParserKeepsTheOriginalColorAndWideSpaceGraphic() {
        val previous = IconThemeManager.activeTheme
        try {
            IconThemeManager.activeTheme = Json.decodeFromString<IconTheme>(
                bundledIconTheme("水彩.json")
            )
            for ((slot, name) in mapOf(
                "toolbar.js_app.zdic_lookup" to "zdic-toolbar.svg",
                "toolbar.js_app.baidu_baike" to "baidu-baike-toolbar-v2-adjusted.svg",
                "toolbar.js_app.today" to "today-toolbar-red-outlined.svg",
                "keys.space" to "U+537F.svg",
            )) {
                val (drawable, tintWithTheme) = if (slot == "keys.space") {
                    val info = requireNotNull(IconThemeManager.resolveKeyFaceIcon(
                        slot = slot, letterSlots = null, sizePx = 96, availableWidthPx = 1024,
                        inkColor = Color.BLACK, allowWideSlot = true,
                    ))
                    info.drawable to info.tintWithTheme
                } else {
                    val info = requireNotNull(IconThemeManager.resolveIconDrawableInfo(slot, sizePx = 256))
                    info.drawable to info.tintWithTheme
                }
                assertFalse("$slot must retain its own palette", tintWithTheme)
                val width = drawable.intrinsicWidth
                val height = drawable.intrinsicHeight
                assertTrue("$slot has invalid dimensions", width > 0 && height > 0)
                if (slot == "keys.space") assertTrue("The space graphic must keep its wide aspect ratio", width > height * 3)
                val expected = svgBitmap(source(name), width, height)
                val actual = drawableBitmap(drawable, width, height)
                try {
                    assertSameVisibleShape(slot, expected, actual)
                    val colors = opaqueColors(expected)
                    assertTrue("$slot original should contain multiple colors", colors.size > 1)
                    assertTrue("$slot lost original colors", opaqueColors(actual).containsAll(colors))
                } finally {
                    expected.recycle()
                    actual.recycle()
                }
            }
        } finally {
            IconThemeManager.activeTheme = previous
        }
    }
}
