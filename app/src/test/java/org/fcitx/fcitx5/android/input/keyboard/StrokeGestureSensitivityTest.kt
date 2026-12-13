/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.keyboard

import org.junit.Assert.*
import org.junit.Test

class StrokeGestureSensitivityTest {
    @Test fun middleDefaultIs50DpAndAllPresetsHonorPlatformThreshold() {
        assertSame(StrokeGestureSensitivityLevel.MEDIUM, StrokeGestureSensitivity.DEFAULT_VALUE)
        for (density in listOf(0.75f, 1f, 1.5f, 2f, 3.5f)) {
            for (slop in listOf(0f, 8f * density, 18f * density, 36f * density)) {
                assertEquals(maxOf(75f * density, slop), threshold(StrokeGestureSensitivityLevel.LOW, density, slop), 0f)
                assertEquals(maxOf(50f * density, slop), threshold(StrokeGestureSensitivityLevel.MEDIUM, density, slop), 0f)
                assertEquals(maxOf(25f * density, slop), threshold(StrokeGestureSensitivityLevel.HIGH, density, slop), 0f)
            }
        }
    }

    @Test fun namedLevelsAreOrderedByDeliberateness() {
        assertEquals(75, StrokeGestureSensitivityLevel.LOW.distanceDp)
        assertEquals(50, StrokeGestureSensitivityLevel.MEDIUM.distanceDp)
        assertEquals(25, StrokeGestureSensitivityLevel.HIGH.distanceDp)
        assertTrue(threshold(StrokeGestureSensitivityLevel.LOW) > threshold(StrokeGestureSensitivityLevel.MEDIUM))
        assertTrue(threshold(StrokeGestureSensitivityLevel.MEDIUM) > threshold(StrokeGestureSensitivityLevel.HIGH))
    }

    @Test fun legacyValuesMapToTheSameNamedTiers() {
        assertEquals(StrokeGestureSensitivityLevel.LOW, StrokeGestureSensitivity.fromLegacyValue(0))
        assertEquals(StrokeGestureSensitivityLevel.LOW, StrokeGestureSensitivity.fromLegacyValue(33))
        assertEquals(StrokeGestureSensitivityLevel.MEDIUM, StrokeGestureSensitivity.fromLegacyValue(50))
        assertEquals(StrokeGestureSensitivityLevel.MEDIUM, StrokeGestureSensitivity.fromLegacyValue(66))
        assertEquals(StrokeGestureSensitivityLevel.HIGH, StrokeGestureSensitivity.fromLegacyValue(67))
        assertEquals(StrokeGestureSensitivityLevel.HIGH, StrokeGestureSensitivity.fromLegacyValue(100))
        assertEquals(StrokeGestureSensitivityLevel.LOW, StrokeGestureSensitivity.fromLegacyValue(Int.MIN_VALUE))
        assertEquals(StrokeGestureSensitivityLevel.HIGH, StrokeGestureSensitivity.fromLegacyValue(Int.MAX_VALUE))
    }

    @Test fun platformTouchSlopIsAlwaysTheLowerBound() {
        for (level in StrokeGestureSensitivityLevel.values()) {
            assertTrue(threshold(level, 2f, 18f) >= 18f)
            assertEquals(400f, threshold(level, 2f, 400f), 0f)
        }
        assertEquals(25f, threshold(StrokeGestureSensitivityLevel.HIGH, 1f, 8f), 0f)
    }

    @Test fun densityScalesAllPresetDistances() {
        for (level in StrokeGestureSensitivityLevel.values()) {
            assertEquals(threshold(level) * 3f, threshold(level, 3f), 0.00001f)
        }
    }

    @Test fun lowSensitivityCapturesAt75DpButNotBelow() {
        for (density in listOf(0.75f, 1f, 2f, 3.5f)) {
            val low = tracker(StrokeGestureSensitivityLevel.LOW, density)
            low.begin(0f, 0f, 0)
            low.move(74f * density, 0f, 20, finalPoint = true)
            assertEquals(StrokeGestureTracker.Stage.PENDING, low.stage)
            assertNull(low.finish())
            low.begin(0f, 0f, 0)
            low.move(75f * density, 0f, 20, finalPoint = true)
            assertEquals(StrokeGestureTracker.Stage.CAPTURED, low.stage)
            assertEquals('h', low.finish())
        }
    }

