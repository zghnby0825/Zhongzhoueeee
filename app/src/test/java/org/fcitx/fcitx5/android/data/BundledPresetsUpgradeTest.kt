/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data

import java.io.File
import kotlinx.coroutines.runBlocking
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.IconThemeManager
import org.fcitx.fcitx5.android.data.theme.ThemeFilesManager
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.data.theme.ThemePreset
import org.fcitx.fcitx5.android.input.config.ConfigProviders
import org.fcitx.fcitx5.android.input.config.UserConfigFiles
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.fcitx.fcitx5.android.utils.appContext
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 35], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class BundledPresetsUpgradeTest {
    @get:Rule val temp = TemporaryFolder()
    private val asset = "bundled/icon_themes/谷歌.json"
    // Use the actual packaged source; Windows Robolectric cannot open its non-ASCII ZIP path.
    private val current get() = File("src/main/assets/$asset").readBytes()
    // 自用版把水彩/普蓝主题移入测试夹具（内容与 skins/*.tgskin 内的一致），assets 缺失时按文件名回退。
    private fun bundledText(assetPath: String): String {
        val file = listOf("src/main/assets/$assetPath", "app/src/main/assets/$assetPath")
            .map { File(it) }.firstOrNull { it.isFile }
        return (file?.readText() ?: requireNotNull(javaClass.getResourceAsStream("/$assetPath")) {
            "missing packaged asset and fixture for $assetPath"
        }.bufferedReader(Charsets.UTF_8).use { it.readText() }).replace("\r\n", "\n")
    }
    private val handled get() = ReflectionHelpers.callInstanceMethod<MutableSet<String>>(BundledPresets, "getHandled")
    private fun previous() = javaClass.classLoader!!.getResourceAsStream(
        "bundled/google-icon-theme-before-20261117.json"
    )!!.use { it.readBytes() }
    private fun install(assetPath: String, file: File, bytes: ByteArray) = ReflectionHelpers.callInstanceMethod<Int>(
        BundledPresets, "installAsset", ClassParameter.from(String::class.java, assetPath),
        ClassParameter.from(File::class.java, file), ClassParameter.from(ByteArray::class.java, bytes)
    )
    private fun install(file: File) = install(asset, file, current)

    @Before fun clearHandledVersions() { handled.clear() }

    private fun oldSkin(fixture: String): String = requireNotNull(
        javaClass.getResourceAsStream("/bundled/themes-before-skin-bundles/$fixture.json")
    ).bufferedReader().use { it.readText().replace("\r\n", "\n") }

    @Test fun caramelRetiresOriginalsMigratesSelectionsAndKeepsSameLengthEdits() {
        val themes = File(appContext.getExternalFilesDir(null), "theme").apply { mkdirs() }
        val dawn = File(themes, "Caramel Dawn.json").apply { writeText(oldSkin("dawn")) }
        val ember = File(themes, "Caramel Ember.json")
        val edited = oldSkin("ember").replaceFirst("-14213860", "-14213861")
        ember.writeText(edited)
        val prefs = ThemeManager.prefs
        fun rescan() = ThemeManager.refreshThemes(ThemeFilesManager.listThemes())
        rescan()
        prefs.normalModeTheme.setValue(ThemeFilesManager.decodeDefinition(dawn.readText()).first)
        prefs.lightModeTheme.setValue(prefs.normalModeTheme.getValue())
        prefs.darkModeTheme.setValue(ThemeFilesManager.decodeDefinition(edited).first)
        ReflectionHelpers.callInstanceMethod<Unit>(BundledPresets, "install")
        rescan()
        assertFalse(dawn.exists())
        assertEquals(edited, ember.readText())
        assertEquals("焦糖·浅色", prefs.normalModeTheme.storedName())
        assertEquals("焦糖·浅色", prefs.lightModeTheme.storedName())
        assertEquals("Caramel Ember", prefs.darkModeTheme.storedName())
        assertTrue(ThemeManager.getAllThemeFamilies().single { it.displayName == "焦糖" }.isDualMode)

        ember.writeText(oldSkin("ember").replace("\n", "\r\n"))
        ReflectionHelpers.callInstanceMethod<Unit>(BundledPresets, "install")
        rescan()
        assertFalse(ember.exists())
        assertEquals("焦糖·深色", prefs.darkModeTheme.storedName())
    }

    @Test fun caramelRetirementWaitsUntilBothReplacementsCanBeSelected() {
        val themes = File(appContext.getExternalFilesDir(null), "theme").apply { mkdirs() }
        val dawn = File(themes, "Caramel Dawn.json").apply { writeText(oldSkin("dawn")) }
        val ember = File(themes, "Caramel Ember.json").apply { writeText(oldSkin("ember")) }
        val dark = File(themes, "焦糖·深色.json").apply { writeText("{broken") }
        ReflectionHelpers.callInstanceMethod<Unit>(BundledPresets, "install")
        assertEquals(oldSkin("dawn"), dawn.readText())
        assertEquals(oldSkin("ember"), ember.readText())
        assertEquals("{broken", dark.readText())

        ThemeFilesManager.saveThemeFiles(ThemePreset.PixelDark.deriveCustomNoBackground("焦糖·深色"))
        ReflectionHelpers.callInstanceMethod<Unit>(BundledPresets, "install")
        assertFalse(dawn.exists())
        assertFalse(ember.exists())
    }

    @Test fun installedKitsUpgradeOldDefinitionsAndApplyTheirIconAndFontBindingsOnSelection() {
        val ext = requireNotNull(appContext.getExternalFilesDir(null))
        val themeDir = File(ext, "theme").apply { mkdirs() }
        File(themeDir, "水彩.json").writeText(oldSkin("watercolor").replace("\n", "\r\n"))
        File(themeDir, "普蓝.json").writeText(oldSkin("prussian"))
        repeat(2) { ReflectionHelpers.callInstanceMethod<Unit>(BundledPresets, "install") }
        ThemeManager.refreshThemes(ThemeFilesManager.listThemes())
        runBlocking { IconThemeManager.reconcileScans() }
        for (name in listOf("水彩", "普蓝")) {
            val kit = ThemeManager.getAllThemeFamilies().single { it.displayName == name }
            ThemeManager.selectThemeFamily(kit)
            assertEquals(name, IconThemeManager.activeTheme.name)
            assertTrue(IconThemeManager.activeTheme.icons.isNotEmpty())
            val config = requireNotNull(UserConfigFiles.themeFontsetJson(name))
            assertEquals(config, ConfigProviders.fontsetFile())
            assertEquals(listOf("字体图标.otf"), ConfigProviders.readFontsetPathMapSnapshot().getOrThrow()!!.value["key_alt_font"])
            assertArrayEquals(File("src/main/assets/bundled/fonts/字体图标.otf").readBytes(), File(config.parentFile, "字体图标.otf").readBytes())
        }
    }

    @Test fun upgradingTheActualPreviousThemeInstallsTheNewBundledIcons() {
        val old = previous()
        assertEquals(68073, old.size)
        val destination = temp.newFile().apply { writeBytes(old) }
        install(destination)
        assertArrayEquals(current, destination.readBytes())
    }

    @Test fun anOldSkipMarkerDoesNotPreventTheCorrectedUpgrade() {
        val destination = temp.newFile().apply { writeBytes(previous()) }
        handled.add("$asset#${current.size}")
        install(destination)
        assertArrayEquals(current, destination.readBytes())
        assertTrue(destination.setLastModified(1000))
        assertEquals(0, install(destination))
        assertEquals(1000L, destination.lastModified())
    }

    @Test fun aUserEditedThemeSurvivesTheCorrectedRegistration() {
        val edited = previous() + "\n ".toByteArray()
        val destination = temp.newFile().apply { writeBytes(edited) }
        handled.add("$asset#${current.size}")
        install(destination)
        assertArrayEquals(edited, destination.readBytes())
    }

    @Test fun aSameLengthValidJsonEditOfTheActualPreviousThemeIsPreserved() {
        val original = previous()
        val edited = original.decodeToString().replaceFirst("\"version\": 193", "\"version\": 194").encodeToByteArray()
        assertEquals(original.size, edited.size)
        assertFalse(original.contentEquals(edited))
        val destination = temp.newFile().apply { writeBytes(edited) }
        handled.add("$asset#${current.size}")
        assertEquals(0, install(destination))
        assertArrayEquals(edited, destination.readBytes())
    }

    @Test fun aDeletedHandledThemeIsRecreated() {
        handled.add("$asset#${current.size}")
        val destination = File(temp.root, "deleted-theme.json")
        assertEquals(1, install(destination))
        assertArrayEquals(current, destination.readBytes())
    }

    @Test fun watercolorKitUpgradesThePreviousShiftSetAndKeepsUserChanges() {
        val old = requireNotNull(javaClass.getResourceAsStream("/bundled/watercolor-icons-before-shift-restore.json.gz"))
            .use { stream -> java.util.zip.GZIPInputStream(stream).bufferedReader(Charsets.UTF_8).use { it.readText() } }
        val expected = bundledText("bundled/icon_themes/水彩.json").encodeToByteArray()
        val file = File(appContext.getExternalFilesDir(null), "icon_themes/水彩.json")
        file.parentFile!!.mkdirs()
        for (released in listOf(old, old.replace("\n", "\r\n"))) {
            file.writeText(released)
            ReflectionHelpers.callInstanceMethod<Unit>(BundledPresets, "install")
            assertArrayEquals(expected, file.readBytes())
        }
        val edited = old.replaceFirst("\"水彩\"", "\"自绘\"").encodeToByteArray()
        assertEquals(old.encodeToByteArray().size, edited.size)
        assertFalse(old.encodeToByteArray().contentEquals(edited))
        file.writeBytes(edited)
        ReflectionHelpers.callInstanceMethod<Unit>(BundledPresets, "install")
        assertArrayEquals(edited, file.readBytes())
    }

    @Test fun watercolorLookupUpgradeRecognizesBothPreviousLineEndingsAndPreservesSameLengthEdits() {
        val assetPath = "bundled/icon_themes/水彩.json"
        val old = requireNotNull(javaClass.getResourceAsStream(
            "/bundled/watercolor-icons-before-lookup-icons.json.gz"
        )).use { java.util.zip.GZIPInputStream(it).use { stream -> stream.readBytes() } }
        assertEquals(272705, old.size)
        assertEquals("ee97107157face6e5defc8ca4219d856c9cf1fca2f4abf0cc47e573795b950ca",
            java.security.MessageDigest.getInstance("SHA-256").digest(old).toHexString())
        val expected = bundledText(assetPath).encodeToByteArray()
        for ((size, released) in listOf(
            272705 to old,
            272839 to old.decodeToString().replace("\n", "\r\n").encodeToByteArray(),
        )) {
            assertEquals(size, released.size)
            val destination = temp.newFile().apply { writeBytes(released) }
            handled.add("$assetPath#${expected.size}")
            assertEquals(1, install(assetPath, destination, expected))
            assertArrayEquals(expected, destination.readBytes())
            assertEquals(0, install(assetPath, destination, expected))
            val edited = released.decodeToString().replaceFirst("\"水彩\"", "\"自绘\"").encodeToByteArray()
            assertEquals(released.size, edited.size)
            assertFalse(released.contentEquals(edited))
            destination.writeBytes(edited)
            assertEquals(0, install(assetPath, destination, expected))
            assertArrayEquals(edited, destination.readBytes())
        }
    }

    @Test fun watercolorTodayUpgradeReplacesTheOriginalBundleAndKeepsSameLengthEdits() {
        val assetPath = "bundled/icon_themes/水彩.json"
        val previous = requireNotNull(javaClass.getResourceAsStream(
            "/bundled/watercolor-icons-before-today.json.gz"
        )).use { java.util.zip.GZIPInputStream(it).use { stream -> stream.readBytes() } }
        assertEquals(289976, previous.size)
        val current = bundledText(assetPath).encodeToByteArray()
        for (released in listOf(previous, previous.decodeToString().replace("\n", "\r\n").encodeToByteArray())) {
            val destination = temp.newFile().apply { writeBytes(released) }
            handled.add("$assetPath#${current.size}")
            assertEquals(1, install(assetPath, destination, current))
            assertArrayEquals(current, destination.readBytes())
            assertEquals(0, install(assetPath, destination, current))
            val edited = released.decodeToString().replaceFirst("\"水彩\"", "\"自绘\"").encodeToByteArray()
            assertEquals(released.size, edited.size)
            destination.writeBytes(edited)
            assertEquals(0, install(assetPath, destination, current))
            assertArrayEquals(edited, destination.readBytes())
        }
    }

    @Test fun lengthAloneNeverAuthorizesReplacingReleasedAssets() {
        val released = mapOf(
            "bundled/icon_themes/水彩.json" to listOf(183743, 188289, 262232, 264678, 269247, 266801, 272667, 272801, 273016, 272705, 272839, 289976, 290112),
            "bundled/icon_themes/普蓝.json" to listOf(62181, 83553, 105328),
            "bundled/keyboard_layouts/TextKeyboardLayout.水彩.json" to listOf(30782, 29432, 34547, 35444),
            "bundled/keyboard_layouts/TextKeyboardLayout.普蓝.json" to listOf(9436, 9902, 13424),
            "bundled/fonts/字体图标.otf" to listOf(9020)
        )
        val updated = byteArrayOf(1, 2, 3, 4)
        for ((path, sizes) in released) {
            for (size in sizes) {
                val destination = temp.newFile().apply { writeBytes(ByteArray(size) { 0x5a.toByte() }) }
                assertEquals(0, install(path, destination, updated))
                assertArrayEquals(ByteArray(size) { 0x5a.toByte() }, destination.readBytes())
            }
        }
    }

    @Test fun unknownReleasedAssetSizePreservesUserEdits() {
        for ((path, size) in listOf(
            "bundled/icon_themes/水彩.json" to 264679,
            "bundled/icon_themes/水彩.json" to 188389,
            "bundled/keyboard_layouts/TextKeyboardLayout.水彩.json" to 30784
        )) {
            val edited = ByteArray(size) { 0x5a.toByte() }
            val destination = temp.newFile().apply { writeBytes(edited) }
            install(path, destination, byteArrayOf(1, 2, 3, 4))
            assertArrayEquals(edited, destination.readBytes())
        }
    }

    @Test fun explicitDefaultLayoutProfileSurvivesWhenFirstInstallSelectionIsDisabled() {
        val profile = AppPrefs.getInstance().keyboard.textKeyboardLayoutProfile
        profile.setValue(UserConfigFiles.DEFAULT_TEXT_KEYBOARD_LAYOUT_PROFILE)
        ReflectionHelpers.callInstanceMethod<Unit>(
            BundledPresets, "ensureLayoutProfile",
            ClassParameter.from(Boolean::class.java, false)
        )
        assertEquals(
            UserConfigFiles.DEFAULT_TEXT_KEYBOARD_LAYOUT_PROFILE,
            profile.getValue()
        )
    }

    /**
     * 蓝狐狸改名为普蓝时，只有原版旧布局被退役（删除）才迁移选择。
     * 用户改过的旧布局会被安装器保留，此时必须继续用用户那一份，不能悄悄换成普蓝。
     */
    @Test fun userEditedLegacyLayoutProfileSurvivesTheRename() {
        val profile = AppPrefs.getInstance().keyboard.textKeyboardLayoutProfile
        profile.setValue("蓝狐狸")
        UserConfigFiles.textKeyboardLayoutJson("蓝狐狸")!!.apply {
            parentFile?.mkdirs()
            writeText("{\"user\":true}")
        }
        UserConfigFiles.textKeyboardLayoutJson("普蓝")!!.apply {
            parentFile?.mkdirs()
            writeText("{\"bundled\":true}")
        }
        ReflectionHelpers.callInstanceMethod<Unit>(
            BundledPresets, "ensureLayoutProfile",
            ClassParameter.from(Boolean::class.java, false)
        )
        assertEquals("蓝狐狸", profile.getValue())
    }

    /** 同长度占位内容不是已证原版，完整安装也必须保留文件及当前选择。 */
    @Test fun fullInstallPreservesUnprovenSameLengthLegacyFilesAndProfile() {
        val ext = requireNotNull(appContext.getExternalFilesDir(null))
        fun seed(relative: String, size: Int): File =
            File(ext, relative).apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(size) { 'x'.code.toByte() })
            }
        val legacyLayout = seed("config/TextKeyboardLayout.蓝狐狸.json", 19729)
        val legacyIcons = seed("icon_themes/蓝狐狸.json", 56240)
        val legacyTheme = seed("theme/蓝狐狸.json", 709)
        // Windows Robolectric 打不开非 ASCII 的 APK asset 名，先放一份目标布局，
        // 让「旧文件不在 + 新文件在」这一迁移条件成立。
        val renamedLayout = seed("config/TextKeyboardLayout.普蓝.json", 0)
        val profile = AppPrefs.getInstance().keyboard.textKeyboardLayoutProfile
        val previousProfile = profile.getValue()
        profile.setValue("蓝狐狸")
        try {
            ReflectionHelpers.callInstanceMethod<Unit>(BundledPresets, "install")

            assertArrayEquals(ByteArray(19729) { 'x'.code.toByte() }, legacyLayout.readBytes())
            assertArrayEquals(ByteArray(56240) { 'x'.code.toByte() }, legacyIcons.readBytes())
            assertArrayEquals(ByteArray(709) { 'x'.code.toByte() }, legacyTheme.readBytes())
            assertTrue(renamedLayout.exists())
            assertEquals("蓝狐狸", profile.getValue())
        } finally {
            profile.setValue(previousProfile)
            listOf(legacyLayout, legacyIcons, legacyTheme, renamedLayout).forEach { it.delete() }
        }
    }

    @Test fun retiredLegacyLayoutProfileMigratesToTheRenamedKit() {
        val profile = AppPrefs.getInstance().keyboard.textKeyboardLayoutProfile
        profile.setValue("蓝狐狸")
        UserConfigFiles.textKeyboardLayoutJson("蓝狐狸")?.delete()
        UserConfigFiles.textKeyboardLayoutJson("普蓝")!!.apply {
            parentFile?.mkdirs()
            writeText("{\"bundled\":true}")
        }
        ReflectionHelpers.callInstanceMethod<Unit>(
            BundledPresets, "ensureLayoutProfile",
            ClassParameter.from(Boolean::class.java, false)
        )
        assertEquals("普蓝", profile.getValue())
    }
}
