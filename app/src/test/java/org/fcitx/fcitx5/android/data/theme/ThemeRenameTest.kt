/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.theme

import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.security.MessageDigest
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class ThemeRenameTest {
    private val root get() = FcitxApplication.getInstance().themeFilesDirectory

    private fun <T> complete(block: suspend CoroutineScope.() -> T): T {
        val work = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).async(block = block)
        val deadline = System.nanoTime() + 12_000_000_000L
        while (!work.isCompleted && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue("Theme operation completed", work.isCompleted)
        return runBlocking { work.await() }
    }

    private fun pair(base: String): ThemeFamily {
        val light = ThemePreset.PixelLight.deriveCustomNoBackground("$base·浅色").copy(pairedFrom = "source light")
        val dark = ThemePreset.PixelDark.deriveCustomNoBackground("$base·深色").copy(pairedFrom = "source dark")
        ThemeManager.saveTheme(light)
        ThemeManager.saveTheme(dark)
        return ThemeManager.getAllThemeFamilies().single { it.containsName(light.name) }
    }

    @Test fun unchangedNameAndConflictingBaseBothKeepOnePair() {
        val family = pair("Original")
        val originalNames = family.deletableThemes.map { it.name }
        assertEquals(originalNames, complete { ThemeManager.renameThemeFamily(family, "Original") }.getOrThrow())
        pair("Taken")
        val prefs = ThemeManager.prefs
        prefs.lightModeTheme.setValue(family.light!!)
        prefs.darkModeTheme.setValue(family.dark!!)
        prefs.normalModeTheme.setValue(family.dark)
        val names = complete { ThemeManager.renameThemeFamily(family, "Taken") }.getOrThrow()
        assertEquals(listOf("Taken (2)·浅色", "Taken (2)·深色"), names)
        val renamed = ThemeManager.getAllThemeFamilies().single { it.containsName(names.first()) }
        assertTrue(renamed.isPairGenerated && renamed.containsName(names.last()))
        assertEquals(names.first(), prefs.lightModeTheme.storedName())
        assertEquals(names.last(), prefs.darkModeTheme.storedName())
        assertEquals(names.last(), prefs.normalModeTheme.storedName())
        val singles = complete { ThemeManager.dissolveThemePair(renamed) }.getOrThrow()
        val cards = ThemeFamily.group(ThemeFilesManager.listThemes()).filter { card -> singles.any(card::containsName) }
        assertEquals(2, cards.size)
        assertTrue(cards.all { !it.isDualMode && (it.primaryTheme as Theme.Custom).pairedFrom == null })
        assertEquals(singles.first(), prefs.lightModeTheme.storedName())
        assertEquals(singles.last(), prefs.darkModeTheme.storedName())
    }

    @Test fun staleDissolvePreservesTheNewerEdit() {
        val family = pair("Stale")
        val light = family.light as Theme.Custom
        val newer = light.copy(keyTextColor = 0xff301729.toInt())
        ThemeManager.saveTheme(newer)
        assertTrue(complete { ThemeManager.dissolveThemePair(family) }.isFailure)
        assertEquals(newer, ThemeManager.getTheme(light.name))
        assertEquals(newer, ThemeFilesManager.listThemes().single { it.name == light.name })
    }

    @Test fun renamingRetainsTheBackgroundAndRejectsAnUnpublishedFileReplacement() {
        val image = File(root, "shared-background.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val original = ThemePreset.TransparentLight.deriveCustomBackground("Image", image.name, image.name)
        ThemeManager.saveTheme(original)
        val loaded = ThemeFilesManager.listThemes().single { it.name == original.name }
        ThemeManager.refreshThemes(listOf(loaded))
        val renamed = complete { ThemeManager.renameTheme(loaded, "Renamed image") }.getOrThrow()
        val reloaded = ThemeFilesManager.listThemes().single { it.name == renamed.name }
        assertEquals(image.canonicalPath, File(reloaded.backgroundImage!!.croppedFilePath).canonicalPath)
        assertArrayEquals(byteArrayOf(1, 2, 3), image.readBytes())
        val newer = reloaded.copy(keyTextColor = 123)
        ThemeFilesManager.saveThemeFiles(newer)
        assertTrue(complete { ThemeManager.renameTheme(renamed, "Third image") }.isFailure)
        assertEquals(123, ThemeFilesManager.listThemes().single { it.name == renamed.name }.keyTextColor)
    }

    @Test fun simultaneousRenamesToOneTargetKeepTheLosingOriginal() {
        val first = ThemePreset.PixelLight.deriveCustomNoBackground("First")
        val second = ThemePreset.PixelDark.deriveCustomNoBackground("Second")
        ThemeManager.saveTheme(first)
        ThemeManager.saveTheme(second)
        val results = complete {
            val mutex = ReflectionHelpers.getField<Mutex>(ThemeManager, "editorSaveMutex")
            mutex.lock()
            val attempts = try {
                listOf(first, second).map { source ->
                    async(start = CoroutineStart.UNDISPATCHED) { ThemeManager.renameTheme(source, "Target") }
                }
            } finally { mutex.unlock() }
            attempts.awaitAll()
        }
        assertEquals(1, results.count { it.isSuccess })
        val loser = if (results.first().isSuccess) second else first
        assertEquals(loser, ThemeManager.getTheme(loser.name))
        assertEquals(results.single { it.isSuccess }.getOrThrow(), ThemeManager.getTheme("Target"))
    }

    @Test fun failedSecondPublicationRollsBackBothFilesAndSelection() {
        val storage = ThemeManager.prefs.normalModeTheme.sharedPreferences
        val key = "test_selected_theme"
        storage.edit().putString(key, "oldLight").commit()
        File(root, "oldLight.json").writeText("old light")
        File(root, "oldDark.json").writeText("old dark")
        val names = linkedMapOf("oldLight" to "newLight", "oldDark" to "newDark")
        assertThrows(Exception::class.java) {
            ThemeRenameTransaction.apply(root, storage, listOf(key), names) { old ->
                if (old == "oldDark") {
                    val blocked = File(root, "newDark.json")
                    assertTrue(blocked.mkdir())
                    File(blocked, "fixture").writeText("keep")
                }
                "renamed $old"
            }
        }
        assertEquals("old light", File(root, "oldLight.json").readText())
        assertEquals("old dark", File(root, "oldDark.json").readText())
        assertFalse(File(root, "newLight.json").exists())
        assertEquals("keep", File(root, "newDark.json/fixture").readText())
        assertEquals("oldLight", storage.getString(key, null))
    }

    @Test fun interruptedRenameIsRolledBackBeforeListingThemes() = checkInterruptedRename(replaced = false)

    @Test fun recoveryPreservesANewerDefinitionAtTheDestination() = checkInterruptedRename(replaced = true)

    private fun checkInterruptedRename(replaced: Boolean) {
        val family = pair("Interrupted")
        val id = UUID.randomUUID().toString()
        val dir = File(root, ".theme-rename-$id").also { assertTrue(it.mkdir()) }
        val (light, dark) = family.deletableThemes
        assertTrue(File(root, "${light.name}.json").renameTo(File(dir, "0.old")))
        assertTrue(File(root, "${dark.name}.json").renameTo(File(dir, "1.old")))
        val destination = File(root, "newLight.json")
        destination.writeText(if (replaced) "changed light" else "pending light")
        File(dir, "1.new").writeText("pending dark")
        val storage = ThemeManager.prefs.normalModeTheme.sharedPreferences
        fun entry(old: String, new: String, value: String): String {
            val bytes = value.toByteArray()
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
            return """{"old":"$old","new":"$new","bytes":${bytes.size},"sha256":"$hash"}"""
        }
        val entries = listOf(entry(light.name, "newLight", "pending light"), entry(dark.name, "newDark", "pending dark"))
        val record = """{"id":"$id","entries":[${entries.joinToString(",")}]}"""
        File(dir, "plan").writeText(record)
        assertTrue(storage.edit().putString("pending_theme_definition_rename", record).commit())
        assertTrue(ThemeFilesManager.listThemes().containsAll(listOf(light, dark)))
        if (replaced) assertEquals("changed light", destination.readText()) else assertFalse(destination.exists())
        assertFalse(dir.exists())
        assertFalse(storage.contains("pending_theme_definition_rename"))
    }
}
