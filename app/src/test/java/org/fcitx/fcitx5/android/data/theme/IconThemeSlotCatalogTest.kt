/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.theme

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import kotlinx.serialization.encodeToString
import org.junit.Test
import java.io.File

class IconThemeSlotCatalogTest {
    // 自用版只内置谷歌一套图标主题，水彩/普蓝被移到测试夹具目录，按文件名逐个回退查。
    private fun iconThemeFile(name: String): File = listOf(
        "src/main/assets/bundled/icon_themes/$name",
        "app/src/main/assets/bundled/icon_themes/$name",
        "src/test/resources/bundled/icon_themes/$name",
        "app/src/test/resources/bundled/icon_themes/$name"
    ).map { File(it) }.first { it.isFile }

    @Test fun disabledIconCategoriesRoundTripWithoutRemovingTheirConfiguredSlots() {
        val icons = mapOf(
            "keys.letter.a" to "A", "keys.space" to "space",
            "keys.numpad.0" to "0", "text_editor.copy" to "copy",
            "toolbar.more" to "more", "system.back" to "back",
        )
        val theme = IconTheme(
            name = "categories", icons = icons,
            disabledCategories = setOf(IconTheme.CATEGORY_LETTERS, IconTheme.CATEGORY_FUNCTION_KEYS),
        )
        val decoded = Json.decodeFromString<IconTheme>(Json.encodeToString(theme))
        assertEquals(icons, decoded.icons)
        for (slot in listOf("keys.letter.a", "keys.space", "keys.numpad.0", "text_editor.copy")) {
            assertNull(decoded.resolveEnabledIcon(slot))
        }
        assertEquals("more", decoded.resolveEnabledIcon("toolbar.more"))
        assertEquals("back", decoded.resolveEnabledIcon("system.back"))
        assertEquals("A", decoded.copy(disabledCategories = emptySet()).resolveEnabledIcon("keys.letter.a"))
    }

    private val iconSlotRegex = Regex("\"iconSlot\"\\s*:\\s*\"([^\"]+)\"")

    /**
     * 布局里点名了 `iconSlot`、内置主题里也有这枚图标，但槽位不在 [IconTheme.ALL_SLOTS] 里时，
     * 图标主题编辑器看不到它，导出/导入也会把它当成未知键。这里把内置布局与槽位表锁在一起。
     */
    @Test fun bundledLayoutsOnlyReferenceRegisteredIconSlots() {
        // 直接读仓库里的 assets：Robolectric 的旧 AssetManager 打不开中文资源名。
        val dir = File("src/main/assets/bundled/keyboard_layouts")
            .takeIf { it.isDirectory } ?: File("app/src/main/assets/bundled/keyboard_layouts")
        val layouts = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            .orEmpty().sortedBy { it.name }
        assertTrue("No bundled layouts found in " + dir.absolutePath, layouts.isNotEmpty())
        val known = IconTheme.ALL_SLOTS.toSet()
        val unknown = sortedMapOf<String, MutableSet<String>>()
        for (file in layouts) {
            val text = file.readText()
            iconSlotRegex.findAll(text).map { it.groupValues[1] }.forEach { slot ->
                if (slot !in known) unknown.getOrPut(file.name) { mutableSetOf() }.add(slot)
            }
        }
        assertTrue("Unregistered icon slots: " + unknown, unknown.isEmpty())
    }

    @Test fun textEditingSlotsAreEditable() {
        val slots = IconTheme.ALL_SLOTS.toSet()
        for (slot in listOf(
            "keys.comma", "keys.period", "text_editor.select_all", "text_editor.select",
            "text_editor.select_locked", "text_editor.cut", "text_editor.copy", "text_editor.paste",
            "text_editor.home", "text_editor.end", "text_editor.space", "text_editor.return",
            "text_editor.backspace", "text_editor.layout"
        )) {
            assertTrue(slot + " missing from ALL_SLOTS", slot in slots)
        }
    }

