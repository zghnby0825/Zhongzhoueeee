package org.fcitx.fcitx5.android.input.keyboard

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.widget.ImageView
import androidx.core.view.descendants
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.core.FcitxKeyMapping
import org.fcitx.fcitx5.android.data.prefs.SplitKeyboardStateManager
import org.fcitx.fcitx5.android.data.theme.IconTheme
import org.fcitx.fcitx5.android.data.theme.IconThemeManager
import org.fcitx.fcitx5.android.data.theme.ThemePreset
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.fcitx.fcitx5.android.ui.main.settings.behavior.utils.LayoutJsonUtils
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28, 35], qualifiers = "w393dp-h851dp-xhdpi", application = FcitxApplication::class,
    shadows = [EditorApplicationShadow::class])
class BundledKeyFaceIconTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val assets = listOf(
        "src/main/assets/bundled",
        "app/src/main/assets/bundled",
        "src/test/resources/bundled",
        "app/src/test/resources/bundled"
    ).map { File(it) }.first { File(it, "icon_themes/水彩.json").isFile }
    private val watercolor by lazy { Json.decodeFromString<IconTheme>(File(assets, "icon_themes/水彩.json").readText()) }

    private fun layout(name: String) = Json.parseToJsonElement(
        File(assets, "keyboard_layouts/TextKeyboardLayout.$name.json").readText()
    ).jsonObject

    private fun keys(row: JsonArray) = row.map { element ->
        requireNotNull(LayoutJsonUtils.createKeyDef(requireNotNull(LayoutJsonUtils.parseKeyJson(element.jsonObject))))
    }

    private fun keyboard(rows: List<List<KeyDef>>): BaseKeyboard {
        SplitKeyboardStateManager.init(context)
        return object : BaseKeyboard(context, ThemePreset.PixelLight, { rows }, { null }) {
            override fun currentLayoutSignature() = "key-face-test"
        }
    }

    private fun measure(view: View, widthDp: Int, heightDp: Int) {
        val density = context.resources.displayMetrics.density
        view.measure(View.MeasureSpec.makeMeasureSpec((widthDp * density).roundToInt(), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec((heightDp * density).roundToInt(), View.MeasureSpec.EXACTLY))
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
    }

    private fun face(definition: KeyDef): AltTextKeyView {
        val key = keyboard(listOf(listOf(definition))).descendants.filterIsInstance<AltTextKeyView>().single()
        measure(key, 80, 56)
        return key
    }

    private fun inkHeight(image: ImageView, start: Int = 0, end: Int = image.width): Int {
        val bitmap = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
        return try {
            image.draw(Canvas(bitmap))
            val rows = (0 until bitmap.height).filter { row ->
                (start until end).any { column -> Color.alpha(bitmap.getPixel(column, row)) != 0 }
            }
            rows.last() - rows.first() + 1
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun allDatongPairsUseBothWatercolorLettersAtSingleLetterInkHeight() {
        val rows = layout("大同-9+18+26keys").getValue("rime").jsonObject.getValue("wanxiang_zrm_18keys")
            .jsonObject.getValue("default").jsonArray
        val definitions = rows.map { keys(it.jsonArray) }
        val pairs = definitions.flatten().filter { it.effectiveLetterIconSlots?.size == 2 }
        assertEquals(listOf("W E", "R T", "I O", "S D", "F G", "J K", "X C", "B N"),
            pairs.map { (it.appearance as KeyDef.Appearance.AltText).displayText })
        val previous = IconThemeManager.activeTheme
        try {
            IconThemeManager.activeTheme = watercolor
            val keyboard = keyboard(definitions)
            measure(keyboard, 360, 280)
            val views = keyboard.descendants.filterIsInstance<AltTextKeyView>().associateBy { it.mainText.text.toString() }
            val digitSlots = "1234567890".map { "keys.numpad.$it" }
            val digitFaces = keyboard.descendants.filterIsInstance<IconTextKeyView>().filter { it.themedIconSlot in digitSlots }.toList()
            assertEquals(digitSlots, digitFaces.map { it.themedIconSlot })
            assertTrue(digitFaces.all { it.img.visibility == View.VISIBLE })
            for (definition in pairs) {
                val label = (definition.appearance as KeyDef.Appearance.AltText).displayText
                val letters = label.split(' ')
                val pair = views.getValue(label)
                assertEquals(label, pair.contentDescription)
                assertEquals(View.GONE, pair.mainText.visibility)
                val middle = pair.img.width / 2
                val first = face(AlphabetKey(letters.first(), "!")).img
                val second = face(AlphabetKey(letters.last(), "!")).img
                assertEquals("$label first", inkHeight(first), inkHeight(pair.img, 0, middle))
                assertEquals("$label second", inkHeight(second), inkHeight(pair.img, middle, pair.img.width))
            }
            val key = face(pairs.first())
            IconThemeManager.activeTheme = watercolor.copy(icons = watercolor.icons - "keys.letter.e")
            key.reapplyIconThemeOverride()
            assertEquals(View.GONE, key.img.visibility)
            assertEquals(View.VISIBLE, key.mainText.visibility)
            assertEquals("W E", key.mainText.text.toString())
        } finally {
            IconThemeManager.activeTheme = previous
        }
    }

    @Test fun sandyNineKeyLayoutShowsEveryWatercolorLetterGroup() {
        val t9 = layout("Sandy-数字行26+万象九键").getValue("rime").jsonObject.getValue("wanxiang_t9").jsonObject
        val definitions = t9.getValue("default").jsonArray.map { keys(it.jsonArray) }
        val labels = listOf("abc", "def", "ghi", "jkl", "mno", "pqrs", "tuv", "wxyz")
        val previous = IconThemeManager.activeTheme
        try {
            IconThemeManager.activeTheme = watercolor
            val keyboard = keyboard(definitions)
            measure(keyboard, 360, 280)
            val groups = keyboard.descendants.filterIsInstance<AltTextKeyView>()
                .filter { it.themedLetterIconSlots != null }.associateBy { it.mainText.text.toString() }
            assertEquals(labels.toSet(), groups.keys)
            for ((label, view) in groups) {
                assertEquals(label.map { "keys.letter.$it" }, view.themedLetterIconSlots)
                assertEquals(label, view.contentDescription)
                assertEquals(View.GONE, view.mainText.visibility)
                assertEquals(View.VISIBLE, view.img.visibility)
                assertTrue(view.img.width in 1..(view.width - 2 * view.keyFaceHorizontalInset))
                assertTrue(inkHeight(view.img) > 0)
            }
            val abc = groups.getValue("abc")
            IconThemeManager.activeTheme = watercolor.copy(icons = watercolor.icons - "keys.letter.c")
            abc.reapplyIconThemeOverride()
            assertEquals(View.GONE, abc.img.visibility)
            assertEquals(View.VISIBLE, abc.mainText.visibility)
            assertEquals("abc", abc.mainText.text.toString())
        } finally {
            IconThemeManager.activeTheme = previous
        }
    }

    @Test fun aNarrowFourLetterKeySharesItsSizeWithLettersAcrossRows() {
        val square = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><rect width="24" height="24"/></svg>"""
        val icons = ("abcdefpqrswxyz".map { "keys.letter.$it" } + "keys.numpad.1").associateWith { square }
        val iconTheme = IconTheme("Shared letter size", icons = icons)
        val previous = IconThemeManager.activeTheme
        fun group(label: String, code: String, width: Float) = MacroKey(
            label = code, displayText = label, percentWidth = width,
            tap = MacroAction(listOf(MacroStep.Tap(listOf(KeyRef.Fcitx(code)))))
        )
        try {
            IconThemeManager.activeTheme = iconTheme
            val keyboard = keyboard(listOf(
                listOf(
                    AlphabetKey("A", "!", weight = 0.25f),
                    AlphabetKey("B", "!", displayText = "BC", weight = 0.25f),
                    group("DEF", "3", 0.25f),
                    NumPadKey("1", FcitxKeyMapping.FcitxKey_KP_1, percentWidth = 0.25f)
                ),
                listOf(group("WXYZ", "9", 0.25f), group("PQRS", "7", 0.4f), PlaceholderKey(percentWidth = 0.35f))
            ))
            val letters = keyboard.descendants.filterIsInstance<AltTextKeyView>()
                .filter { it.iconLayer?.isLetterIcon == true }.associateBy { it.mainText.text.toString() }
            val number = keyboard.descendants.filterIsInstance<IconTextKeyView>().single()
            val limitingKey = letters.getValue("WXYZ")
            assertEquals(setOf("A", "BC", "DEF", "PQRS", "WXYZ"), letters.keys)

            measure(keyboard, 480, 160)
            val fullSize = letters.getValue("A").img.height
            assertTrue("full size", fullSize > 0)
            assertTrue(letters.values.all { it.img.visibility == View.VISIBLE && it.img.height == fullSize })

            measure(keyboard, 340, 160)
            val sharedSize = (limitingKey.width - 2 * limitingKey.keyFaceHorizontalInset) / 4
            assertTrue("the four-letter key needs to shrink", sharedSize in 1 until fullSize)
            for ((label, key) in letters) {
                assertEquals(label, View.VISIBLE, key.img.visibility)
                assertEquals(label, sharedSize, key.img.height)
                assertEquals(label, label.length * sharedSize, key.img.width)
                assertEquals(label, sharedSize, inkHeight(key.img))
            }
            assertEquals(fullSize, number.img.height)

            IconThemeManager.activeTheme = iconTheme.copy(icons = icons - "keys.letter.z")
            keyboard.refreshIconTheme()
            measure(keyboard, 340, 160)
            assertEquals(View.GONE, limitingKey.img.visibility)
            assertEquals(View.VISIBLE, limitingKey.mainText.visibility)
            assertTrue(letters.values.filter { it !== limitingKey }.all { it.img.height == fullSize })

            IconThemeManager.activeTheme = iconTheme
            keyboard.refreshIconTheme()
            measure(keyboard, 340, 160)
            assertTrue(letters.values.all { it.img.height == sharedSize })
            measure(keyboard, 480, 160)
            assertTrue(letters.values.all { it.img.height == fullSize })
        } finally {
            IconThemeManager.activeTheme = previous
        }
    }

    @Test fun sandyMainRowsAndBothNumberPadsUseTheSameWatercolorSlots() {
        val sandy = layout("Sandy-数字行26+万象九键")
        val rime = sandy.getValue("rime").jsonObject
        val mainRows = listOf(sandy.getValue("default")) + listOf("default", "wanxiang", "wanxiang_english").map(rime::getValue)
        val digits = "1234567890".map { "keys.numpad.$it" }
        for (rows in mainRows) {
            val row = keys(rows.jsonArray.first().jsonArray)
            assertEquals(digits, row.map { it.effectiveIconSlot })
            assertNotNull((row.first() as MacroKey).longPress)
        }
        val arithmetic = mapOf("+" to "add", "-" to "subtract", "*" to "multiply", "/" to "divide", "=" to "equal", "." to "decimal")
        val previous = IconThemeManager.activeTheme
        try {
            IconThemeManager.activeTheme = watercolor
            for (rows in sandy.getValue("数字").jsonObject.values) {
                val macros = rows.jsonArray.flatMap { keys(it.jsonArray) }.filterIsInstance<MacroKey>()
                val numbered = macros.filter { it.label.length == 1 && it.label[0] in '0'..'9' }
                assertEquals(digits.toSet(), numbered.map { it.effectiveIconSlot }.toSet())
                for (key in numbered) assertEquals("keys.numpad.${key.label}", key.effectiveIconSlot)
                val first = face(numbered.first { it.label == "1" })
                assertEquals(View.VISIBLE, first.img.visibility)
                assertTrue(inkHeight(first.img) > 0)
                for ((label, suffix) in arithmetic) {
                    val key = macros.first { it.label == label }
                    assertEquals("keys.numpad.$suffix", key.effectiveIconSlot)
                    assertTrue(watercolor.icons.containsKey("keys.numpad.$suffix"))
                }
                assertNull(macros.first { it.label == "," }.effectiveIconSlot)
            }
        } finally {
            IconThemeManager.activeTheme = previous
        }
    }

    @Test fun numericInferenceChecksTheActionAndNeverOverridesAnExplicitSlot() {
        fun macro(label: String, vararg codes: String) = MacroKey(label, tap = MacroAction(codes.map {
            MacroStep.Tap(listOf(KeyRef.Fcitx(it)))
        }))
        assertNull(macro("2", "1").effectiveIconSlot)
        assertNull(macro("ABC", "KP_2").effectiveIconSlot)
        assertNull(macro("2", "2", "2").effectiveIconSlot)
        assertNull(macro(".", "period").effectiveIconSlot)
        assertEquals("keys.numpad.2", NumPadKey("2", FcitxKeyMapping.FcitxKey_KP_2).effectiveIconSlot)
        assertNull(NumPadKey("2", FcitxKeyMapping.FcitxKey_KP_1).effectiveIconSlot)
        assertEquals("keys.custom.2", macro("2", "KP_2").apply { iconSlotOverride = "keys.custom.2" }.effectiveIconSlot)
    }
}
