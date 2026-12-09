/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.font

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FontSetTest {
    @Test
    fun legacyJsonCommentsAndFallbackOrderRoundTrip() {
        val config = FontSet.decode("""{
            // Keep the order: the second file is the fallback.
            "font": "latin.ttf, 中文.otf,latin.ttf",
            "cand_font": ["中文.otf", "latin.ttf"],
            "cand_font_size": "28",
            "font_size": 50
        }""")

        assertEquals(listOf("latin.ttf", "中文.otf"), config.fonts[FontRole.Base.key])
        assertEquals(listOf("中文.otf", "latin.ttf"), config.fonts[FontRole.Candidate.key])
        assertEquals(28f, config.sizes[FontRole.Candidate.key])
        assertEquals(config, FontSet.decode(config.encode()))
    }

    @Test
    fun roleEditsPreserveOtherRolesAndUnknownSettings() {
        val initial = FontSet.decode("""{"key_alt_font":["a.ttc","b.otc"],"cand_font_size":24,"future":{"mode":"keep"}}""")
        val changed = initial.withSize(FontRole.Candidate, 30f)

        assertEquals(listOf("a.ttc", "b.otc"), changed.fonts[FontRole.KeyAlt.key])
        assertEquals(30f, changed.sizes[FontRole.Candidate.key])
        assertEquals(initial.extra, changed.extra)
        assertNull(changed.withSize(FontRole.Candidate, null).sizes[FontRole.Candidate.key])
    }

    @Test
    fun unicodeFacesKeepPriorityAndMatchConfiguredRanges() {
        val config = FontSet(
            facesEnabled = true,
            faces = listOf(
                FontFace(fileName = "digits.ttf", ranges = listOf(FontRange(0x30, 10))),
                FontFace(systemFamily = SystemFamilies.Serif.id, ranges = listOf(FontRange(0x4E00, 20_992))),
                FontFace(fileName = "fallback.otf"),
            ),
        )
        val decoded = FontSet.decode(config.encode())

        assertTrue(decoded.facesEnabled)
        assertEquals(config.faces, decoded.faces)
        assertTrue(decoded.faces.first().matches('7'.code))
        assertFalse(decoded.faces.first().matches('文'.code))
        assertTrue(decoded.faces[1].matches('文'.code))
        assertEquals("fallback.otf", decoded.faces.last().displayName)
    }

    @Test
    fun malformedFontFilesSizesAndUnicodeRangesAreRejected() {
        listOf("7.9", "72.1", "NaN", "Infinity").forEach { size ->
            assertTrue(size, runCatching { FontSet.decode("{\"cand_font_size\":\"$size\"}") }.isFailure)
        }
        listOf("../escape.ttf", "/system/font.ttf", "folder\\file.ttf", "wrong.png").forEach { file ->
            assertTrue(file, runCatching { FontSet.decode("{\"font\":\"$file\"}") }.isFailure)
        }
        assertTrue(runCatching { FontRange(0x10FFFF, 2) }.isFailure)
        assertTrue(runCatching { FontSet.decode("{broken") }.isFailure)
    }

    @Test
    fun oldConfigsKeepNoUnicodeOverrideAndOnlyGooseFontRolesAreExposed() {
        val config = FontSet.decode("""{"font":"legacy.ttf","cand_font_size":20}""")

        assertFalse(config.facesEnabled)
        assertTrue(config.faces.isEmpty())
        assertFalse(config.encode().contains(FontSet.FACES_KEY))
        assertEquals(
            setOf("font", "key_main_font", "key_alt_font", "cand_font", "comment_font", "popup_key_font", "preedit_font"),
            FontRole.entries.map { it.key }.toSet(),
        )
    }
}
