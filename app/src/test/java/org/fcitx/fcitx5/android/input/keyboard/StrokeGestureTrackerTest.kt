/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.keyboard

import org.junit.Assert.*
import org.junit.Test

/** Pure JVM geometry and gesture arbitration tests. */
class StrokeGestureTrackerTest {
    private fun tracker() = StrokeGestureTracker(12f, 1.5f, 300, touchSlop = 8f)

    @Test fun fiveDirectionsAndTurnAreDistinct() {
        val paths = listOf(
            'h' to floatArrayOf(0f, 0f, 100f, 0f),
            's' to floatArrayOf(0f, 0f, 0f, 100f),
            'p' to floatArrayOf(100f, 0f, 0f, 100f),
            'n' to floatArrayOf(0f, 0f, 100f, 100f),
            'z' to floatArrayOf(0f, 0f, 100f, 0f, 100f, 100f)
        )
        paths.forEach { (expected, path) -> assertEquals(expected, StrokeShape.classify(path)) }
        assertEquals('h', StrokeShape.classify(floatArrayOf(0f, 100f, 100f, 0f)))
        assertNull(StrokeShape.classify(floatArrayOf(0f, 100f, 0f, 0f)))
        assertNull(StrokeShape.classify(floatArrayOf(0f, 0f, Float.NaN, 1f)))
    }

    @Test fun liftKeepsSmallDirectionChangesThatIntermediateSamplingOmits() {
        for (scale in listOf(1f, 2f, 3f)) {
            for (sign in listOf(-1f, 1f)) {
                val t = StrokeGestureTracker(12f * scale, 1.5f * scale, 300, touchSlop = 8f * scale)
                t.begin(0f, 0f, 0)
                t.move(sign * 7f * scale, 20f * scale, 20)
                assertEquals(StrokeGestureTracker.Stage.CAPTURED, t.stage)
                assertEquals('s', StrokeShape.classify(t.points, t.count))

                // This last 1dp changes the direction from 19.3 to 21.8 degrees off vertical.
                // An ordinary MOVE may be thinned, but the same coordinate on UP must be kept.
                t.move(sign * 8f * scale, 20f * scale, 25)
                assertEquals(4, t.count)
                t.move(sign * 8f * scale, 20f * scale, 30, finalPoint = true)
                assertEquals(6, t.count)
                assertEquals(sign * 8f * scale, t.points[t.count - 2], 0f)
                assertEquals(20f * scale, t.points[t.count - 1], 0f)
                assertEquals(if (sign < 0f) 'p' else 'n', t.finish())
                assertEquals(StrokeGestureTracker.Stage.IDLE, t.stage)
                assertNull(t.finish())
            }
        }
    }

    @Test fun liftInsideVerticalToleranceRemainsVerticalAndDuplicateLiftAddsNoPoint() {
        val t = tracker()
        t.begin(0f, 0f, 0)
        t.move(-8f, 20f, 20)
        assertEquals('p', StrokeShape.classify(t.points, t.count))
        t.move(-7f, 20f, 30, finalPoint = true)
        assertEquals(6, t.count)
        t.move(-7f, 20f, 31, finalPoint = true)
        assertEquals(6, t.count)
        assertEquals('s', t.finish())
    }

    @Test fun finalPointCannotBypassTapLongPressCancellationOrInvalidCoordinates() {
        val t = tracker()
        t.begin(0f, 0f, 0)
        t.move(-1f, 1f, 20, finalPoint = true)
        assertEquals(StrokeGestureTracker.Stage.PENDING, t.stage)
        assertNull(t.finish())

        t.begin(0f, 0f, 0)
        t.move(-30f, 30f, 300, finalPoint = true)
        assertEquals(StrokeGestureTracker.Stage.PASSTHROUGH, t.stage)
        assertNull(t.finish())

        t.begin(0f, 0f, 0)
        t.move(-7f, 20f, 20)
        t.cancel()
        t.move(-8f, 20f, 30, finalPoint = true)
        assertEquals(StrokeGestureTracker.Stage.CANCELLED, t.stage)
        assertEquals(0, t.count)
        assertNull(t.finish())

        t.begin(0f, 0f, 0)
        t.move(-7f, 20f, 20)
        t.move(Float.NaN, 20f, 30, finalPoint = true)
        assertEquals(StrokeGestureTracker.Stage.CANCELLED, t.stage)
        assertNull(t.finish())

        t.begin(0f, 0f, 0)
        t.move(-7f, 20f, 20)
        t.move(-8f, 20f, 10_001, finalPoint = true)
        assertEquals(StrokeGestureTracker.Stage.CANCELLED, t.stage)
        assertNull(t.finish())
    }

