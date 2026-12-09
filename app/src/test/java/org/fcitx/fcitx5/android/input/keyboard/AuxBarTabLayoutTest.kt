/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.keyboard

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AuxBarTabLayoutTest {

    @Test
    fun invalidInputReturnsNoHeights() {
        assertArrayEquals(IntArray(0), resolveVerticalAuxBarTabItemHeights(0, 3))
        assertArrayEquals(IntArray(0), resolveVerticalAuxBarTabItemHeights(-1, 3))
        assertArrayEquals(IntArray(0), resolveVerticalAuxBarTabItemHeights(400, 0))
        assertArrayEquals(IntArray(0), resolveVerticalAuxBarTabItemHeights(400, -1))
    }

    @Test
    fun defaultVisibleCountKeepsSixAndAHalfRows() {
        (1..6).forEach { count ->
            val heights = resolveVerticalAuxBarTabItemHeights(401, count)
            assertEquals(401, heights.sum())
            assertTrue(heights.maxOrNull()!! - heights.minOrNull()!! <= 1)
        }
        val heights = resolveVerticalAuxBarTabItemHeights(containerHeight = 650, itemCount = 8)
        assertArrayEquals(IntArray(8) { 100 }, heights)
        assertEquals(650, 6 * heights.first() + heights.first() / 2)
    }

    @Test
    fun customVisibleCountFillsHeightThenScrolls() {
        (1..5).forEach { count ->
            val heights = resolveVerticalAuxBarTabItemHeights(401, count, 5f)
            assertEquals(401, heights.sum())
            assertTrue(heights.maxOrNull()!! - heights.minOrNull()!! <= 1)
        }
        val heights = resolveVerticalAuxBarTabItemHeights(containerHeight = 500, itemCount = 8, visibleCount = 5f)
        assertArrayEquals(IntArray(8) { 100 }, heights)
        assertArrayEquals(
            IntArray(6) { 100 },
            resolveVerticalAuxBarTabItemHeights(containerHeight = 500, itemCount = 6, visibleCount = 5f)
        )
    }

    @Test
    fun strokeRowsAlwaysDivideTheViewportIntoFiveReachableCategories() {
        for (height in listOf(401, 300, 200, 5)) {
            val heights = resolveVerticalAuxBarTabItemHeights(height, 5, 5f)
            assertEquals(5, heights.size)
            assertEquals(height, heights.sum())
            assertTrue(heights.all { it > 0 })
            assertTrue(heights.maxOrNull()!! - heights.minOrNull()!! <= 1)
        }
    }

    @Test
    fun syllableScrollRowsUseNormalizedVisibleCount() {
        assertArrayEquals(IntArray(12) { 150 }, resolveVerticalAuxBarTabItemHeights(450, 12, 0f))
        assertArrayEquals(IntArray(12) { 50 }, resolveVerticalAuxBarTabItemHeights(450, 12, 99f))
        for (invalid in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            assertArrayEquals(IntArray(12) { 100 }, resolveVerticalAuxBarTabItemHeights(650, 12, invalid))
        }
    }

    @Test
    fun visibleCountIsClampedToSupportedRange() {
        assertEquals(3f, AuxBarConfig.normalizeTabVisibleCount(0f))
        assertEquals(9f, AuxBarConfig.normalizeTabVisibleCount(99f))
        assertEquals(6.5f, AuxBarConfig.normalizeTabVisibleCount(null))
        assertEquals(6.5f, AuxBarConfig.normalizeTabVisibleCount(Float.NaN))
        assertEquals(5f, AuxBarConfig.normalizeTabVisibleCount(5f))
    }
}
