/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.SystemClock
import android.text.InputType
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.preference.PreferenceManager
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.BundledPresets
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.IconTheme
import org.fcitx.fcitx5.android.data.theme.IconThemeManager
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.data.theme.ThemePreset
import org.fcitx.fcitx5.android.data.theme.ThemePrefs.KeyRippleMode
import org.fcitx.fcitx5.android.input.config.ConfigProvider
import org.fcitx.fcitx5.android.input.config.ConfigProviders
import org.fcitx.fcitx5.android.input.keyboard.AltTextKeyView
import org.fcitx.fcitx5.android.input.keyboard.BaseKeyboard
import org.fcitx.fcitx5.android.input.keyboard.IconTextKeyView
import org.fcitx.fcitx5.android.input.keyboard.ImageAltTextKeyView
import org.fcitx.fcitx5.android.input.keyboard.KeyView
import org.fcitx.fcitx5.android.input.keyboard.KeyboardWindow
import org.fcitx.fcitx5.android.input.keyboard.KeyboardWaterRippleView
import org.fcitx.fcitx5.android.input.keyboard.TextKeyView
import org.fcitx.fcitx5.android.input.keyboard.TextKeyboard
import org.fcitx.fcitx5.android.input.picker.PickerWindow
import org.fcitx.fcitx5.android.input.picker.SymbolPanelStyle
import org.fcitx.fcitx5.android.input.wm.InputWindowManager
import org.fcitx.fcitx5.android.ui.main.settings.im.RimeImportActivity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.util.UUID
import kotlin.math.abs

