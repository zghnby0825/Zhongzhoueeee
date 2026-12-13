/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.floating

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.ImageView
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.Theme
import splitties.dimensions.dp

/** Bottom grip and reset, adapted from PR #1005 without its mode/persistence controller. */
internal class FloatingKeyboardChrome(
    private val context: Context,
    private val theme: Theme,
    private val listener: Listener,
    private val onDock: () -> Unit,
    private val onReset: () -> Unit,
    private val onReveal: () -> Unit,
    onTouchableRegionChanged: () -> Unit,
) {
    interface Listener {
        /** null means moving the whole card. */
        fun onStart(corner: FloatingCorner?, rawX: Float, rawY: Float)
        fun onMove(corner: FloatingCorner?, rawX: Float, rawY: Float)
        fun onEnd(cancelled: Boolean)
    }

    companion object { const val FOOTER_HEIGHT_DP = 48 }

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val doubleSlop = ViewConfiguration.get(context).scaledDoubleTapSlop
    private val timeout = ViewConfiguration.getDoubleTapTimeout()
    private var pointerId = MotionEvent.INVALID_POINTER_ID
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var lastTapTime = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    var controlsVisible = true
        private set

    val frame = FloatingResizeFrame(context, listener, onTouchableRegionChanged)

    private fun ripple(): Drawable = RippleDrawable(
        ColorStateList.valueOf(theme.keyPressHighlightColor), null,
        GradientDrawable().apply { cornerRadius = context.dp(24).toFloat(); setColor(-1) }
    )

    val dragHandle = View(context).apply {
        isClickable = true
        isFocusable = true
        contentDescription = context.getString(R.string.floating_keyboard_drag)
        background = object : Drawable() {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = theme.altKeyTextColor
                strokeWidth = context.dp(4).toFloat()
                strokeCap = Paint.Cap.ROUND
            }
            override fun draw(canvas: Canvas) {
                val half = minOf(context.dp(28).toFloat(), bounds.width() / 3f)
                canvas.drawLine(bounds.exactCenterX() - half, bounds.exactCenterY(),
                    bounds.exactCenterX() + half, bounds.exactCenterY(), paint)
            }
            override fun setAlpha(alpha: Int) { paint.alpha = alpha }
            override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
            @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
        }
        foreground = ripple()
        setOnClickListener { onReveal() }
        setOnLongClickListener { onDock(); true }
        setOnTouchListener { view, event -> onDragTouch(view, event, allowDock = true) }
    }

    val resetButton = ImageView(context).apply {
        setImageResource(R.drawable.ic_baseline_settings_backup_restore_24)
        imageTintList = ColorStateList.valueOf(theme.altKeyTextColor)
        setPadding(context.dp(12), context.dp(12), context.dp(12), context.dp(12))
        background = ripple()
        contentDescription = context.getString(R.string.floating_keyboard_reset_size)
        isFocusable = true
        setOnClickListener { lastTapTime = 0L; onReset() }
    }

    val footer: FrameLayout = object : FrameLayout(context) {
        private var waking = false
        init {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            isMotionEventSplittingEnabled = false
            addView(dragHandle, LayoutParams(context.dp(96), context.dp(FOOTER_HEIGHT_DP), Gravity.CENTER))
            addView(resetButton, LayoutParams(context.dp(48), context.dp(FOOTER_HEIGHT_DP), Gravity.RIGHT).apply {
                rightMargin = context.dp(4)
            })
            setOnClickListener { onReveal() }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = MeasureSpec.getSize(widthMeasureSpec)
            dragHandle.layoutParams.width = minOf(context.dp(96), (w - context.dp(104)).coerceAtLeast(context.dp(24)))
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }

        override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                waking = !controlsVisible
                if (waking) onReveal()
            }
            return waking || super.onInterceptTouchEvent(event)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!waking) return super.onTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) waking = false
            return true
        }
    }

    fun setControlsVisible(visible: Boolean) {
        if (controlsVisible == visible) return
        controlsVisible = visible
        lastTapTime = 0L
        dragHandle.alpha = if (visible) 1f else 0f
        resetButton.alpha = if (visible) 1f else 0f
        dragHandle.importantForAccessibility = if (visible) View.IMPORTANT_FOR_ACCESSIBILITY_YES else View.IMPORTANT_FOR_ACCESSIBILITY_NO
        resetButton.importantForAccessibility = dragHandle.importantForAccessibility
    }

    fun onToolbarTouch(view: View, event: MotionEvent): Boolean = onDragTouch(view, event, allowDock = false)

    private fun onDragTouch(view: View, event: MotionEvent, allowDock: Boolean): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointerId = event.getPointerId(0)
                downX = event.rawX
                downY = event.rawY
                dragging = false
                view.isPressed = true
                view.parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (pointerId == MotionEvent.INVALID_POINTER_ID) return true
                val index = event.findPointerIndex(pointerId)
                if (index < 0) { finishDrag(true); return true }
                val x = event.getX(index) + event.rawX - event.x
                val y = event.getY(index) + event.rawY - event.y
                if (!dragging && (kotlin.math.abs(x - downX) > slop || kotlin.math.abs(y - downY) > slop)) {
                    dragging = true
                    lastTapTime = 0L
                    listener.onStart(null, downX, downY)
                    frame.show()
                }
                if (dragging) listener.onMove(null, x, y)
            }
            MotionEvent.ACTION_POINTER_UP -> if (event.getPointerId(event.actionIndex) == pointerId) finishDrag(true)
            MotionEvent.ACTION_UP -> {
                if (pointerId == MotionEvent.INVALID_POINTER_ID) return true
                val moved = dragging
                if (moved) listener.onMove(null, event.rawX, event.rawY)
                finishDrag(false)
                view.isPressed = false
                view.parent?.requestDisallowInterceptTouchEvent(false)
                if (!moved) {
                    val doubleTap = allowDock && lastTapTime != 0L && event.eventTime - lastTapTime <= timeout &&
                        kotlin.math.abs(event.rawX - lastTapX) <= doubleSlop && kotlin.math.abs(event.rawY - lastTapY) <= doubleSlop
                    if (doubleTap) { lastTapTime = 0L; onDock() }
                    else {
                        lastTapTime = if (allowDock) event.eventTime else 0L
                        lastTapX = event.rawX
                        lastTapY = event.rawY
                        if (allowDock) view.performClick() else onReveal()
                    }
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                lastTapTime = 0L
                finishDrag(true)
                view.isPressed = false
                view.parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return true
    }

    private fun finishDrag(cancelled: Boolean) {
        pointerId = MotionEvent.INVALID_POINTER_ID
        dragHandle.isPressed = false
        dragHandle.parent?.requestDisallowInterceptTouchEvent(false)
        if (dragging) {
            dragging = false
            listener.onEnd(cancelled)
            frame.hide()
        }
    }

    fun stop() {
        pointerId = MotionEvent.INVALID_POINTER_ID
        dragging = false
        lastTapTime = 0L
        dragHandle.isPressed = false
        dragHandle.parent?.requestDisallowInterceptTouchEvent(false)
        frame.stop()
    }
}
