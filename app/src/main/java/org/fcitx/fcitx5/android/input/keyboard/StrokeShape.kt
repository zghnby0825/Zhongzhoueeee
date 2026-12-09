/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 *
 * Adapted from Youmo, lib/ime-core/.../input/keyboard/StrokeShape.kt.
 * Only the geometric single-stroke classifier is reused, not its engine or handwriting system.
 * Upstream identifies this keyboard stroke-filter technique with 触宝 CN101620480B.
 * The copyright license is not a patent license; retain this notice for distribution review.
 */
package org.fcitx.fcitx5.android.input.keyboard

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.hypot

/** 横竖撇点捺折 by path geometry alone (upstream reference: 触宝 CN101620480B). */
object StrokeShape {
    const val BENT = 0.35f
    const val TURN = 60.0
    /** A tiny hook at the end is not a full turn. */
    const val ARM = 0.25f
    const val STRAIGHT = 0.15f
    private const val DEPTH = 2
    const val FLAT = 30.0
    /** 提. */
    const val RISE = 75.0
    const val STEEP = 20.0
    private const val DOWN = -90.0
    private const val HALF_TURN = 180.0

    /** x/y pairs, y down; returns h/s/p/n/z, or null for no usable direction. */
    fun classify(path: FloatArray, count: Int = path.size): Char? {
        require(count >= 0 && count % 2 == 0 && count <= path.size)
        if (count < 4 || (0 until count).any { !path[it].isFinite() }) return null
        val x0 = path[0]
        val y0 = path[1]
        val x1 = path[count - 2]
        val y1 = path[count - 1]
        val dx = x1 - x0
        val dy = y1 - y0
        val length = hypot(dx, dy)
        if (length <= 0f) return null
        if (bent(path, 0, count / 2 - 1, x0, y0, x1, y1, length, DEPTH)) return 'z'
        val angle = Math.toDegrees(atan2(-dy.toDouble(), dx.toDouble()))
        return when {
            abs(angle) <= FLAT || abs(angle) >= HALF_TURN - FLAT -> 'h'
            angle > 0 && angle <= RISE -> 'h'
            angle > 0 -> null
            abs(angle - DOWN) <= STEEP -> 's'
            angle < DOWN -> 'p'
            else -> 'n'
        }
    }

    @Suppress("LongParameterList")
    private fun bent(path: FloatArray, from: Int, to: Int, x0: Float, y0: Float, x1: Float, y1: Float, length: Float, depth: Int): Boolean {
        val at = farthest(path, from, to, x0, y0, x1, y1, length)
        val far = if (at < 0) 0f else strays(path, at, x0, y0, x1, y1, length)
        if (far <= 0f) return false
        if (far > BENT * length) return true
        val ax = path[2 * at] - x0
        val ay = path[2 * at + 1] - y0
        val bx = x1 - path[2 * at]
        val by = y1 - path[2 * at + 1]
        val a = hypot(ax, ay)
        val b = hypot(bx, by)
        if (a <= 0f || b <= 0f || minOf(a, b) < ARM * maxOf(a, b)) return false
        val cos = ((ax * bx + ay * by) / (a * b)).coerceIn(-1f, 1f)
        if (Math.toDegrees(acos(cos.toDouble())) <= TURN) return false
        val ref = maxOf(a, b)
        return arm(path, from, at, depth, ref) && arm(path, at, to, depth, ref)
    }

    private fun arm(path: FloatArray, from: Int, to: Int, depth: Int, ref: Float): Boolean {
        val x0 = path[2 * from]
        val y0 = path[2 * from + 1]
        val x1 = path[2 * to]
        val y1 = path[2 * to + 1]
        val length = hypot(x1 - x0, y1 - y0)
        if (length <= 0f || to - from < 2) return true
        val at = farthest(path, from, to, x0, y0, x1, y1, length)
        if (at < 0 || strays(path, at, x0, y0, x1, y1, length) <= STRAIGHT * ref) return true
        return depth > 0 && bent(path, from, to, x0, y0, x1, y1, length, depth - 1)
    }

    @Suppress("LongParameterList")
    private fun farthest(path: FloatArray, from: Int, to: Int, x0: Float, y0: Float, x1: Float, y1: Float, length: Float): Int {
        var far = -1f
        var at = -1
        for (k in from..to) {
            val d = strays(path, k, x0, y0, x1, y1, length)
            if (d > far) { far = d; at = k }
        }
        return at
    }

    @Suppress("LongParameterList")
    private fun strays(path: FloatArray, k: Int, x0: Float, y0: Float, x1: Float, y1: Float, length: Float): Float =
        abs((x1 - x0) * (y0 - path[2 * k + 1]) - (x0 - path[2 * k]) * (y1 - y0)) / length
}
