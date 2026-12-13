/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.dokar.quickjs.binding.function
import com.google.android.material.button.MaterialButton
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.input.FcitxInputMethodService
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The original 2048 script pads every tile with blank lines, including empty tiles. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28, 35], qualifiers = "zh-rCN-w393dp-h851dp-xhdpi",
    application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class JsAppButtonLabelTest {
    private suspend fun gameSpec(): JsonObject {
        val js = JsVoiceRuntime.create()
        return try {
            JsVoiceStubNatives.install(js, "zh-CN")
            js.function("__n_appSettings") { _ -> null }
            val script = requireNotNull(javaClass.getResource("/js/foxy-2048-v1.0.3.js")).readText()
            JsVoiceRuntime.initialize(js, JsVoicePrelude.SOURCE + "\n" + script)
            JsVoiceRuntime.prepareAppCallbacks(js)
            val outcome = JsVoiceInvoker.call({ js.evaluate<String>(it) }, "app", """
                {"appId":"xingzhi_2048","event":"open","settings":{}}
            """.trimIndent(), 5_000)
            assertNull(outcome.error)
            requireNotNull(outcome.result).jsonObject
        } finally { js.close() }
    }

    private fun withDialog(spec: JsonObject, widthDp: Int = 380, tools: JsAppPanelTools? = null,
        check: (JsAppDialog, ViewGroup, MutableList<String>) -> Unit) {
        val service = Robolectric.buildService(FcitxInputMethodService::class.java).get()
        val events = mutableListOf<String>()
        val dialog = JsAppDialog(service, { id, _ -> events += id }, { service.jsAppInputConnection = null }, tools = tools)
        try {
            dialog.render(spec)
            dialog.show()
            val root = dialog.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
            val density = root.resources.displayMetrics.density
            root.measure(View.MeasureSpec.makeMeasureSpec((widthDp * density).toInt(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec((600 * density).toInt(), View.MeasureSpec.AT_MOST))
            root.layout(0, 0, root.measuredWidth, root.measuredHeight)
            check(dialog, root, events)
        } finally { dialog.dismiss() }
    }

    @Test fun originalGameKeepsEmptyTilesBlankAndNumbersCentered() = runBlocking {
        val tools = JsAppPanelTools("2048", listOf(JsAppPanelEntry(
            JsAppButtonBinding.Target("js:llm-assistant", "llm_assistant"), "AI 助手")), { _ -> })
        withDialog(gameSpec(), tools = tools) { dialog, root, events ->
            val buttons = descendants(root).filterIsInstance<MaterialButton>()
            assertEquals(1, descendants(root).filterIsInstance<TextView>().count { it.text.toString() == "2048" })
            val cells = buttons.filter { it.tag?.toString()?.matches(Regex("c[0-3]_[0-3]")) == true }
            assertEquals(16, cells.size)
            assertEquals(14, cells.count { it.text.toString().replace("\u00a0", "").isBlank() })
            for (cell in cells) {
                assertEquals(3, cell.lineCount)
                assertEquals(Gravity.CENTER, cell.gravity)
                assertNull(cell.ellipsize)
                assertTrue((0 until cell.lineCount).all { cell.layout.getEllipsisCount(it) == 0 })
                assertEquals(cell.layout.width / 2f,
                    (cell.layout.getLineLeft(1) + cell.layout.getLineRight(1)) / 2f, 1f)
                val textCenter = cell.totalPaddingTop +
                    (cell.layout.getLineTop(1) + cell.layout.getLineBottom(1)) / 2f
                assertEquals("The number's line must be centered in the tile", cell.height / 2f, textCenter, 2f)
                assertTrue(cell.height >= cell.lineHeight * 3)
                assertEquals(cells.first().height, cell.height)
            }
            val left = buttons.single { it.tag == "move_left" }
            assertEquals(left.textSize, cells.first().textSize, 0f)
            assertTrue(cells.first().height > left.height)
            assertTrue(buttons.all { it.height >= (48 * root.resources.displayMetrics.density).toInt() })
            exportPreview(root)
            left.performClick()
            assertEquals(listOf("move_left"), events)
            dialog.setBusy(true)
            assertTrue(cells.none { it.isEnabled })
            dialog.setBusy(false)
            dialog.setEnabled("c0_0", false)
            assertFalse(cells.single { it.tag == "c0_0" }.isEnabled)
        }
    }

    @Test fun paddedLargeNumbersAndLongActionsWrapWithoutTruncationAtLargeFontScale() {
        RuntimeEnvironment.setFontScale(1.5f)
        try {
            withDialog(Json.parseToJsonElement("""{"layout":{"type":"column","children":[
                {"type":"row","children":[
                    {"type":"button","id":"value","label":"\u00a0\n131072\n\u00a0","weight":1},
                    {"type":"button","id":"blank","label":"\u00a0\n\u00a0\n\u00a0","weight":1}]},
                {"type":"actions","children":[{"type":"button","id":"long",
                    "label":"保存完整编辑内容并确认返回到上一页面继续操作"}]}]}}""").jsonObject, widthDp = 240) { _, root, _ ->
                descendants(root).forEach { it.layoutDirection = View.LAYOUT_DIRECTION_RTL }
                root.measure(View.MeasureSpec.makeMeasureSpec(root.width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                root.layout(0, 0, root.measuredWidth, root.measuredHeight)
                val buttons = descendants(root).filterIsInstance<MaterialButton>()
                for (button in buttons) {
                    assertNull(button.ellipsize)
                    assertEquals(button.text.length, button.layout.getLineEnd(button.lineCount - 1))
                    assertTrue(button.height >= button.layout.height + button.compoundPaddingTop + button.compoundPaddingBottom)
                    assertTrue((0 until button.lineCount).all { button.layout.getEllipsisCount(it) == 0 })
                }
                assertTrue(buttons.single { it.tag == "long" }.lineCount >= 3)
                val value = buttons.single { it.tag == "value" }
                assertTrue(value.text.toString().contains("131072"))
                val number = value.layout.text.toString()
                val numberStart = number.indexOf("131072")
                assertTrue((numberStart until numberStart + 6).all { value.layout.getLineForOffset(it) < value.lineCount })
            }
        } finally { RuntimeEnvironment.setFontScale(1f) }
    }

    @Test fun everyTileCanKeepTheOriginalGameLabelWhenTheBoardUpdates() = runBlocking {
        val spec = gameSpec()
        val values = listOf(2L, 4L, 8L, 16L, 32L, 64L, 128L, 256L,
            512L, 1024L, 2048L, 4096L, 8192L, 16384L, 65536L, 131072L)
        fun labels(element: JsonElement): JsonElement = when (element) {
            is JsonObject -> {
                val id = element.text("id")
                if (element.text("type") == "button" && id.matches(Regex("c[0-3]_[0-3]"))) {
                    val index = id[1].digitToInt() * 4 + id[3].digitToInt()
                    JsonObject(element + ("label" to JsonPrimitive("\u00a0\n${values[index]}\n\u00a0")))
                } else JsonObject(element.mapValues { (_, value) -> labels(value) })
            }
            is JsonArray -> JsonArray(element.map(::labels))
            else -> element
        }
        withDialog(labels(spec).jsonObject) { dialog, root, _ ->
            val cells = descendants(root).filterIsInstance<MaterialButton>()
                .filter { it.tag?.toString()?.matches(Regex("c[0-3]_[0-3]")) == true }
            assertEquals(16, cells.size)
            assertEquals(1, cells.map { it.height }.distinct().size)
            for (cell in cells) {
                assertEquals(3, cell.lineCount)
                assertEquals(cell.text.length, cell.layout.getLineEnd(2))
                assertTrue((0 until cell.lineCount).all { cell.layout.getEllipsisCount(it) == 0 })
            }
            dialog.render(spec)
            val restored = descendants(dialog.findViewById(android.R.id.content)).filterIsInstance<TextView>()
                .filter { it.tag?.toString()?.matches(Regex("c[0-3]_[0-3]")) == true }
            assertEquals(14, restored.count { it.text.toString().replace("\u00a0", "").isBlank() })
        }
    }

    private fun exportPreview(root: View) {
        val prefix = System.getenv("JS_BUTTON_PREVIEW_PREFIX") ?: return
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        try {
            root.draw(Canvas(bitmap))
            File("$prefix-api${android.os.Build.VERSION.SDK_INT}.png").outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        } finally { bitmap.recycle() }
    }

    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup) {
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) }
    } else emptyList()
}
