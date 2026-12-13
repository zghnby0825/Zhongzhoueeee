/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.floating

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.view.MotionEvent
import android.view.View
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import splitties.dimensions.dp

/** Corner brackets from PR #1005, with larger, visible-only outer touch targets. */
internal class FloatingResizeFrame(
    context: Context,
    private val listener: FloatingKeyboardChrome.Listener,
    private val onTouchableRegionChanged: () -> Unit,
) : View(context) {
    private val target = Rect()
    private val hitRect = Rect()
    private val arc = RectF()
    private val path = Path()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = dp(3).toFloat()
        color = 0xEEFFFFFF.toInt()
        setShadowLayer(dp(2).toFloat(), 0f, 0f, 0x99000000.toInt())
    }
    private val innerGrab = dp(10)
    private val outerGrab = dp(38)
    private val gap = dp(4).toFloat()
    private val arm = dp(16).toFloat()
    private var topRadius = 0f
    private var bottomRadius = 0f
    private var pathDirty = true
    private var outerTargetsVisible = false
    private var activeCorner: FloatingCorner? = null
    private var pointerId = MotionEvent.INVALID_POINTER_ID
    private val hideRunnable = Runnable { hide() }

    init {
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        alpha = 0f
    }

    fun positionTo(left: Int, top: Int, right: Int, bottom: Int, topRadius: Float, bottomRadius: Float) {
        if (target.left == left && target.top == top && target.right == right && target.bottom == bottom &&
            this.topRadius == topRadius && this.bottomRadius == bottomRadius) return
        target.set(left, top, right, bottom)
        this.topRadius = topRadius
        this.bottomRadius = bottomRadius
        pathDirty = true
        // Alpha animations can reuse a hardware display list recorded before the frame
        // faded out. Mark the new geometry dirty even at alpha == 0 so reset/reveal
        // redraws the brackets without requiring a subsequent corner touch.
        invalidate()
    }

    fun showBriefly() {
        show()
        postDelayed(hideRunnable, 1_500L)
    }

    fun show() {
        removeCallbacks(hideRunnable)
        animate().cancel()
        setOuterTargetsVisible(true)
        if (AppPrefs.getInstance().advanced.disableAnimation.getValue()) {
            alpha = 1f
        } else {
            animate().alpha(1f).setStartDelay(0L).setDuration(120L).withEndAction(null).start()
        }
    }

    fun hide() {
        removeCallbacks(hideRunnable)
        animate().cancel()
        if (AppPrefs.getInstance().advanced.disableAnimation.getValue()) {
            alpha = 0f
            setOuterTargetsVisible(false)
        } else {
            animate().alpha(0f).setStartDelay(260L).setDuration(220L)
                .withEndAction { setOuterTargetsVisible(false) }.start()
        }
    }

    fun stop() {
        removeCallbacks(hideRunnable)
        animate().cancel()
        activeCorner = null
        pointerId = MotionEvent.INVALID_POINTER_ID
        parent?.requestDisallowInterceptTouchEvent(false)
        alpha = 0f
        setOuterTargetsVisible(false)
    }

    private fun setOuterTargetsVisible(visible: Boolean) {
        if (outerTargetsVisible == visible) return
        outerTargetsVisible = visible
        onTouchableRegionChanged()
    }

    private fun cornerRect(corner: FloatingCorner) {
        val x = if (corner == FloatingCorner.TopLeft || corner == FloatingCorner.BottomLeft) target.left else target.right
        val y = if (corner == FloatingCorner.TopLeft || corner == FloatingCorner.TopRight) target.top else target.bottom
        val outside = if (outerTargetsVisible) outerGrab else 0
        val leftCorner = corner == FloatingCorner.TopLeft || corner == FloatingCorner.BottomLeft
        val topCorner = corner == FloatingCorner.TopLeft || corner == FloatingCorner.TopRight
        hitRect.set(
            x - if (leftCorner) outside else innerGrab,
            y - if (topCorner) outside else innerGrab,
            x + if (leftCorner) innerGrab else outside,
            y + if (topCorner) innerGrab else outside,
        )
    }

    fun collectTouchableBounds(out: Region) {
        if (!outerTargetsVisible || visibility != VISIBLE) return
        for (corner in FloatingCorner.entries) {
            cornerRect(corner)
            out.op(hitRect, Region.Op.UNION)
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (target.isEmpty) return
        if (pathDirty) {
            path.reset()
            bracket(target.left.toFloat(), target.top.toFloat(), topRadius, 1f, 1f)
            bracket(target.right.toFloat(), target.top.toFloat(), topRadius, -1f, 1f)
            bracket(target.left.toFloat(), target.bottom.toFloat(), bottomRadius, 1f, -1f)
            bracket(target.right.toFloat(), target.bottom.toFloat(), bottomRadius, -1f, -1f)
            pathDirty = false
        }
        canvas.drawPath(path, paint)
    }

    private fun bracket(x: Float, y: Float, radius: Float, sx: Float, sy: Float) {
        val r = radius.coerceAtLeast(0f)
        val cx = x + sx * r
        val cy = y + sy * r
        val outer = r + gap
        arc.set(cx - outer, cy - outer, cx + outer, cy + outer)
        path.moveTo(x - sx * gap, y + sy * (r + arm))
        path.lineTo(x - sx * gap, cy)
        val start = if (sx > 0f) 180f else 0f
        path.arcTo(arc, start, 90f * sx * sy)
        path.lineTo(x + sx * (r + arm), y - sy * gap)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val corner = FloatingCorner.entries.firstOrNull {
                    cornerRect(it)
                    hitRect.contains(event.x.toInt(), event.y.toInt())
                } ?: return false
                activeCorner = corner
                pointerId = event.getPointerId(0)
                parent?.requestDisallowInterceptTouchEvent(true)
                show()
                listener.onStart(corner, event.rawX, event.rawY)
            }
            MotionEvent.ACTION_MOVE -> {
                val corner = activeCorner ?: return false
                val index = event.findPointerIndex(pointerId)
                if (index >= 0) listener.onMove(corner,
                    event.getX(index) + event.rawX - event.x, event.getY(index) + event.rawY - event.y)
                else finish(true)
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (event.getPointerId(event.actionIndex) == pointerId) finish(true)
            }
            MotionEvent.ACTION_UP -> {
                val corner = activeCorner ?: return false
                listener.onMove(corner, event.rawX, event.rawY)
                finish(false)
                performClick()
            }
            MotionEvent.ACTION_CANCEL -> finish(true)
        }
        return true
    }

    private fun finish(cancelled: Boolean) {
        if (activeCorner == null) return
        activeCorner = null
        pointerId = MotionEvent.INVALID_POINTER_ID
        parent?.requestDisallowInterceptTouchEvent(false)
        listener.onEnd(cancelled)
        hide()
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }
}
