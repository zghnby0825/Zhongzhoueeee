/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import android.content.DialogInterface
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import com.google.android.material.button.MaterialButton
import java.io.File
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.SettingsUiPreferences
import org.fcitx.fcitx5.android.ui.common.WrappingActionRow
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.fcitx.fcitx5.android.utils.appContext
import org.fcitx.fcitx5.android.utils.settingsColor
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.roundToInt

/** The actual shared picker, including Material buttons, wrapping and the fixed dialog footer. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "zh-rCN-w393dp-h851dp-xhdpi", application = FcitxApplication::class,
    shadows = [EditorApplicationShadow::class])
class JsServiceModePickerTest {
    private fun descriptor(plugin: String, providerLabel: String, service: String, serviceLabel: String,
        vararg modes: Pair<String, String>) = JsServiceDescriptor(
        plugin, providerLabel, service, 1, serviceLabel, "This internal description must not repeat per mode",
        inputModes = modes.map { JsServiceInputMode(it.first, it.second) })

    private fun choices() = JsServiceModeBinding.choices(listOf(
        descriptor("js:z-provider", "插件甲", "text.z-assist", "文字处理", "zulu" to "润色", "alpha" to "翻译", "middle" to "摘要"),
        descriptor("js:a-provider", "插件乙", "text.assist", "另一服务", "polish" to "润色")))

    private fun create(choices: List<JsServiceModeBinding.Choice> = choices(),
        selected: JsServiceModeBinding.Target? = null, includeDefault: Boolean = false,
        onSelected: (JsServiceModeBinding.Choice?) -> Unit = {}): AlertDialog {
        val context = SettingsUiPreferences.themedContext(appContext, SettingsUiPreferences.read(appContext))
        return JsServiceModePicker.create(context, choices, selected, includeDefault, onSelected)
    }

    @Test fun providersAppearOnceWithShortModeLabelsAndNoRedundantSingleServiceHeading() {
        val choices = choices()
        val dialog = create(choices + choices.first())
        try {
            dialog.show()
            shadowOf(Looper.getMainLooper()).idle()
            val root = dialog.window!!.decorView
            val buttons = modeButtons(root)
            assertEquals(choices.map { it.target }, buttons.map { it.tag })
            assertEquals(listOf("润色", "翻译", "摘要", "润色"), buttons.map { it.text.toString() })
            assertEquals(listOf("插件甲", "插件乙"), headings(root).map { it.text.toString() })
            val visibleText = descendants(root).filterIsInstance<TextView>().map { it.text.toString() }
            assertFalse(visibleText.any { text -> choices.any { text == it.label || text == it.detail } })
            assertFalse(visibleText.contains("文字处理"))
            assertFalse(visibleText.any { it.contains("js:z-provider/") || it.contains("internal description") })
            assertFalse(descendants(root).filterIsInstance<MaterialButton>().any { it.tag == "text_processing" })
            assertTrue(descendants(root).filterIsInstance<WrappingActionRow>().all { it.gravity == Gravity.START })
        } finally { dialog.dismiss() }
    }

    @Test fun equalProviderAndServiceNamesStillSelectTheirOwnFullTargetExactlyOnce() {
        val choices = JsServiceModeBinding.choices(listOf(
            descriptor("js:first", "相同插件", "text.z-assist", "相同服务", "english" to "英语"),
            descriptor("js:first", "相同插件", "text.a-assist", "相同服务", "english" to "英语"),
            descriptor("js:second", "相同插件", "text.z-assist", "相同服务", "english" to "英语")))
        choices.forEach { expected ->
            val selected = mutableListOf<JsServiceModeBinding.Choice?>()
            val dialog = create(choices, onSelected = { selected += it })
            try {
                dialog.show()
                val root = dialog.window!!.decorView
                val headings = headings(root).map { it.text.toString() }
                assertEquals(1, headings.count { it == "相同插件 · first" })
                assertEquals(1, headings.count { it == "相同插件 · second" })
                assertTrue(headings.contains("相同服务 · text.z-assist"))
                assertTrue(headings.contains("相同服务 · text.a-assist"))
                val button = modeButtons(root).single { it.tag == expected.target }
                assertEquals("英语", button.text.toString())
                assertTrue(button.contentDescription.toString().contains(expected.pluginLabel))
                assertTrue(button.contentDescription.toString().contains(expected.serviceLabel))
                assertTrue(button.contentDescription.toString().contains(expected.target.pluginId.removePrefix("js:")))
                if (expected.target.pluginId == "js:first")
                    assertTrue(button.contentDescription.toString().contains(expected.target.serviceId))
                assertEquals(choices.size, modeButtons(root).map { it.contentDescription.toString() }.distinct().size)
                assertTrue(button.performClick())
                assertFalse(dialog.isShowing)
                button.performClick()
                assertEquals(listOf(expected), selected)
            } finally { dialog.dismiss() }
        }
    }

    @Test fun currentTargetAloneIsCheckedAndUsesPrimaryBoldTextOnTransparentButtons() {
        val choices = choices()
        val current = choices[1].target
        val dialog = create(choices, selected = current)
        try {
            dialog.show()
            val buttons = modeButtons(dialog.window!!.decorView)
            assertEquals(listOf(current), buttons.filter { it.isChecked }.map { it.tag })
            buttons.forEach { button ->
                val selected = button.tag == current
                assertEquals(selected, button.typeface.isBold)
                assertEquals(button.context.settingsColor(if (selected) androidx.appcompat.R.attr.colorPrimary
                    else com.google.android.material.R.attr.colorOnSurface), button.currentTextColor)
                assertEquals(Color.TRANSPARENT, button.backgroundTintList!!.defaultColor)
                assertEquals(0, button.strokeWidth)
            }
        } finally { dialog.dismiss() }
    }

    @Test fun optionalDefaultIsTheOnlyNullSelectionAndDismissesBeforeTheCallback() {
        val choices = choices()
        val selected = mutableListOf<JsServiceModeBinding.Choice?>()
        lateinit var dialog: AlertDialog
        dialog = create(choices, includeDefault = true) {
            assertFalse("The caller receives a selection after the dialog closes", dialog.isShowing)
            selected += it
        }
        try {
            dialog.show()
            val default = descendants(dialog.window!!.decorView).filterIsInstance<MaterialButton>()
                .single { it.tag == "text_processing" }
            assertEquals(appContext.getString(R.string.js_text_service_default), default.text.toString())
            assertEquals(choices.size, modeButtons(dialog.window!!.decorView).size)
            default.performClick()
            default.performClick()
            assertEquals(listOf<JsServiceModeBinding.Choice?>(null), selected)
        } finally { dialog.dismiss() }
    }

    @Test fun negativeButtonAndDialogCancellationNeverSelectAMode() {
        for (negativeButton in listOf(true, false)) {
            var selections = 0
            val dialog = create(includeDefault = true) { selections++ }
            try {
                dialog.show()
                if (negativeButton) dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick() else dialog.cancel()
                shadowOf(Looper.getMainLooper()).idle()
                assertFalse(dialog.isShowing)
                assertEquals(0, selections)
            } finally { dialog.dismiss() }
        }
    }

    @Test fun assistantModeNamesWrapCompactlyAndCurrentModeRemainsHighlighted() {
        val labels = listOf("简答", "润色", "纠正错别字", "调整语气", "成语接龙", "白话转文言", "中译英", "火星文")
        val ids = listOf("short", "polish", "proofread", "tone", "idiom", "classical", "toenglish", "martian")
        val choices = JsServiceModeBinding.choices(listOf(descriptor("js:llm-assistant", "LLM 助手",
            "text.assist", "LLM 助手", *ids.zip(labels).toTypedArray())))
        for (includeDefault in listOf(false, true)) {
            val dialog = create(choices, selected = choices[1].target, includeDefault = includeDefault)
            try {
                dialog.show()
                shadowOf(Looper.getMainLooper()).idle()
                val frame = dialog.findViewById<ViewGroup>(android.R.id.content)!!
                val root = frame.getChildAt(0) as ViewGroup
                val density = root.resources.displayMetrics.density
                root.measure(View.MeasureSpec.makeMeasureSpec((393 * density).roundToInt(), View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec((600 * density).roundToInt(), View.MeasureSpec.AT_MOST))
                root.layout(0, 0, root.measuredWidth, root.measuredHeight)
                val buttons = modeButtons(root)
                assertEquals(labels, buttons.map { it.text.toString() })
                assertEquals(listOf("LLM 助手"), headings(root).map { it.text.toString() })
                assertEquals(listOf(choices[1].target), buttons.filter { it.isChecked }.map { it.tag })
                assertTrue(buttons.map { it.top }.distinct().size > 1)
                assertEquals(buttons[0].top, buttons[1].top)
                buttons.forEach { assertCompleteText(it, "eight-mode preview") }
                capture(root, if (includeDefault) "toolbar-eight-modes" else "ime-eight-modes")
            } finally { dialog.dismiss() }
        }
    }

    @Test fun narrowLargeTextAndRtlKeepLabelsCompleteAndEveryModeScrollableWithFixedCancel() {
        val longLabel = "将这段较长文字润色为适合正式工作邮件使用的自然表达"
        val choices = JsServiceModeBinding.choices(listOf(
            descriptor("js:layout", "长文字处理插件", "text.assist", "文字处理",
                "polish" to "润色", "translate" to "翻译", "summary" to "摘要", "english" to "英语", "long" to longLabel),
            descriptor("js:many", "其他插件", "text.assist", "更多处理",
                *Array(32) { "mode-$it" to "模式 $it" })))
        try {
            for (widthDp in listOf(280, 393)) for (scale in listOf(1f, 2f)) for (rtl in listOf(false, true)) {
                RuntimeEnvironment.setFontScale(scale)
                val dialog = create(choices)
                try {
                    dialog.show()
                    shadowOf(Looper.getMainLooper()).idle()
                    val frame = dialog.findViewById<ViewGroup>(android.R.id.content)!!
                    val root = frame.getChildAt(0) as ViewGroup
                    val direction = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                    descendants(root).forEach { it.layoutDirection = direction }
                    val density = root.resources.displayMetrics.density
                    root.measure(View.MeasureSpec.makeMeasureSpec((widthDp * density).roundToInt(), View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec((600 * density).roundToInt(), View.MeasureSpec.AT_MOST))
                    root.layout(0, 0, root.measuredWidth, root.measuredHeight)
                    val case = "width=$widthDp scale=$scale rtl=$rtl"
                    val buttons = modeButtons(root)
                    assertEquals(case, choices.map { it.target }, buttons.map { it.tag })
                    buttons.forEach { button ->
                        val row = button.parent as WrappingActionRow
                        assertTrue("Touch target $case: "+button.text, button.height >= (48 * density).roundToInt() &&
                            button.width >= (48 * density).roundToInt())
                        assertTrue("Bounds $case: "+button.text, button.left >= 0 && button.right <= row.width &&
                            button.top >= 0 && button.bottom <= row.height)
                        assertCompleteText(button, case)
                    }
                    val firstRow = buttons.first().parent as WrappingActionRow
                    val first = firstRow.getChildAt(0)
                    if (rtl) assertEquals(case, firstRow.width - firstRow.paddingRight, first.right)
                    else assertEquals(case, firstRow.paddingLeft, first.left)
                    if (scale == 1f) {
                        assertEquals("Short labels must share a row $case", buttons[0].top, buttons[1].top)
                        assertTrue("The long label must wrap to another row $case", buttons[4].top > buttons[0].top)
                    }
                    val scroll = firstRow.parent.parent as ScrollView
                    assertFalse("IME content must not become focusable", scroll.isFocusable)
                    assertTrue("Content must scroll $case", scroll.getChildAt(0).height > scroll.height)
                    assertTrue("Content must be capped $case", scroll.height <= (280 * density).roundToInt())
                    val cancel = dialog.getButton(DialogInterface.BUTTON_NEGATIVE)
                    val cancelBounds = Rect(0, 0, cancel.width, cancel.height)
                    root.offsetDescendantRectToMyCoords(cancel, cancelBounds)
                    assertTrue("Cancel stays visible $case", cancelBounds.top >= 0 && cancelBounds.bottom <= root.height)
                    assertFalse("Cancel belongs to the fixed footer", descendants(scroll).contains(cancel))
                    val footerTop = cancelBounds.top
                    buttons.forEach { button ->
                        val requested = Rect(0, 0, button.width, button.height)
                        button.requestRectangleOnScreen(requested, true)
                        val bounds = Rect(0, 0, button.width, button.height)
                        scroll.offsetDescendantRectToMyCoords(button, bounds)
                        assertTrue("Mode cannot be reached $case: "+button.text,
                            bounds.top >= scroll.scrollY && bounds.bottom <= scroll.scrollY + scroll.height)
                    }
                    val after = Rect(0, 0, cancel.width, cancel.height)
                    root.offsetDescendantRectToMyCoords(cancel, after)
                    assertEquals("Scrolling moved the cancel footer $case", footerTop, after.top)
                    scroll.scrollTo(0, 0)
                    if (widthDp == 393 && scale == 1f && !rtl) capture(root, "grouped")
                    if (widthDp == 280 && scale == 2f && rtl) capture(root, "narrow-large-rtl")
                } finally { dialog.dismiss() }
            }
        } finally { RuntimeEnvironment.setFontScale(1f) }
    }

    private fun assertCompleteText(view: TextView, case: String) {
        val layout = requireNotNull(view.layout)
        assertTrue(case, layout.lineCount > 0)
        assertEquals("Incomplete label $case: "+view.text, view.text.length, layout.getLineEnd(layout.lineCount - 1))
        for (line in 0 until layout.lineCount) {
            assertEquals("Ellipsized label $case: "+view.text, 0, layout.getEllipsisCount(line))
            assertTrue("Clipped line $case: "+view.text,
                layout.getLineWidth(line) <= view.width - view.compoundPaddingLeft - view.compoundPaddingRight + 1f)
        }
        assertTrue("Clipped label height $case: "+view.text,
            layout.height <= view.height - view.compoundPaddingTop - view.compoundPaddingBottom)
    }

    private fun capture(root: View, name: String) {
        val prefix = System.getenv("TEXT_MODE_PREVIEW_PREFIX") ?: return
        val image = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(image)
            canvas.drawColor(root.context.settingsColor(com.google.android.material.R.attr.colorSurface))
            root.draw(canvas)
            File("$prefix-$name.png").apply { parentFile?.mkdirs() }.outputStream().use {
                assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { image.recycle() }
    }

    private fun modeButtons(root: View) = descendants(root).filterIsInstance<MaterialButton>()
        .filter { it.tag is JsServiceModeBinding.Target }
    private fun headings(root: View) = descendants(root).filterIsInstance<TextView>()
        .filter { ViewCompat.isAccessibilityHeading(it) }
    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup) {
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) }
    } else emptyList()
}