    @Test fun toolbarAndEditorAssetsArePresentInBothFoxyThemes() {
        val watercolor = bundledIconSlots("水彩")
        val prussian = bundledIconSlots("普蓝")
        val shared = listOf(
            "keys.capslock.none", "keys.capslock.once", "keys.capslock.lock",
            "keys.language", "keys.language_ascii",
            "toolbar.language_switch", "toolbar.language_switch_ascii",
            "toolbar.one_handed_keyboard", "toolbar.one_handed_keyboard_active",
            "toolbar.floating_toggle", "toolbar.floating_toggle_active",
            "toolbar.split_keyboard", "toolbar.split_keyboard_active",
            "toolbar.voice_input", "toolbar.voice_input_active",
            "toolbar.js_app.youdao_translate", "toolbar.js_app.bilibili_translate",
            "text_editor.home", "text_editor.end", "text_editor.space", "text_editor.return",
            "text_editor.backspace", "text_editor.layout"
        )
        for (slot in shared) {
            assertTrue("水彩 missing $slot", slot in watercolor)
            assertTrue("普蓝 missing $slot", slot in prussian)
        }
        for (slot in listOf("text_editor.select", "text_editor.select_locked")) {
            assertTrue("水彩 missing $slot", slot in watercolor)
        }
        for (slot in listOf(
            "keys.symbols", "keys.semicolon", "keys.semicolon_alt", "keys.slash",
            "keys.left_bracket", "keys.right_bracket"
        )) {
            assertTrue("水彩 missing $slot", slot in watercolor)
        }
        val formalNumpadSlots = listOf(
            "keys.numpad.add", "keys.numpad.subtract", "keys.numpad.multiply", "keys.numpad.divide",
            "keys.numpad.equal", "keys.numpad.decimal", "keys.numpad.at", "keys.numpad.percent",
            "keys.numpad.space", "keys.numpad.layout"
        )
        for (slot in formalNumpadSlots) {
            assertTrue("$slot missing from the slot catalog", slot in IconTheme.NUMPAD_KEY_SLOTS)
        }
        assertTrue("watercolor numpad icons were lost", formalNumpadSlots.all { it in watercolor })
        assertTrue("普蓝 must not invent watercolor letters", "keys.letter.a" !in prussian)
        assertTrue("普蓝 must not invent watercolor digits", "keys.numpad.0" !in prussian)
        assertTrue("watercolor letters were lost", "keys.letter.a" in watercolor)
        assertTrue("watercolor digits were lost", "keys.numpad.0" in watercolor)
    }

    @Test fun watercolorNavigationSlotsReuseMatchingColoredEditorIcons() {
        val icons = Json.parseToJsonElement(iconThemeFile("水彩.json").readText()).jsonObject
            .getValue("icons").jsonObject
        val pairs = mapOf(
            "keys.home" to "text_editor.home", "keys.end" to "text_editor.end",
            "keys.pageup" to "keys.cursor_up", "keys.pagedown" to "keys.cursor_down"
        )
        pairs.forEach { (slot, source) ->
            assertTrue("missing navigation icon $slot", slot in icons)
            org.junit.Assert.assertEquals("$slot should retain the existing shape and palette", icons[source], icons[slot])
        }
    }

    @Test fun watercolorToolIconsAndSpaceKeepTheSuppliedSvgAndOtherIcons() {
        val assets = File("src/main/assets/bundled")
            .takeIf { it.isDirectory } ?: File("app/src/main/assets/bundled")
        val text = File(assets, "icon_themes/水彩.json").readText().replace("\r\n", "\n")
        val theme = Json.decodeFromString<IconTheme>(text)
        val sources = mapOf(
            "toolbar.js_app.zdic_lookup" to "zdic-toolbar.svg",
            "toolbar.js_app.baidu_baike" to "baidu-baike-toolbar-v2-adjusted.svg",
            "toolbar.js_app.today" to "today-toolbar-red-outlined.svg",
            "keys.space" to "U+537F.svg",
        )
        for ((slot, source) in sources) {
            assertTrue("$slot missing from the slot catalog", slot in IconTheme.ALL_SLOTS)
            assertEquals(slot, File(assets, "icon_sources/$source").readText().replace("\r\n", "\n"),
                theme.icons.getValue(slot).replace("\r\n", "\n"))
        }
        val oldText = requireNotNull(javaClass.getResourceAsStream(
            "/bundled/watercolor-icons-before-lookup-icons.json.gz"
        )).use { stream -> java.util.zip.GZIPInputStream(stream).bufferedReader(Charsets.UTF_8).use { it.readText() } }
        val old = Json.decodeFromString<IconTheme>(oldText)
        assertEquals(old.icons - sources.keys, theme.icons - sources.keys)
        assertEquals(old.copy(icons = emptyMap()), theme.copy(icons = emptyMap()))
        java.util.zip.ZipFile(File(assets, "skins/watercolor.tgskin")).use { archive ->
            val packaged = archive.getInputStream(archive.getEntry("icons/icon_theme.json"))
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
            assertEquals("The installed package must contain the same tool and space icons", text, packaged)
        }
    }

    @Test fun allThreeWatercolorShiftImagesMatchTheOriginalSet() {
        val theme = Json.decodeFromString<IconTheme>(File("src/main/assets/bundled/icon_themes/水彩.json").readText())
        // SHA-256 of the decoded SVGs in c1307b794, the parent of b73552da2.
        val originals = mapOf(
            "keys.capslock.none" to "4f46878b3408db9fd17aae9ae16c87e08cc0b503ddb080afa435b184961195ce",
            "keys.capslock.once" to "dcdee90942a347592e99ac8a08c5ebc79ed22635ebeef7b4bac72ebdb119acf6",
            "keys.capslock.lock" to "2b9c360616905b0f6d9afa782bed8c150e303e4c0b3651cff2ebb230c3d4355f",
        )
        for ((slot, expected) in originals) {
            val bytes = theme.icons.getValue(slot).encodeToByteArray()
            assertEquals(slot, expected, java.security.MessageDigest.getInstance("SHA-256").digest(bytes).toHexString())
        }
    }

    private fun bundledIconSlots(themeName: String): Set<String> {
        val root = Json.parseToJsonElement(iconThemeFile("$themeName.json").readText()).jsonObject
        return root.getValue("icons").jsonObject.keys
    }
}
