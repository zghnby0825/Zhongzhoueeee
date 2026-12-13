/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.keyboard

import kotlin.math.abs
import kotlin.math.hypot

/** Small bounded single-pointer state machine, independent of MotionEvent for regression tests. */
internal class StrokeGestureTracker(
    private val threshold: Float,
    private val sampleDistance: Float,
    private val longPressMillis: Long,
    private val touchSlop: Float
) {
    enum class Stage { IDLE, PENDING, CAPTURED, CANCELLED, PASSTHROUGH }
    var stage = Stage.IDLE
        private set
    val points = FloatArray(1024)
    var count = 0
        private set
    private var startedAt = 0L
    private var dragStarted = false

    fun begin(x: Float, y: Float, time: Long) {
        stage = Stage.PENDING
        startedAt = time
        dragStarted = false
        count = 2
        points[0] = x
        points[1] = y
    }

    /** Intermediate moves may be thinned, but a distinct lift point must reach the classifier. */
    fun move(x: Float, y: Float, time: Long, held: Boolean = false, finalPoint: Boolean = false) {
        if (stage != Stage.PENDING && stage != Stage.CAPTURED) return
        if (!x.isFinite() || !y.isFinite() || time - startedAt > 10_000L) { cancel(); return }
        if (stage == Stage.PENDING) {
            if (held || (!dragStarted && time - startedAt >= longPressMillis)) {
                stage = Stage.PASSTHROUGH
                return
            }
            val fromDownX = x - points[0]
            val fromDownY = y - points[1]
            // Match the key's per-axis long-press slop. Capture still needs the full stroke distance.
            val axisDistance = maxOf(abs(fromDownX), abs(fromDownY))
            if (axisDistance > 0f && axisDistance >= touchSlop) dragStarted = true
            if (hypot(fromDownX, fromDownY) >= threshold) stage = Stage.CAPTURED
        }
        val dx = x - points[count - 2]
        val dy = y - points[count - 1]
        if (dx == 0f && dy == 0f) return
        // Thinning is only for intermediate moves; the lift determines the final direction.
        if (!finalPoint && hypot(dx, dy) < sampleDistance) return
        if (count + 2 > points.size) { cancel(); return }
        points[count++] = x
        points[count++] = y
    }

    fun finish(): Char? {
        val result = if (stage == Stage.CAPTURED) StrokeShape.classify(points, count) else null
        stage = Stage.IDLE
        count = 0
        return result
    }

    fun cancel() { stage = Stage.CANCELLED; count = 0 }
}
