/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.font

import kotlinx.coroutines.runBlocking
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.input.config.ConfigProviders
import org.fcitx.fcitx5.android.input.config.UserConfigFiles
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class FontSetIntegrationTest {
    @Test fun namedThemeBindingOverridesGlobalAndClearingItRestoresGlobal() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val global = FontSets.createFontSet(context, "Global", FontSet(sizes = mapOf("key_main_font" to 18f)))
        val bound = FontSets.createFontSet(context, "Bound", FontSet(sizes = mapOf("key_main_font" to 30f)))
        FontSets.selectGlobalFontSet(context, global)
        ConfigProviders.setThemeFontsetName(bound)
        FontSets.syncThemeBinding(context, boundFontSet = bound)
        assertEquals(FontSets.configFile(context, bound), ConfigProviders.fontsetFile())
        assertEquals(listOf("30.0"), ConfigProviders.readFontsetPathMapSnapshot().getOrThrow()!!.value["key_main_font_size"])
        assertEquals(30f, FontSets.snapshot.config.sizes["key_main_font"])

        ConfigProviders.setThemeFontsetName(null)
        FontSets.syncThemeBinding(context, boundFontSet = null)
        assertEquals(FontSets.configFile(context, global), ConfigProviders.fontsetFile())
        assertEquals(listOf("18.0"), ConfigProviders.readFontsetPathMapSnapshot().getOrThrow()!!.value["key_main_font_size"])
    }

    @Test fun exportingImportedSkinFontsUsesItsPrivateFilesAndSharedImports() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val profile = UserConfigFiles.themeFontsetJson("Bundled")!!
        profile.parentFile!!.mkdirs()
        val config = FontSet(fonts = mapOf("key_main_font" to listOf("private.ttf", "shared.otf")))
        profile.writeText(config.encode())
        val localBytes = byteArrayOf(1, 2, 3)
        val sharedBytes = byteArrayOf(4, 5, 6)
        File(profile.parentFile, "private.ttf").writeBytes(localBytes)
        File(FontSets.directory(context), "private.ttf").writeBytes(byteArrayOf(9))
        File(FontSets.directory(context), "shared.otf").writeBytes(sharedBytes)
        val output = ByteArrayOutputStream()
        val result = FontSetArchive.exportToZip(context, "Bundled", config, output).getOrThrow()
        assertTrue(result.missingFonts.isEmpty())
        val entries = mutableMapOf<String, ByteArray>()
        ZipInputStream(output.toByteArray().inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes()
            }
        }
        assertArrayEquals(localBytes, entries["fonts/private.ttf"])
        assertArrayEquals(sharedBytes, entries["fonts/shared.otf"])

        val copy = FontSets.duplicateFontSet(context, "Bundled", "Copy")
        val renamed = FontSets.renameFontSet(context, copy, "Renamed")
        assertArrayEquals(localBytes, FontSets.fontFile(context, "private.ttf", renamed).readBytes())
        assertArrayEquals(sharedBytes, FontSets.fontFile(context, "shared.otf", renamed).readBytes())
    }
}