    @Test fun fullPathAcceptsDuplicateLiftButCancelsInsteadOfDroppingDistinctEndpoint() {
        val t = tracker()
        fun fill() {
            t.begin(0f, 0f, 0)
            repeat(511) { t.move((it + 1) * 2f, 0f, (it + 1).toLong()) }
            assertEquals(StrokeGestureTracker.Stage.CAPTURED, t.stage)
            assertEquals(t.points.size, t.count)
        }
        fill()
        t.move(1022f, 0f, 600, finalPoint = true)
        assertEquals(t.points.size, t.count)
        assertEquals('h', t.finish())

        fill()
        t.move(1023f, 0f, 600, finalPoint = true)
        assertEquals(StrokeGestureTracker.Stage.CANCELLED, t.stage)
        assertEquals(0, t.count)
        assertNull(t.finish())
    }

    @Test fun shortTapAndLongPressNeverCapture() {
        val t = tracker()
        t.begin(0f, 0f, 0)
        t.move(3f, 2f, 30)
        assertEquals(StrokeGestureTracker.Stage.PENDING, t.stage)
        assertNull(t.finish())
        t.begin(0f, 0f, 0)
        t.move(50f, 0f, 300)
        assertEquals(StrokeGestureTracker.Stage.PASSTHROUGH, t.stage)
        t.move(100f, 0f, 301)
        assertNull(t.finish())
        t.begin(0f, 0f, 0)
        t.move(50f, 0f, 10, held = true)
        assertEquals(StrokeGestureTracker.Stage.PASSTHROUGH, t.stage)
    }

    @Test fun capturedPathSurvivesLongPressDeadlineButCancelNeverRevives() {
        val t = tracker()
        t.begin(0f, 0f, 0)
        t.move(20f, 0f, 20)
        t.move(100f, 0f, 500, held = true)
        assertEquals('h', t.finish())
        t.begin(0f, 0f, 1000)
        t.move(30f, 0f, 1010)
        t.cancel()
        t.move(100f, 0f, 1020)
        assertEquals(StrokeGestureTracker.Stage.CANCELLED, t.stage)
        assertNull(t.finish())
        t.begin(0f, 0f, 2000)
        t.move(0f, 100f, 2010)
        assertEquals('s', t.finish())
    }

    @Test fun dragEligibilityResetsOnDownAndYieldsToAnActualHold() {
        val t = StrokeGestureTracker(100f, 1.5f, 300, touchSlop = 8f)
        t.begin(0f, 0f, 0)
        t.move(0f, 8f, 50)
        t.move(0f, 100f, 320, held = true)
        assertEquals(StrokeGestureTracker.Stage.PASSTHROUGH, t.stage)

        t.begin(0f, 0f, 1000)
        t.move(7f, 7f, 1050)
        t.move(0f, 100f, 1300)
        assertEquals(StrokeGestureTracker.Stage.PASSTHROUGH, t.stage)
    }

    @Test fun pathStorageAndDurationAreBounded() {
        val t = tracker()
        t.begin(0f, 0f, 0)
        repeat(600) { t.move((it + 1) * 2f, 0f, (it + 1).toLong()) }
        assertEquals(StrokeGestureTracker.Stage.CANCELLED, t.stage)
        assertNull(t.finish())
        t.begin(0f, 0f, 0)
        t.move(100f, 0f, 10_001)
        assertEquals(StrokeGestureTracker.Stage.CANCELLED, t.stage)
    }
}