/** Real IME windows; fixtures stay in memory and all changed preferences are restored. */
@SdkSuppress(minSdkVersion = 29)
class ThemeLabelsDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun selectedTabColorsAndDualLabelBoundsInTheRealIme() {
        check(BuildConfig.DEBUG && context.packageName.endsWith(".debug"))
        val ime = "${context.packageName}/org.fcitx.fcitx5.android.input.FcitxInputMethodService"
        assertEquals("Enable the existing Debug IME before this test", ime,
            shell("settings get secure default_input_method"))
        val prefs = AppPrefs.getInstance()
        val themePrefs = ThemeManager.prefs
        val changed = listOf(themePrefs.normalModeTheme, themePrefs.followSystemDayNightTheme,
            themePrefs.moveMainTextForAltLabel, themePrefs.keyBorder,
            prefs.keyboard.keyboardHeightPercent, prefs.keyboard.keyboardHeightPercentLandscape,
            prefs.symbols.symbolPanelStyle)
        val previousValues = changed.associateWith { it.sharedPreferences.all[it.key] }
        val previousThemes = onMainValue { ThemeManager.getAllThemes().filterIsInstance<Theme.Custom>() }
        val previousProvider = ConfigProviders.provider
        val previousHardwareIme = shell("settings get secure show_ime_with_hard_keyboard")
        val suffix = UUID.randomUUID().toString()
        val light = ThemePreset.PixelLight.deriveCustomNoBackground("labels-light-$suffix").copy(
            genericActiveBackgroundColor = Color.WHITE,
            genericActiveForegroundColor = 0xff08744e.toInt(),
            accentKeyTextColor = Color.WHITE)
        val dark = ThemePreset.PixelDark.deriveCustomNoBackground("labels-dark-$suffix").copy(
            genericActiveBackgroundColor = 0xff173b32.toInt(),
            genericActiveForegroundColor = 0xff91f4cf.toInt(),
            accentKeyTextColor = Color.WHITE)
        val layout = fixtureLayout()
        var activity: Activity? = null
        try {
            onMain {
                ConfigProviders.provider = object : ConfigProvider by previousProvider {
                    override fun textKeyboardLayoutFile(): File? = null
                    override fun textKeyboardLayoutJson() = layout
                }
                ThemeManager.refreshThemes(previousThemes + listOf(light, dark))
                themePrefs.followSystemDayNightTheme.setValue(false)
                themePrefs.keyBorder.setValue(true)
                ThemeManager.setNormalModeTheme(light)
            }
            shell("settings put secure show_ime_with_hard_keyboard 1")
            activity = instrumentation.startActivitySync(Intent(context, RimeImportActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val editor = activity.findViewById<EditText>(R.id.direct_rime_test_editor)
            onMain {
                editor.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                editor.imeOptions = editor.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                editor.setText("")
                editor.requestFocus()
            }
            await("The test editor must own window focus") { editor.hasWindowFocus() && editor.isShown }
            tap(editor)
            onMain {
                (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                    .showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
            }
            await("The real input method must attach") { inputView() != null }

            for ((name, theme) in listOf("light" to light, "dark" to dark)) {
                onMain { ThemeManager.setNormalModeTheme(theme) }
                await("The real keyboard must apply $name") {
                    inputView()?.let { view -> keys(view).any { it.theme.name == theme.name } } == true
                }
                val fixedBounds = mutableMapOf<Int, List<Rect>>()
                for (move in listOf(false, true)) {
                    for (height in listOf(26, 36)) {
                        onMain {
                            themePrefs.moveMainTextForAltLabel.setValue(move)
                            prefs.keyboard.keyboardHeightPercent.setValue(height)
                            prefs.keyboard.keyboardHeightPercentLandscape.setValue(height)
                        }
                        await("The dual-label fixture must attach") {
                            inputView()?.let { view ->
                                keys(view).filterIsInstance<AltTextKeyView>().any {
                                    it.mainText.text.toString().equals("Q", ignoreCase = true) && it.altText1.text.toString() == "~"
                                }
                            } == true
                        }
                        settle()
                        onMain {
                            val visible = keys(checkNotNull(inputView())).toList()
                            val text = visible.filterIsInstance<AltTextKeyView>().first {
                                it.mainText.text.toString().equals("Q", ignoreCase = true)
                            }
                            val image = visible.filterIsInstance<ImageAltTextKeyView>().first()
                            assertLabelsInside(text, listOf(text.altText, text.altText1))
                            assertLabelsInside(image, listOf(image.altText, image.altText1))
                            val bounds = listOf(text.mainText, text.altText, text.altText1,
                                image.img, image.altText, image.altText1).map { Rect(it.left, it.top, it.right, it.bottom) }
                            if (move) assertEquals("Dual labels must not move when the preference changes",
                                fixedBounds[height], bounds)
                            else fixedBounds[height] = bounds
                        }
                        capture("keyboard-$name-move-$move-height-$height").recycle()
                    }
                }
                for (style in SymbolPanelStyle.entries) {
                    onMain { prefs.symbols.symbolPanelStyle.setValue(style) }
                    for (picker in listOf(PickerWindow.Key.Symbol, PickerWindow.Key.Emoji, PickerWindow.Key.Kaomoji)) {
                        onMain { windows(checkNotNull(inputView())).attachWindow(picker) }
                        await("$picker groups must attach in $style") { groupList()?.childCount?.let { it >= 2 } == true }
                        settle()
                        val second = onMainValue { checkNotNull(groupList()).getChildAt(1) as TextView }
                        val selectedName = onMainValue { second.text.toString() }
                        tap(second)
                        var selected: TextView? = null
                        await("The selected category must use its configured foreground") {
                            selected = groupList()?.let(::descendants)?.filterIsInstance<TextView>()?.firstOrNull {
                                it.isShown && it.text.toString() == selectedName &&
                                    it.currentTextColor == theme.genericActiveForegroundColor
                            }
                            selected != null
                        }
                        val bounds = onMainValue { screenBounds(checkNotNull(selected)) }
                        val bitmap = capture("picker-$name-$style-$picker")
                        try {
                            var foregroundPixels = 0
                            var backgroundPixels = 0
                            for (y in bounds.top until bounds.bottom) for (x in bounds.left until bounds.right) {
                                when (bitmap.getPixel(x, y)) {
                                    theme.genericActiveForegroundColor -> foregroundPixels++
                                    theme.genericActiveBackgroundColor -> backgroundPixels++
                                }
                            }
                            assertTrue("Selected label ink must reach the real screen", foregroundPixels > 5)
                            assertTrue("Selected background must reach the real screen", backgroundPixels > 50)
                        } finally { bitmap.recycle() }
                    }
                }
                onMain { windows(checkNotNull(inputView())).attachWindow(KeyboardWindow) }
            }
        } finally {
            onMain {
                activity?.finish()
                ConfigProviders.provider = previousProvider
                TextKeyboard.cachedLayoutJsonMap = null
                previousValues.forEach { (pref, value) ->
                    pref.sharedPreferences.edit().apply {
                        when (value) {
                            null -> remove(pref.key)
                            is String -> putString(pref.key, value)
                            is Boolean -> putBoolean(pref.key, value)
                            is Int -> putInt(pref.key, value)
                            else -> error("Unexpected saved preference type for ${pref.key}")
                        }
                    }.commit()
                }
                ThemeManager.refreshThemes(previousThemes)
            }
            if (previousHardwareIme == "null") shell("settings delete secure show_ime_with_hard_keyboard")
            else shell("settings put secure show_ime_with_hard_keyboard $previousHardwareIme")
        }
    }

    @Test fun bundledKeyFaceIconsInTheRealIme() {
        check(BuildConfig.DEBUG && context.packageName.endsWith(".debug"))
        val component = "${context.packageName}/org.fcitx.fcitx5.android.input.FcitxInputMethodService"
        assertEquals("Select this Debug IME before running the test", component, shell("settings get secure default_input_method"))
        assertNull("Do not interrupt an existing editor", onMainValue { inputView() })
        val hardware = shell("settings get secure show_ime_with_hard_keyboard")
        val prefs = AppPrefs.getInstance()
        val themePrefs = ThemeManager.prefs
        val iconPrefs = FcitxApplication.getInstance().directBootAwareContext.getSharedPreferences("icon_theme", Context.MODE_PRIVATE)
        iconPrefs.getString("active_icon_theme", null)?.let { selected ->
            waitForFixture("the original icon selection to finish loading") { IconThemeManager.activeTheme.name == selected }
        }
        val restores = listOf(
            savedPreference(iconPrefs, "active_icon_theme", false),
            savedPreference(themePrefs.normalModeTheme.sharedPreferences, themePrefs.normalModeTheme.key, false),
            savedPreference(prefs.keyboard.numericLayoutOverride.sharedPreferences, prefs.keyboard.numericLayoutOverride.key, false),
            savedPreference(prefs.internal.lastSymbolLayout.sharedPreferences, prefs.internal.lastSymbolLayout.key, false),
            savedPreference(themePrefs.wideKeyFaceIcons.sharedPreferences, themePrefs.wideKeyFaceIcons.key, true),
            savedPreference(themePrefs.showKeyAltLabels.sharedPreferences, themePrefs.showKeyAltLabels.key, true),
            savedPreference(themePrefs.followSystemDayNightTheme.sharedPreferences, themePrefs.followSystemDayNightTheme.key, true)
        )
        val originalProvider = ConfigProviders.provider
        val originalIcons = onMainValue { IconThemeManager.activeTheme }
        val originalTheme = onMainValue { ThemeManager.activeTheme }
        val originalNumeric = onMainValue { TextKeyboard.snapshotNumericLayoutOverride() }
        fun layoutAsset(name: String) = context.assets.open("bundled/keyboard_layouts/TextKeyboardLayout.$name.json")
            .bufferedReader().use { Json.parseToJsonElement(it.readText()).jsonObject }
        val datong = layoutAsset("大同-9+18+26keys").getValue("rime").jsonObject.getValue("wanxiang_zrm_18keys").jsonObject
        val sandy = layoutAsset("Sandy-数字行26+万象九键")
        val compactDatong = Json.parseToJsonElement(datong.toString().replace("\"W E\"", "\"WE\"")).jsonObject
        val datongFixture = JsonObject(mapOf("default" to compactDatong, "rime" to compactDatong))
        val nineKeys = sandy.getValue("rime").jsonObject.getValue("wanxiang_t9").jsonObject
        val nineKeyFixture = JsonObject(mapOf("default" to nineKeys, "rime" to nineKeys))
        val sandyDefault = JsonObject(sandy.getValue("rime").jsonObject.filterKeys {
            it == "default" || it == "__meta__" || it.startsWith("__variant__:")
        })
        val sandyFixture = JsonObject(sandy + ("rime" to sandyDefault))
        val watercolor = context.assets.open("bundled/icon_themes/水彩.json").bufferedReader().use {
            Json { ignoreUnknownKeys = true }.decodeFromString<IconTheme>(it.readText())
        }
        val pairs = listOf("WE", "R T", "I O", "S D", "F G", "J K", "X C", "B N")
        val nineKeyLabels = setOf("abc", "def", "ghi", "jkl", "mno", "pqrs", "tuv", "wxyz")
        val digits = "1234567890".map { "keys.numpad.$it" }
        fun installLayout(layout: JsonObject) {
            ConfigProviders.provider = object : ConfigProvider by originalProvider {
                override fun textKeyboardLayoutFile(): File? = null
                override fun textKeyboardLayoutJson() = layout
            }
            TextKeyboard.cachedLayoutJsonMap = null
            TextKeyboard.clearCachedKeyDefLayouts()
        }
        var activity: Activity? = null
        var editor: EditText? = null
        var fixtureKeyboard: BaseKeyboard? = null
        var primaryFailure: Throwable? = null
        try {
            onMain {
                installLayout(datongFixture)
                prefs.keyboard.numericLayoutOverride.setValue("数字")
                themePrefs.followSystemDayNightTheme.setValue(false)
                ThemeManager.setNormalModeTheme(ThemePreset.PixelLight)
                themePrefs.wideKeyFaceIcons.setValue(false)
                themePrefs.showKeyAltLabels.setValue(true)
                IconThemeManager.selectTheme(watercolor)
            }
            if (hardware != "1") shell("settings put secure show_ime_with_hard_keyboard 1")
            activity = instrumentation.startActivitySync(Intent(context, RimeImportActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val target = activity.findViewById<EditText>(R.id.direct_rime_test_editor)
            editor = target
            onMain {
                target.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                target.imeOptions = target.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                target.requestFocus()
            }
            waitForFixture("test editor focus") { target.hasWindowFocus() && target.isShown }
            tap(target)
            val inputManager = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            onMain { inputManager.restartInput(target); inputManager.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT) }
            fun visibleKeys() = inputView()?.takeIf { view ->
                target.hasWindowFocus() && view.service.currentInputEditorInfo?.let {
                    it.packageName == context.packageName && it.fieldId == R.id.direct_rime_test_editor &&
                        (it.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
                } == true
            }?.let { (windows(it).currentWindowOrNull() as? KeyboardWindow)?.currentKeyboard }
                ?.also { fixtureKeyboard = it }?.let(::keys)?.filter { it.width > 0 && it.height > 0 }?.toList().orEmpty()
            fun letterGroupViews() = visibleKeys().filterIsInstance<AltTextKeyView>().filter { it.themedLetterIconSlots != null }
            fun numberViews() = visibleKeys().filterIsInstance<AltTextKeyView>().filter { it.themedIconSlot in digits }
            fun switchKey(label: String) = visibleKeys().filterIsInstance<AltTextKeyView>().firstOrNull {
                it.def.viewId == R.id.button_layout_switch && it.mainText.text.toString() == label
            }
            waitForFixture("eight Datong pairs in the real editor") {
                val faces = letterGroupViews()
                faces.size == pairs.size && faces.all { it.img.isShown }
            }
            val bundledHeight = if (context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) 28 else 30
            assertEquals(bundledHeight, onMainValue { TextKeyboard.currentLayoutHeightPercentOverride() })
            fun capturePhase(name: String, boxes: () -> Map<String, ImageView>) {
                settle()
                val samples = onMainValue {
                    check(visibleKeys().isNotEmpty())
                    boxes().mapValues { (_, image) ->
                        assertTrue(image.isShown && image.width > 0 && image.height > 0)
                        val area = screenBounds(image)
                        assertEquals(image.width, area.width()); assertEquals(image.height, area.height())
                        area to Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888).also { image.draw(Canvas(it)) }
                    }
                }
                val grid = onMainValue {
                    val visible = visibleKeys().map(::screenBounds)
                    check(visible.isNotEmpty())
                    Rect().apply { visible.forEach { union(it) } }
                }
                try {
                    val screen = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                    try {
                        val dir = File(context.getExternalFilesDir(null), "test-evidence/key-face-icons")
                        check(dir.isDirectory || dir.mkdirs())
                        val crop = Bitmap.createBitmap(screen, grid.left, grid.top, grid.width(), grid.height())
                        try {
                            File(dir, "$name.png").outputStream().use { check(crop.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                        } finally { if (crop !== screen) crop.recycle() }
                        if (name == "sandy-row") verifySandyHints(screen, onMainValue { numberViews() }, dir)
                        for ((label, sample) in samples) {
                            val (area, expected) = sample
                            var ink = 0
                            var matches = 0
                            for (row in 0 until expected.height step 2) for (column in 0 until expected.width step 2) {
                                val pixel = expected.getPixel(column, row)
                                if (Color.alpha(pixel) < 245) continue
                                ink++
                                val actual = screen.getPixel(area.left + column, area.top + row)
                                if (abs(Color.red(pixel) - Color.red(actual)) <= 20 && abs(Color.green(pixel) - Color.green(actual)) <= 20 &&
                                    abs(Color.blue(pixel) - Color.blue(actual)) <= 20) matches++
                            }
                            assertTrue("$name $label: expected ink not visible ($matches/$ink)", ink >= 5 && matches >= 3 && matches * 3 >= ink)
                        }
                    } finally { screen.recycle() }
                } finally { samples.values.forEach { it.second.recycle() } }
            }
            capturePhase("datong") {
                val faces = letterGroupViews().associateBy { it.mainText.text.toString() }
                assertEquals(pairs.toSet(), faces.keys)
                faces.values.forEach { key ->
                    assertEquals(View.GONE, key.mainText.visibility)
                    assertTrue(key.img.width > key.img.height && key.img.width <= (key.img.parent as View).width - 2 * key.hMargin)
                }
                val top = visibleKeys().filterIsInstance<IconTextKeyView>().filter { it.themedIconSlot in digits }
                assertEquals(digits.toSet(), top.map { it.themedIconSlot }.toSet())
                faces.mapValues { it.value.img } + top.associate { it.themedIconSlot to it.img }
            }
            fun replaceLayout(layout: JsonObject) = onMain {
                installLayout(layout)
                val input = checkNotNull(inputView())
                val keyboard = windows(input).currentWindowOrNull() as KeyboardWindow
                keyboard.currentKeyboard?.clearReusableRowsCache()
                keyboard.refreshAllKeyboards()
                input.onKeyboardHeightSourceChanged()
            }
            replaceLayout(nineKeyFixture)
            waitForFixture("Sandy nine-key letter groups") {
                val faces = letterGroupViews()
                faces.map { it.mainText.text.toString() }.toSet() == nineKeyLabels && faces.all { it.img.isShown }
            }
            fun nineKeyIcons(): Map<String, ImageView> =
                letterGroupViews().associate { key ->
                    val label = key.mainText.text.toString()
                    assertEquals(label.map { "keys.letter.$it" }, key.themedLetterIconSlots)
                    assertEquals(label, key.contentDescription)
                    assertEquals(View.GONE, key.mainText.visibility)
                    assertTrue(key.img.width <= key.width - 2 * key.keyFaceHorizontalInset)
                    label to key.img
                }
            capturePhase("sandy-nine-key", ::nineKeyIcons)
            val (normalHeight, narrowWeight) = onMainValue {
                val key = letterGroupViews().first { it.mainText.text.toString() == "wxyz" }
                val height = key.img.height
                height to ((height * 1.5f + 2 * key.keyFaceHorizontalInset) / (key.parent as View).width)
            }
            val narrowNineKeys = JsonObject(nineKeys.mapValues { (_, rows) ->
                if (rows is JsonArray) JsonArray(rows.map { row ->
                    JsonArray(row.jsonArray.map { element ->
                        val key = element.jsonObject
                        if (key["displayText"] == JsonPrimitive("wxyz"))
                            JsonObject(key + ("weight" to JsonPrimitive(narrowWeight)))
                        else key
                    })
                }) else rows
            })
            replaceLayout(JsonObject(mapOf("default" to narrowNineKeys, "rime" to narrowNineKeys)))
            waitForFixture("one smaller icon size across the narrow nine-key layout") {
                val faces = letterGroupViews()
                faces.map { it.mainText.text.toString() }.toSet() == nineKeyLabels &&
                    faces.map { it.img.height }.distinct().singleOrNull()?.let { it in 1 until normalHeight } == true
            }
            capturePhase("sandy-nine-key-narrow", ::nineKeyIcons)
            replaceLayout(sandyFixture)
            waitForFixture("Sandy main digit row") { numberViews().size == 10 && switchKey("?123") != null && numberViews().all { it.img.isShown } }
            fun numberIcons(): Map<String, ImageView> {
                val faces = numberViews()
                assertEquals(digits.toSet(), faces.map { it.themedIconSlot }.toSet())
                assertTrue(faces.all { it.mainText.visibility == View.GONE && it.img.width == it.img.height })
                return faces.associate { checkNotNull(it.themedIconSlot) to it.img }
            }
            capturePhase("sandy-row", ::numberIcons)
            tap(onMainValue { checkNotNull(switchKey("?123")) })
            waitForFixture("Sandy numeric layout after tapping ?123") { switchKey("ABC") != null && numberViews().size == 10 && numberViews().all { it.img.isShown } }
            capturePhase("sandy-pad", ::numberIcons)
            assertTrue(onMainValue { target.text.isEmpty() })
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            val cleanup = mutableListOf<Throwable>()
            fun restore(action: () -> Unit) { try { action() } catch (failure: Throwable) { cleanup.add(failure) } }
            restore { onMain {
                editor?.let { (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(it.windowToken, 0) }
                activity?.finish()
            }; instrumentation.waitForIdleSync() }
            restore { onMain {
                ConfigProviders.provider = originalProvider
                TextKeyboard.cachedLayoutJsonMap = null
                TextKeyboard.clearCachedKeyDefLayouts()
                fixtureKeyboard?.clearReusableRowsCache()
                TextKeyboard.restoreNumericLayoutOverride(originalNumeric)
            } }
            restore { onMain { ThemeManager.setNormalModeTheme(originalTheme) } }
            restore { onMain { IconThemeManager.selectTheme(originalIcons) } }
            restores.forEach { restore { onMain(it) } }
            restore {
                if (hardware != "1") shell(if (hardware == "null") "settings delete secure show_ime_with_hard_keyboard"
                    else "settings put secure show_ime_with_hard_keyboard $hardware")
                assertEquals(hardware, shell("settings get secure show_ime_with_hard_keyboard"))
            }
            restore { onMain { check(ConfigProviders.provider === originalProvider && IconThemeManager.activeTheme == originalIcons &&
                ThemeManager.activeTheme == originalTheme) { "Original appearance or layout provider was not restored" } } }
            if (cleanup.isNotEmpty()) {
                val problem = AssertionError("Key face fixture restoration failed").apply { cleanup.forEach(::addSuppressed) }
                primaryFailure?.addSuppressed(problem) ?: throw problem
            }
        }
    }

    @Test fun rippleModesStayInsideOrSpreadInTheRealIme() {
        check(BuildConfig.DEBUG && context.packageName.endsWith(".debug"))
        val ime = "${context.packageName}/org.fcitx.fcitx5.android.input.FcitxInputMethodService"
        check(shell("settings get secure default_input_method") == ime && onMainValue { inputView() == null })
        val hardware = shell("settings get secure show_ime_with_hard_keyboard")
        val themePrefs = ThemeManager.prefs
        val popup = AppPrefs.getInstance().keyboard.popupOnKeyPress
        val touched = listOf(themePrefs.normalModeTheme, themePrefs.followSystemDayNightTheme, themePrefs.keyRippleMode,
            themePrefs.keyBorder, themePrefs.keyBorderStroke, themePrefs.lightModeTheme, themePrefs.darkModeTheme, popup)
        val mirror = PreferenceManager.getDefaultSharedPreferences(context.createDeviceProtectedStorageContext())
        val restoreMirror = savedPreferenceEntries(mirror, touched.map { it.key }.toSet() + "key_ripple_effect")
        val restorers = touched.groupBy { it.sharedPreferences }.map { (store, prefs) ->
            savedPreferenceEntries(store, prefs.map { it.key }.toSet())
        }
        val application = FcitxApplication.getInstance()
        val applicationJob = checkNotNull(application.coroutineScope.coroutineContext[Job])
        val startupJobs = applicationJob.children.toMutableSet()
        val presetScope = BundledPresets::class.java.getDeclaredField("scope").apply { isAccessible = true }.get(BundledPresets) as CoroutineScope
        val installJobs = checkNotNull(presetScope.coroutineContext[Job]).children.toList()
        fun awaitStartup(capturePresetCallback: Boolean = false) = runBlocking {
            val ready = withTimeoutOrNull(20_000L) {
                installJobs.joinAll()
                if (capturePresetCallback) startupJobs.addAll(applicationJob.children.toList())
                startupJobs.joinAll()
                true
            } ?: false
            check(ready) { "Startup mirror barrier timed out: preset=${installJobs.count { !it.isCompleted }}, app=${startupJobs.count { !it.isCompleted }}" }
        }
        awaitStartup(capturePresetCallback = true)
        val originalProvider = ConfigProviders.provider
        val originalTheme = onMainValue { ThemeManager.activeTheme }
        val originalNumeric = onMainValue { TextKeyboard.snapshotNumericLayoutOverride() }
        val runId = UUID.randomUUID().toString()
        val directory = File(context.getExternalFilesDir(null), "test-evidence/key-ripple-modes/$runId")
        check(directory.mkdirs())
        instrumentation.sendStatus(0, android.os.Bundle().apply { putString("ripple_evidence", runId) })
        val theme = ThemePreset.PixelLight.deriveCustomNoBackground("ripple-$runId").copy(
            keyboardColor = Color.rgb(18, 24, 32), keyBackgroundColor = Color.rgb(52, 64, 78),
            keyTextColor = Color.WHITE, keyPressHighlightColor = Color.rgb(255, 152, 24), waterRippleColor = Color.CYAN)
        val probeName = "Ripple ${runId.take(6)}"
        fun cell(label: String, weight: String) = """{"type":"NumPadKey","label":"$label","sym":65458,"weight":$weight}"""
        val gap = """{"type":"PlaceholderKey","weight":0.12}"""
        val row = "[${cell("Left", "0.28")},$gap,${cell(probeName, "0.20")},$gap,${cell("Right", "0.28")}]"
        val rail = "[${cell("Control", "1.0")}]"
        val layout = Json.parseToJsonElement("""{"default":[$rail,$row,$rail]}""").jsonObject
        var activity: Activity? = null
        var editor: EditText? = null
        var fixtureKeyboard: BaseKeyboard? = null
        var problem: Throwable? = null
        val report = JSONObject()
        val mismatches = mutableListOf<String>()
        fun write(bitmap: Bitmap, name: String) {
            File(directory, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        }
        fun crop(area: Rect): Bitmap {
            val screen = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
            try {
                val copy = Bitmap.createBitmap(screen, area.left, area.top, area.width(), area.height())
                return if (copy === screen) checkNotNull(screen.copy(Bitmap.Config.ARGB_8888, false)) else copy
            } finally { screen.recycle() }
        }
        fun changed(before: Bitmap, after: Bitmap, areas: List<Rect>): Int {
            var count = 0
            for (rect in areas) for (rowIndex in rect.top until rect.bottom step 2) for (column in rect.left until rect.right step 2) {
                val from = before.getPixel(column, rowIndex)
                val to = after.getPixel(column, rowIndex)
                if (maxOf(abs(Color.red(from) - Color.red(to)), abs(Color.green(from) - Color.green(to)),
                        abs(Color.blue(from) - Color.blue(to))) >= 16) count++
            }
            return count
        }
        try {
            onMain {
                ConfigProviders.provider = object : ConfigProvider by originalProvider {
                    override fun textKeyboardLayoutFile(): File? = null
                    override fun textKeyboardLayoutJson() = layout
                }
                TextKeyboard.cachedLayoutJsonMap = null
                TextKeyboard.clearCachedKeyDefLayouts()
                themePrefs.followSystemDayNightTheme.setValue(false)
                themePrefs.keyBorder.setValue(true)
                themePrefs.keyBorderStroke.setValue(false)
                popup.setValue(false)
            }
            if (hardware != "1") shell("settings put secure show_ime_with_hard_keyboard 1")
            activity = instrumentation.startActivitySync(Intent(context, RimeImportActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val target = activity.findViewById<EditText>(R.id.direct_rime_test_editor)
            editor = target
            onMain {
                target.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                target.imeOptions = target.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                target.requestFocus()
            }
            waitForFixture("ripple fixture editor focus") { target.isShown && target.hasWindowFocus() }
            tap(target)
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            onMain { imm.restartInput(target); imm.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT) }
            fun keyboard() = inputView()?.takeIf { input ->
                target.hasWindowFocus() && input.service.currentInputConnection != null && input.service.currentInputEditorInfo?.let { info ->
                    info.packageName == context.packageName && info.fieldId == target.id &&
                        (info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
                } == true
            }?.let { (windows(it).currentWindowOrNull() as? KeyboardWindow)?.currentKeyboard }
            fun probe(board: BaseKeyboard) = keys(board).filterIsInstance<TextKeyView>().singleOrNull {
                it.mainText.text.toString() == probeName && it.theme.name == theme.name
            }
            fun diagnostics(): String {
                val input = inputView()
                val info = input?.service?.currentInputEditorInfo
                val board = input?.let { (windows(it).currentWindowOrNull() as? KeyboardWindow)?.currentKeyboard }
                val visible = board?.let(::keys)?.toList().orEmpty()
                val matches = visible.filterIsInstance<TextKeyView>().filter { it.mainText.text.toString() == probeName }
                val key = matches.singleOrNull()
                val foreground = when (key?.getChildAt(0)?.foreground) {
                    is RippleDrawable -> "nativeRipple"
                    is StateListDrawable -> "staticStateList"
                    null -> "none"
                    else -> "other"
                }
                return "focused=${target.hasWindowFocus()} input=${input != null} owner=${info?.packageName == context.packageName} " +
                    "field=${info?.fieldId == target.id} protected=${info?.let { it.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0 }} " +
                    "connection=${input?.service?.currentInputConnection != null} keyboard=${board != null} keys=${visible.size} targets=${matches.size} " +
                    "registered=${ThemeManager.getTheme(theme.name) == theme} active=${ThemeManager.activeTheme == theme} " +
                    "keyTheme=${key?.theme?.name == theme.name} foreground=$foreground callback=${key?.onWaterRippleRequest != null} " +
                    "layers=${board?.let { descendants(it).filterIsInstance<KeyboardWaterRippleView>().count() }}"
            }
            waitForFixture("ripple fixture connection and unique key", ::diagnostics) {
                keyboard()?.let { board -> keys(board).filterIsInstance<TextKeyView>().count { it.mainText.text.toString() == probeName } == 1 } == true
            }
            onMain {
                val registered = ThemeManager.getAllThemes().filterIsInstance<Theme.Custom>()
                check(registered.none { it.name == theme.name })
                ThemeManager.refreshThemes(registered + theme)
                ThemeManager.setNormalModeTheme(theme)
                check(themePrefs.normalModeTheme.getValue() == theme)
            }
            for ((mode, name) in listOf(KeyRippleMode.None to "none", KeyRippleMode.Spread to "spread", KeyRippleMode.KeyOnly to "key-only")) {
                onMain { themePrefs.keyRippleMode.setValue(mode) }
                waitForFixture("$name production key and overlay", ::diagnostics) {
                    val board = keyboard() ?: return@waitForFixture false
                    val key = probe(board) ?: return@waitForFixture false
                    val foreground = key.getChildAt(0).foreground
                    val layers = descendants(board).filterIsInstance<KeyboardWaterRippleView>().count()
                    (if (mode == KeyRippleMode.None) foreground is StateListDrawable else foreground is RippleDrawable) &&
                        layers == (if (mode == KeyRippleMode.Spread) 1 else 0) && (key.onWaterRippleRequest != null) == (mode == KeyRippleMode.Spread)
                }
                settle()
                val board = onMainValue { checkNotNull(keyboard()) }
                fixtureKeyboard = board
                val key = onMainValue { checkNotNull(probe(board)) }
                val boardArea = onMainValue { screenBounds(board) }
                val keyArea = onMainValue { screenBounds(key) }
                val inside = listOf(Rect(keyArea).apply { inset(width() / 4, height() / 4); offset(-boardArea.left, -boardArea.top) })
                val cap = onMainValue { screenBounds(key.getChildAt(0)).apply {
                    inset((key.hMargin - 1).coerceAtLeast(0), (key.vMargin - 1).coerceAtLeast(0))
                    offset(-boardArea.left, -boardArea.top)
                } }
                val allOutside = listOf(Rect(0, 0, boardArea.width(), cap.top), Rect(0, cap.bottom, boardArea.width(), boardArea.height()),
                    Rect(0, cap.top, cap.left, cap.bottom), Rect(cap.right, cap.top, boardArea.width(), cap.bottom)).filterNot { it.isEmpty }
                val outside = onMainValue { keys(board).filter { it.def.transparentBackground }.map(::screenBounds).mapNotNull { blank ->
                    if (keyArea.centerY() !in blank.top until blank.bottom) return@mapNotNull null
                    val band = minOf(keyArea.width() / 4, blank.width() / 2)
                    val left = if (blank.right <= keyArea.left + 1) blank.right - band else blank.left
                    Rect(left, keyArea.centerY() - keyArea.height() / 5, left + band, keyArea.centerY() + keyArea.height() / 5).apply {
                        offset(-boardArea.left, -boardArea.top)
                    }
                }.toList() }
                check(outside.size == 2 && outside.none { it.isEmpty } && outside.none { Rect.intersects(it, inside.single()) })
                fun samples(rects: List<Rect>) = rects.sumOf { ((it.width() + 1) / 2) * ((it.height() + 1) / 2) }
                val minInside = maxOf(8, samples(inside) / 20)
                val spreadOutside = maxOf(8, samples(outside) / 30)
                val toleratedOutside = samples(outside) / 500
                val allOutsideLimit = maxOf(2, samples(allOutside) / 2000)
                val baseline = crop(boardArea)
                val frames = mutableListOf<Pair<Long, Bitmap>>()
                try {
                    write(baseline, "$name-before")
                    val downTime = SystemClock.uptimeMillis()
                    fun touch(action: Int) {
                        val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, keyArea.exactCenterX(), keyArea.exactCenterY(), 0)
                        event.source = InputDevice.SOURCE_TOUCHSCREEN
                        try { check(instrumentation.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
                    }
                    try {
                        touch(MotionEvent.ACTION_DOWN)
                        repeat(5) { index ->
                            SystemClock.sleep(if (index == 0) 16 else 40)
                            check(onMainValue { keyboard() === board && probe(board) === key && key.isPressed && screenBounds(board) == boardArea })
                            val frame = crop(boardArea)
                            frames.add((SystemClock.uptimeMillis() - downTime) to frame)
                        }
                    } finally { touch(MotionEvent.ACTION_CANCEL) }
                    waitForFixture("release without committing") { !key.isPressed && target.text.isEmpty() }
                    val innerCounts = frames.map { changed(baseline, it.second, inside) }
                    val outerCounts = frames.map { changed(baseline, it.second, outside) }
                    val allOuterCounts = frames.map { changed(baseline, it.second, allOutside) }
                    val active = frames.indices.filter { innerCounts[it] >= minInside }
                    val stableHeld = active.zipWithNext().any { (first, second) ->
                        changed(frames[first].second, frames[second].second, inside) <= maxOf(1, samples(inside) / 500)
                    }
                    val passes = active.isNotEmpty() && if (mode == KeyRippleMode.Spread) outerCounts.max() >= spreadOutside
                        else outerCounts.max() <= toleratedOutside && allOuterCounts.max() <= allOutsideLimit &&
                            (mode != KeyRippleMode.None || stableHeld)
                    if (!passes) mismatches.add(name)
                    val best = frames.indices.maxBy { if (mode == KeyRippleMode.Spread) outerCounts[it] else innerCounts[it] }
                    write(frames[best].second, name)
                    report.put(name, JSONObject().put("inside", JSONArray(innerCounts)).put("outside", JSONArray(outerCounts))
                        .put("wholeBoardOutsideCap", JSONArray(allOuterCounts)).put("wholeBoardLeakageLimit", allOutsideLimit)
                        .put("insideMinimum", minInside).put("spreadOutsideMinimum", spreadOutside).put("allowedLeakage", toleratedOutside)
                        .put("stableHeld", stableHeld).put("frameEndMs", JSONArray(frames.map { it.first })).put("selectedFrame", best).put("passed", passes))
                    File(directory, "counts.json").writeText(report.toString(2))
                } finally {
                    try { frames.forEachIndexed { index, sample -> write(sample.second, "$name-frame-$index") } }
                    finally { baseline.recycle(); frames.forEach { it.second.recycle() } }
                }
            }
            assertTrue("Ripple visual mismatch $mismatches; fixture $runId: $report", mismatches.isEmpty())
        } catch (failure: Throwable) {
            problem = failure
            throw failure
        } finally {
            val failures = mutableListOf<Throwable>()
            fun restore(action: () -> Unit) { try { action() } catch (failure: Throwable) { failures.add(failure) } }
            restore { onMain {
                editor?.let { (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(it.windowToken, 0) }
                activity?.finish()
            }; instrumentation.waitForIdleSync() }
            restore { onMain {
                ConfigProviders.provider = originalProvider
                TextKeyboard.cachedLayoutJsonMap = null
                TextKeyboard.clearCachedKeyDefLayouts()
                fixtureKeyboard?.clearReusableRowsCache()
                TextKeyboard.restoreNumericLayoutOverride(originalNumeric)
            } }
            restore { onMain { ThemeManager.setNormalModeTheme(originalTheme) } }
            restore { onMain {
                val registered = ThemeManager.getAllThemes().filterIsInstance<Theme.Custom>()
                if (registered.any { it.name == theme.name }) ThemeManager.refreshThemes(registered.filterNot { it.name == theme.name })
                check(ThemeManager.getTheme(theme.name) == null)
            } }
            restorers.forEach { restore { onMain(it) } }
            restore {
                if (hardware != "1") shell(if (hardware == "null") "settings delete secure show_ime_with_hard_keyboard" else "settings put secure show_ime_with_hard_keyboard $hardware")
                check(hardware == shell("settings get secure show_ime_with_hard_keyboard"))
            }
            restore { onMain { check(ConfigProviders.provider === originalProvider && ThemeManager.activeTheme == originalTheme) } }
            restore { awaitStartup() }
            restore { restoreMirror() }
            if (failures.isNotEmpty()) {
                val failure = AssertionError("Ripple fixture restoration failed").apply { failures.forEach(::addSuppressed) }
                problem?.addSuppressed(failure) ?: throw failure
            }
        }
    }

    private fun verifySandyHints(screen: Bitmap, keys: List<AltTextKeyView>, directory: File) {
        val expected = mapOf("1" to "`", "7" to "ˉ", "8" to "ˊ", "9" to "ˇ", "0" to "ˋ")
        data class Sample(val data: JSONObject, val label: TextView, val alpha: Float, val bounds: Rect, val mask: Bitmap?)
        val samples = onMainValue {
            expected.map { (digit, hint) ->
                val key = keys.single { it.themedIconSlot == "keys.numpad.$digit" }
                val label = key.altText1
                val face = label.parent as ViewGroup
                val keyArea = screenBounds(key)
                val crop = Bitmap.createBitmap(screen, keyArea.left, keyArea.top, keyArea.width(), keyArea.height())
                try {
                    File(directory, "sandy-hint-$digit.png").outputStream().use { check(crop.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                } finally { if (crop !== screen) crop.recycle() }
                val position = IntArray(2).also(label::getLocationOnScreen)
                val bounds = Rect(position[0], position[1], position[0] + label.width, position[1] + label.height)
                val mask = if (!bounds.isEmpty && keyArea.contains(bounds)) {
                    Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888).also { label.draw(Canvas(it)) }
                } else null
                val data = JSONObject().put("key", digit).put("expected", hint).put("textMatches", label.text.toString() == hint)
                    .put("directional", key.def.directionalSwipeLabels).put("visibility", label.visibility).put("shown", label.isShown)
                    .put("labelWidth", label.width).put("labelHeight", label.height).put("labelAlpha", label.alpha.toDouble())
                    .put("keyWidth", key.width).put("keyHeight", key.height).put("hMargin", key.hMargin).put("vMargin", key.vMargin)
                    .put("imageHeight", key.img.height).put("mainTextVisibility", key.mainText.visibility)
                    .put("mainFontHeight", key.mainText.paint.fontMetrics.run { (bottom - top).toDouble() })
                    .put("labelFontHeight", label.paint.fontMetrics.run { (bottom - top).toDouble() })
                    .put("aboveImage", face.indexOfChild(label) > face.indexOfChild(key.img)).put("insideKey", mask != null)
                Sample(data, label, label.alpha, bounds, mask)
            }
        }
        val report = JSONArray(samples.map { it.data })
        val output = File(directory, "sandy-hints.json")
        output.writeText(report.toString(2))
        try {
            onMain { samples.forEach { it.label.alpha = 0f } }
            settle()
            val hidden = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
            try {
                for (sample in samples) {
                    var glyphPixels = 0
                    var changedPixels = 0
                    var strongest = 0
                    sample.mask?.let { mask ->
                        for (row in 0 until mask.height) for (column in 0 until mask.width) {
                            if (Color.alpha(mask.getPixel(column, row)) < 48) continue
                            glyphPixels++
                            val x = sample.bounds.left + column
                            val y = sample.bounds.top + row
                            val shownPixel = screen.getPixel(x, y)
                            val hiddenPixel = hidden.getPixel(x, y)
                            val change = maxOf(abs(Color.red(shownPixel) - Color.red(hiddenPixel)),
                                abs(Color.green(shownPixel) - Color.green(hiddenPixel)), abs(Color.blue(shownPixel) - Color.blue(hiddenPixel)))
                            if (change >= 12) changedPixels++
                            strongest = maxOf(strongest, change)
                        }
                    }
                    sample.data.put("glyphPixels", glyphPixels).put("screenChangedPixels", changedPixels).put("maxChannelChange", strongest)
                }
            } finally { hidden.recycle() }
        } finally {
            onMain { samples.forEach { it.label.alpha = it.alpha } }
            samples.forEach { it.mask?.recycle() }
            output.writeText(report.toString(2))
            settle()
        }
        val passed = samples.all { sample -> sample.data.run {
            getBoolean("textMatches") && getBoolean("directional") && getBoolean("shown") && getBoolean("aboveImage") &&
                getBoolean("insideKey") && getInt("screenChangedPixels") >= 2 && getInt("screenChangedPixels") * 3 >= getInt("glyphPixels")
        } }
        assertTrue("Bundled Sandy swipe hints: $report", passed)
    }

    private fun waitForFixture(stage: String, diagnostic: (() -> String)? = null, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (onMainValue(condition)) return
            SystemClock.sleep(50)
        }
        fail("Timed out waiting for $stage" + (diagnostic?.let { ": ${onMainValue(it)}" } ?: ""))
    }

    private fun savedPreference(store: SharedPreferences, key: String, boolean: Boolean): () -> Unit {
        val present = store.contains(key)
        val flag = boolean && store.getBoolean(key, false)
        val text = if (boolean) null else store.getString(key, null)
        return {
            val edit = store.edit()
            if (!present) edit.remove(key) else if (boolean) edit.putBoolean(key, flag) else edit.putString(key, text)
            check(edit.commit() && store.contains(key) == present)
            if (present) check(if (boolean) store.getBoolean(key, !flag) == flag else store.getString(key, null) == text)
        }
    }

    private fun savedPreferenceEntries(store: SharedPreferences, keys: Set<String>): () -> Unit {
        val values = store.all.filterKeys { it in keys }.mapValues { (_, value) -> if (value is Set<*>) value.toSet() else value }
        return {
            val edit = store.edit()
            for (key in keys) when (val value = values[key]) {
                null -> edit.remove(key)
                is Boolean -> edit.putBoolean(key, value)
                is String -> edit.putString(key, value)
                is Int -> edit.putInt(key, value)
                is Long -> edit.putLong(key, value)
                is Float -> edit.putFloat(key, value)
                is Set<*> -> edit.putStringSet(key, value.map { it as String }.toSet())
                else -> error("Unsupported preference type")
            }
            check(edit.commit() && store.all.filterKeys { it in keys } == values) { "Fixture preference entries were not restored" }
        }
    }

    private fun fixtureLayout(): JsonObject {
        val rows = listOf("QWERTYUIOP", "ASDFGHJKL", "ZXCVBNM").map { letters ->
            letters.mapIndexed { index, letter ->
                """{"type":"MacroKey","label":"$letter","swipeUpLabel":"${index + 1}",
                    "swipeDownLabel":"~","tap":{"macro":[{"type":"text","text":"$letter"}]},
                    "swipeUp":{"macro":[{"type":"text","text":"1"}]},
                    "swipeDown":{"macro":[{"type":"text","text":"~"}]}}"""
            }.joinToString(",", "[", "]")
        }
        val bottom = """[{"type":"SpaceKey","weight":3},
            {"type":"BackspaceKey","swipeUpLabel":"清空","swipeDownLabel":"删除",
            "swipeUp":{"macro":[{"type":"text","text":""}]},
            "swipeDown":{"macro":[{"type":"text","text":""}]}}]"""
        return Json.parseToJsonElement("{\"default\":[${(rows + bottom).joinToString(",")}]}").jsonObject
    }

    private fun assertLabelsInside(key: KeyView, labels: List<TextView>) {
        for (label in labels) {
            assertTrue("Both directions remain visible", label.isShown)
            val parent = label.parent as View
            assertTrue("${label.text}: top=${label.top}, margin=${key.vMargin}", label.top >= key.vMargin)
            assertTrue("${label.text}: bottom=${label.bottom}, height=${parent.height}",
                label.bottom <= parent.height - key.vMargin)
        }
    }

    private fun inputView() = WindowInspector.getGlobalWindowViews().asSequence().flatMap(::descendants)
        .filterIsInstance<InputView>().firstOrNull { it.isShown && it.service.isInputViewShown }
    private fun keys(view: View) = descendants(view).filterIsInstance<KeyView>().filter { it.isShown }
    private fun groupList() = inputView()?.let(::descendants)?.filterIsInstance<RecyclerView>()
        ?.firstOrNull { it.isShown && it.layoutManager !is GridLayoutManager && it.childCount >= 2 && it.getChildAt(0) is TextView }
    private fun windows(view: InputView) = InputView::class.java.getDeclaredField("windowManager")
        .apply { isAccessible = true }.get(view) as InputWindowManager
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }
    private fun settle() { instrumentation.waitForIdleSync(); SystemClock.sleep(250); instrumentation.waitForIdleSync() }
    private fun await(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (onMainValue(condition)) return
            SystemClock.sleep(40)
        }
        capture("failure").recycle()
        val state = onMainValue {
            inputView()?.let(::keys)?.joinToString { key ->
                if (key is AltTextKeyView) "${key.mainText.text}[${key.altText.text},${key.altText1.text}]"
                else key.javaClass.simpleName
            }
        }
        fail("$message: $state")
    }
    private fun tap(view: View) {
        val bounds = onMainValue { screenBounds(view) }
        val now = SystemClock.uptimeMillis()
        for ((index, action) in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP).withIndex()) {
            val event = MotionEvent.obtain(now, now + index * 40L, action, bounds.exactCenterX(), bounds.exactCenterY(), 0)
            try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
            if (index == 0) SystemClock.sleep(40)
        }
        settle()
    }
    private fun screenBounds(view: View) = Rect().also {
        assertTrue(view.getLocalVisibleRect(it))
        val position = IntArray(2).also(view::getLocationOnScreen)
        it.offset(position[0], position[1])
    }
    private fun capture(name: String): Bitmap {
        settle()
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        val directory = File(context.getExternalFilesDir(null), "theme-label-diagnostics").apply { mkdirs() }
        File(directory, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        return bitmap
    }
    private fun onMain(block: () -> Unit) = instrumentation.runOnMainSync(block)
    private fun <T> onMainValue(block: () -> T): T {
        var result: T? = null
        onMain { result = block() }
        @Suppress("UNCHECKED_CAST") return result as T
    }
    private fun shell(command: String) = instrumentation.uiAutomation.executeShellCommand(command).use {
        FileInputStream(it.fileDescriptor).bufferedReader().use { reader -> reader.readText().trim() }
    }
}
