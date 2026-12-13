/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.floating

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingKeyboardGeometryTest {
    private val area = FloatingBounds(0, 20, 800, 700)
    private val start = FloatingBounds(200, 200, 600, 500)
    private val result = FloatingBounds()

    @Test fun eachCornerKeepsTheOppositeCornerFixed() {
        for (corner in FloatingCorner.entries) {
            FloatingKeyboardGeometry.resize(area, start, corner, 40, 30, 180, 148, result)
            when (corner) {
                FloatingCorner.TopLeft -> assertBounds(240, 230, 600, 500)
                FloatingCorner.TopRight -> assertBounds(200, 230, 640, 500)
                FloatingCorner.BottomLeft -> assertBounds(240, 200, 600, 530)
                FloatingCorner.BottomRight -> assertBounds(200, 200, 640, 530)
            }
        }
    }

    @Test fun resizeClampsAtTheMinimumAndSafeWindowEdges() {
        FloatingKeyboardGeometry.resize(area, start, FloatingCorner.TopLeft, 9999, 9999, 180, 148, result)
        assertBounds(420, 352, 600, 500)
        FloatingKeyboardGeometry.resize(area, start, FloatingCorner.TopLeft, -9999, -9999, 180, 148, result)
        assertBounds(0, 20, 600, 500)
        FloatingKeyboardGeometry.resize(area, start, FloatingCorner.BottomRight, 9999, 9999, 180, 148, result)
        assertBounds(200, 200, 800, 700)
    }

    @Test fun aWindowSmallerThanTheStartAndMinimumNeverProducesInvalidBounds() {
        val small = FloatingBounds(50, 30, 170, 160)
        for (corner in FloatingCorner.entries) {
            FloatingKeyboardGeometry.resize(small, start, corner, -999, 999, 180, 240, result)
            assertBounds(50, 30, 170, 160)
        }
        FloatingKeyboardGeometry.clamp(small, 400, 800, -200, 900, result)
        assertBounds(50, 30, 170, 160)
    }

    @Test fun movingKeepsSizeAndClampsBothAxes() {
        FloatingKeyboardGeometry.clamp(area, 400, 300, 999, -99, result)
        assertBounds(400, 20, 800, 320)
    }

    @Test fun repeatedMovesAlwaysUseTheOriginalAnchor() {
        FloatingKeyboardGeometry.resize(area, start, FloatingCorner.TopLeft, 70, 80, 180, 148, result)
        FloatingKeyboardGeometry.resize(area, start, FloatingCorner.TopLeft, 10, -20, 180, 148, result)
        assertBounds(210, 180, 600, 500)
        assertEquals(200, start.left)
        assertEquals(200, start.top)
    }

    @Test fun everyCornerAndDragDirectionStaysWithinTheArea() {
        for (corner in FloatingCorner.entries) for (dx in -1000..1000 step 100) for (dy in -1000..1000 step 100) {
            FloatingKeyboardGeometry.resize(area, start, corner, dx, dy, 180, 148, result)
            assertTrue(result.left >= area.left && result.top >= area.top)
            assertTrue(result.right <= area.right && result.bottom <= area.bottom)
            assertTrue(result.width >= 180 && result.height >= 148)
        }
    }

    private fun assertBounds(left: Int, top: Int, right: Int, bottom: Int) {
        assertEquals(left, result.left)
        assertEquals(top, result.top)
        assertEquals(right, result.right)
        assertEquals(bottom, result.bottom)
    }
}