    @Test fun malformedDisplayMetricsNeverProduceNaNOrAnUnboundedThreshold() {
        for (density in listOf(Float.NaN, Float.POSITIVE_INFINITY, 0f, -2f)) {
            assertEquals(50f, threshold(StrokeGestureSensitivity.DEFAULT_VALUE, density), 0f)
        }
        for (slop in listOf(Float.NaN, Float.POSITIVE_INFINITY, -2f)) {
            assertEquals(50f, threshold(StrokeGestureSensitivity.DEFAULT_VALUE, 1f, slop), 0f)
        }
    }

    @Test fun sameMovementPassesThroughAtLowAndMediumButCapturesAtHighSensitivity() {
        val low = tracker(StrokeGestureSensitivityLevel.LOW)
        low.begin(0f, 0f, 0)
        low.move(40f, 0f, 20, finalPoint = true)
        assertEquals(StrokeGestureTracker.Stage.PENDING, low.stage)
        assertNull(low.finish())
        val medium = tracker(StrokeGestureSensitivityLevel.MEDIUM)
        medium.begin(0f, 0f, 0)
        medium.move(40f, 0f, 20, finalPoint = true)
        assertEquals(StrokeGestureTracker.Stage.PENDING, medium.stage)
        assertNull(medium.finish())
        val high = tracker(StrokeGestureSensitivityLevel.HIGH)
        high.begin(0f, 0f, 0)
        high.move(40f, 0f, 20, finalPoint = true)
        assertEquals(StrokeGestureTracker.Stage.CAPTURED, high.stage)
        assertEquals('h', high.finish())
    }

    @Test fun highAndMediumCaptureAtTheirNewBoundariesButNotBelowThem() {
        for (density in listOf(0.75f, 1f, 2f, 3.5f)) {
            val high = tracker(StrokeGestureSensitivityLevel.HIGH, density)
            high.begin(0f, 0f, 0)
            high.move(24f * density, 0f, 20, finalPoint = true)
            assertEquals(StrokeGestureTracker.Stage.PENDING, high.stage)
            assertNull(high.finish())
            high.begin(0f, 0f, 0)
            high.move(25f * density, 0f, 20, finalPoint = true)
            assertEquals(StrokeGestureTracker.Stage.CAPTURED, high.stage)
            assertEquals('h', high.finish())

            val medium = tracker(StrokeGestureSensitivityLevel.MEDIUM, density)
            medium.begin(0f, 0f, 0)
            medium.move(49f * density, 0f, 20, finalPoint = true)
            assertEquals(StrokeGestureTracker.Stage.PENDING, medium.stage)
            assertNull(medium.finish())
            medium.begin(0f, 0f, 0)
            medium.move(50f * density, 0f, 20, finalPoint = true)
            assertEquals(StrokeGestureTracker.Stage.CAPTURED, medium.stage)
            assertEquals('h', medium.finish())
        }
    }

    @Test fun sensitivityDoesNotBypassLongPressCancellationOrGeometry() {
        for (level in StrokeGestureSensitivityLevel.values()) {
            val tracker = tracker(level)
            tracker.begin(0f, 0f, 0)
            tracker.move(200f, 0f, 300, finalPoint = true)
            assertEquals(StrokeGestureTracker.Stage.PASSTHROUGH, tracker.stage)
            assertNull(tracker.finish())
            tracker.begin(0f, 0f, 0)
            tracker.move(200f, 0f, 20)
            tracker.cancel()
            tracker.move(300f, 0f, 30, finalPoint = true)
            assertNull(tracker.finish())
            tracker.begin(0f, 0f, 0)
            tracker.move(-200f, 200f, 20, finalPoint = true)
            assertEquals('p', tracker.finish())
        }
    }

    private fun threshold(
        level: StrokeGestureSensitivityLevel,
        density: Float = 1f,
        slop: Float = 0f
    ) = StrokeGestureSensitivity.thresholdPx(level, density, slop)

    private fun tracker(level: StrokeGestureSensitivityLevel, density: Float = 1f): StrokeGestureTracker {
        val slop = 8f * density
        return StrokeGestureTracker(threshold(level, density, slop), 1.5f * density, 300, slop)
    }
}
