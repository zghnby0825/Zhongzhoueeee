/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeFamilyTest {
    @Test fun counterpartNamesFollowTheSourceFamilyInBothDirectionsAndSkipOccupiedNames() {
        val light = ThemePreset.PixelLight.deriveCustomNoBackground("Industrial Orange Light")
        val dark = ThemePreset.PixelDark.deriveCustomNoBackground("Industrial Orange Dark")
        assertEquals("Industrial Orange·浅色", ThemeFamily.counterpartName(dark))
        val preferred = ThemeFamily.counterpartName(light)
        assertEquals("Industrial Orange·深色", preferred)
        val alternative = ThemeFamily.counterpartName(light, setOf(preferred))
        assertTrue(alternative != preferred)
        val family = ThemeFamily.group(listOf(light, dark.copy(name = alternative))).single()
        assertEquals("Industrial Orange", family.displayName)
        assertTrue(family.isDualMode)
    }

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

    @Test
    fun pairAllocatesOneBaseAcrossDarkOnlyAndNormalizedDiskConflicts() {
        val existingDark = ThemePreset.PixelDark.deriveCustomNoBackground("秋水·深色")
        val (lightName, darkName) = ThemeFamily.allocatePairNames("秋水", listOf(existingDark), setOf("秋水 (2) Dark"))
        assertEquals("秋水 (3)·浅色" to "秋水 (3)·深色", lightName to darkName)

        val light = ThemePreset.PixelLight.deriveCustomNoBackground(lightName).copy(pairedFrom = "源浅色")
        val dark = ThemePreset.PixelDark.deriveCustomNoBackground(darkName).copy(pairedFrom = "源深色")
        val families = ThemeFamily.group(listOf(existingDark, light, dark))
        assertEquals(existingDark, families.first().dark)
        assertEquals(light, families.last().light)
        assertEquals(dark, families.last().dark)
        assertTrue(families.last().isPairGenerated)
    }

    @Test
    fun pairValidationRejectsBadPathsAndUnwritableVariantNames() {
        for (name in listOf("A/B", "A:B", "随机主题", "字".repeat(100))) {
            assertThrows(IllegalArgumentException::class.java) { ThemeFamily.validatePairName(name) }
        }
    }
}
