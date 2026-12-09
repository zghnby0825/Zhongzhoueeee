/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeFamilyTest {
    @Test
    fun lightAndDarkCustomThemesAreOneDeletionFamily() {
        val light = ThemePreset.PixelLight.deriveCustomNoBackground("风吹荷·浅色")
        val dark = ThemePreset.PixelDark.deriveCustomNoBackground("风吹荷·深色")

        val family = ThemeFamily.group(listOf(light, dark)).single()

        assertEquals("风吹荷", family.displayName)
        assertTrue(family.isDualMode)
        assertEquals(setOf(light.name, dark.name), family.deletableThemes.map { it.name }.toSet())
    }

    @Test
    fun unrelatedSingleThemesRemainIndependentDeletionFamilies() {
        val first = ThemePreset.PixelLight.deriveCustomNoBackground("夏日")
        val second = ThemePreset.PixelDark.deriveCustomNoBackground("夜色")

        val families = ThemeFamily.group(listOf(first, second))

        assertEquals(2, families.size)
        assertEquals(setOf(first.name, second.name), families.flatMap { it.deletableThemes }.map { it.name }.toSet())
    }
}
