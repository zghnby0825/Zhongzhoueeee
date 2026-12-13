/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 * Gesture arbitration informed by Youmo's GlideInput (LGPL-2.1-or-later), not its engine.
 * See StrokeShape for the upstream 触宝 CN101620480B patent reference and notice.
 */
package org.fcitx.fcitx5.android.input.keyboard

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.ViewConfiguration
import org.fcitx.fcitx5.android.core.StrokeActionTarget
import org.fcitx.fcitx5.android.core.StrokeOperation
import org.fcitx.fcitx5.android.core.StrokeFilterState
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.Theme
import splitties.dimensions.dp

/** Keyboard-level takeover before child MOVE/UP. Never installed on candidate RecyclerViews. */
internal class StrokeGestureInput(
    private val keyboard: BaseKeyboard,
    theme: Theme,
    private val state: () -> StrokeFilterState,
    private val source: () -> CandidateFilterSource,
    private val enabled: () -> Boolean,
    private val keyAt: (Float, Float) -> KeyView?,
    private val cancelKeys: () -> Unit,
    private val dispatch: (StrokeActionTarget) -> Unit
) {
    private var tracker: StrokeGestureTracker? = null
    private var key: KeyView? = null
    private var downState = StrokeFilterState()
    private var downSource = CandidateFilterSource()
    private var pointer = -1
    private var swallowed = false
    private var ownsStream = false
    private var cancelKeysPending = false
    private val path = Path()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = theme.accentKeyBackgroundColor
        alpha = 210
        strokeWidth = keyboard.dp(3f)
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    fun cancel() {
        if (swallowed || (pointer < 0 && tracker == null && !ownsStream)) return
        // Even a pending press was delivered to a child. Never let its residual UP
        // fall through after cancelGestures() reset that child's click guards.
        swallowed = true
        cancelKeysPending = cancelKeysPending || !ownsStream
        ownsStream = false
        tracker?.cancel()
        tracker = null
        key = null
        cancelKeys()
        keyboard.parent?.requestDisallowInterceptTouchEvent(false)
        keyboard.invalidate()
    }

    private fun cancelChildStream(event: MotionEvent, toKeys: (MotionEvent) -> Boolean) {
        cancelKeysPending = false
        val cancelled = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
        try { toKeys(cancelled) } finally { cancelled.recycle() }
    }

    /** Losing engine eligibility before takeover must not eat an ordinary tap/long press. */
    fun invalidateContext() {
        if (ownsStream) {
            cancel()
        } else {
            tracker?.cancel()
            tracker = null
            key = null
        }
    }

    fun dispatch(event: MotionEvent, toKeys: (MotionEvent) -> Boolean): Boolean {
        val action = event.actionMasked
        val last = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
        if (action == MotionEvent.ACTION_DOWN) {
            if (tracker != null || ownsStream || cancelKeysPending) {
                cancel()
                cancelChildStream(event, toKeys)
            }
            reset()
            val value = state()
            if (enabled() && value.available && event.pointerCount == 1) {
                val start = keyAt(event.x, event.y)
                if (start?.strokeStartEnabled == true && !start.repeatEnabled && !start.doubleTapEnabled) {
                    downState = value
                    downSource = source()
                    pointer = event.getPointerId(0)
                    key = start
                    val preferences = AppPrefs.getInstance().keyboard
                    val touchSlop = ViewConfiguration.get(keyboard.context).scaledTouchSlop.toFloat()
                    // Snapshot the preference at DOWN so a live change only affects the next gesture.
                    val threshold = StrokeGestureSensitivity.thresholdPx(
                        preferences.strokeGestureSensitivity.getValue(),
                        keyboard.resources.displayMetrics.density,
                        touchSlop
                    )
                    tracker = StrokeGestureTracker(
                        threshold, keyboard.dp(1.5f), preferences.longPressDelay.getValue().toLong(), touchSlop
                    ).also {
                        it.begin(event.x, event.y, event.eventTime)
                    }
                }
            }
            return toKeys(event)
        }
        if (swallowed) {
            if (cancelKeysPending) cancelChildStream(event, toKeys)
            if (last) reset(keepSwallowing = true)
            return true
        }
        if (tracker == null) {
            if (pointer >= 0 && (action == MotionEvent.ACTION_CANCEL ||
                    event.flags and MotionEvent.FLAG_CANCELED != 0 || source() != downSource)) {
                cancel()
                if (cancelKeysPending) cancelChildStream(event, toKeys)
                if (last) reset(keepSwallowing = true)
                return true
            }
            val handled = toKeys(event)
            if (last) reset()
            return handled
        }
        val tracking = tracker ?: return toKeys(event)
        if (action == MotionEvent.ACTION_CANCEL || event.flags and MotionEvent.FLAG_CANCELED != 0 ||
            source() != downSource) {
            cancel()
            if (cancelKeysPending) cancelChildStream(event, toKeys)
            if (last) reset(keepSwallowing = true)
            return true
        }
        // Multiple fingers before takeover use ordinary typing; after takeover cancel the whole stroke.
        if (event.pointerCount != 1 || action == MotionEvent.ACTION_POINTER_DOWN ||
            action == MotionEvent.ACTION_POINTER_UP) {
            if (ownsStream) {
                cancel()
                return true
            }
            tracking.cancel()
            tracker = null
            key = null
            return toKeys(event)
        }
        if (event.getPointerId(0) != pointer) {
            cancel()
            if (cancelKeysPending) cancelChildStream(event, toKeys)
            if (last) reset(keepSwallowing = true)
            return true
        }
        val current = state()
        if (!enabled() || !current.available || current.context != downState.context) {
            invalidateContext()
            if (swallowed) {
                if (last) reset(keepSwallowing = true)
                return true
            }
            return toKeys(event)
        }
        if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP) {
            val held = key?.strokeTakeoverBlocked == true
            for (i in 0 until event.historySize) {
                tracking.move(event.getHistoricalX(0, i), event.getHistoricalY(0, i), event.getHistoricalEventTime(i), held)
            }
            tracking.move(event.x, event.y, event.eventTime, held,
                finalPoint = action == MotionEvent.ACTION_UP)
            if (tracking.stage == StrokeGestureTracker.Stage.PASSTHROUGH) {
                tracker = null
                key = null
                return toKeys(event)
            }
            if (tracking.stage == StrokeGestureTracker.Stage.CANCELLED) {
                cancel()
                if (cancelKeysPending) cancelChildStream(event, toKeys)
                if (last) reset(keepSwallowing = true)
                return true
            }
            if (tracking.stage == StrokeGestureTracker.Stage.CAPTURED && !ownsStream) {
                ownsStream = true
                // Clear key gesture state before framework CANCEL: no residual swipe or popup selection.
                cancelKeys()
                cancelChildStream(event, toKeys)
                // Releasing keys can flush a deferred composition/layout recreation.
                if (swallowed || tracker !== tracking) {
                    if (last) reset(keepSwallowing = true)
                    return true
                }
                keyboard.parent?.requestDisallowInterceptTouchEvent(true)
            }
            if (ownsStream) {
                keyboard.invalidate()
                if (action == MotionEvent.ACTION_UP) {
                    val operation = when (tracking.finish()) {
                        'h' -> StrokeOperation.HORIZONTAL
                        's' -> StrokeOperation.VERTICAL
                        'p' -> StrokeOperation.LEFT_FALLING
                        'n' -> StrokeOperation.DOT
                        'z' -> StrokeOperation.TURN
                        else -> null
                    }
                    reset(keepSwallowing = true)
                    if (operation != null) dispatch(StrokeActionTarget(downState.context, operation))
                }
                return true
            }
        }
        val handled = toKeys(event)
        if (last) reset()
        return handled
    }

    private fun reset(keepSwallowing: Boolean = false) {
        tracker = null
        key = null
        ownsStream = false
        swallowed = keepSwallowing
        cancelKeysPending = false
        pointer = -1
        keyboard.parent?.requestDisallowInterceptTouchEvent(false)
        keyboard.invalidate()
    }

    fun draw(canvas: Canvas) {
        val tracking = tracker ?: return
        if (!ownsStream || swallowed || tracking.count < 4) return
        path.reset()
        path.moveTo(tracking.points[0], tracking.points[1])
        var i = 2
        while (i < tracking.count) { path.lineTo(tracking.points[i], tracking.points[i + 1]); i += 2 }
        canvas.drawPath(path, paint)
    }
}
