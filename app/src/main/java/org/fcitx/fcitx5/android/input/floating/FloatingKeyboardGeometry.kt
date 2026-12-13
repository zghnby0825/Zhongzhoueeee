/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.floating

internal enum class FloatingCorner { TopLeft, TopRight, BottomLeft, BottomRight }

/** Reused by a gesture; no Android dependency or allocation on MOVE. */
internal class FloatingBounds(
    var left: Int = 0,
    var top: Int = 0,
    var right: Int = 0,
    var bottom: Int = 0,
) {
    val width get() = right - left
    val height get() = bottom - top

    fun set(left: Int, top: Int, right: Int, bottom: Int) {
        this.left = left
        this.top = top
        this.right = right
        this.bottom = bottom
    }
}

/** Adapted from fcitx5-android PR #1005, 084f8094e4bc4539a36435b2c18712795f54e150. */
internal object FloatingKeyboardGeometry {
    /** Resize two edges while keeping the opposite corner fixed, within the current window. */
    fun resize(
        area: FloatingBounds,
        start: FloatingBounds,
        corner: FloatingCorner,
        dx: Int,
        dy: Int,
        minWidth: Int,
        minHeight: Int,
        out: FloatingBounds,
    ) {
        if (area.width <= 0 || area.height <= 0) {
            out.set(start.left, start.top, start.right, start.bottom)
            return
        }
        val minW = minWidth.coerceIn(1, area.width)
        val minH = minHeight.coerceIn(1, area.height)
        var left = start.left.coerceIn(area.left, area.right - minW)
        var top = start.top.coerceIn(area.top, area.bottom - minH)
        var right = start.right.coerceIn(left + minW, area.right)
        var bottom = start.bottom.coerceIn(top + minH, area.bottom)
        when (corner) {
            FloatingCorner.TopLeft -> {
                left = (left + dx).coerceIn(area.left, right - minW)
                top = (top + dy).coerceIn(area.top, bottom - minH)
            }
            FloatingCorner.TopRight -> {
                right = (right + dx).coerceIn(left + minW, area.right)
                top = (top + dy).coerceIn(area.top, bottom - minH)
            }
            FloatingCorner.BottomLeft -> {
                left = (left + dx).coerceIn(area.left, right - minW)
                bottom = (bottom + dy).coerceIn(top + minH, area.bottom)
            }
            FloatingCorner.BottomRight -> {
                right = (right + dx).coerceIn(left + minW, area.right)
                bottom = (bottom + dy).coerceIn(top + minH, area.bottom)
            }
        }
        out.set(left, top, right, bottom)
    }

    fun clamp(area: FloatingBounds, width: Int, height: Int, x: Int, y: Int, out: FloatingBounds) {
        val w = width.coerceIn(1, area.width.coerceAtLeast(1))
        val h = height.coerceIn(1, area.height.coerceAtLeast(1))
        val left = x.coerceIn(area.left, (area.right - w).coerceAtLeast(area.left))
        val top = y.coerceIn(area.top, (area.bottom - h).coerceAtLeast(area.top))
        out.set(left, top, left + w, top + h)
    }
}
