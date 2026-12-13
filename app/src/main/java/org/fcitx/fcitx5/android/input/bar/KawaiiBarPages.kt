/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.bar

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout

/** The incoming page moves its drawing and touch bounds together. */
internal class KawaiiBarPages(context: Context) : FrameLayout(context) {
    var displayedChild = -1
        private set

    private var slide: ValueAnimator? = null
    private var departing: View? = null
    private var departingAccessibility = IMPORTANT_FOR_ACCESSIBILITY_AUTO
    private var hasPageTouch = false

    init {
        // Additional fingers stay with the current gesture during a page transition.
        isMotionEventSplittingEnabled = false
    }

    /** A direction of -1 enters from above, 1 enters from below, and 0 switches immediately. */
    fun showPage(index: Int, slideFrom: Int = 0) {
        if (index == displayedChild) return
        val previous = getChildAt(displayedChild)
        val next = getChildAt(index)
        val reversing = next === departing
        val incomingOffset = if (reversing) next.translationY else slideFrom * height.toFloat()
        val outgoingOffset = if (reversing) previous.translationY else 0f
        cancelPageTouch()
        finishSlide()
        displayedChild = index
        val animate = previous != null && slideFrom != 0 && height > 0 && isAttachedToWindow && isShown
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            child.visibility = if (child === next || animate && child === previous) VISIBLE else INVISIBLE
        }
        if (!animate) return

        departing = previous
        departingAccessibility = previous.importantForAccessibility
        previous.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        val finalOutgoingOffset = -slideFrom * height.toFloat()
        next.translationY = incomingOffset
        previous.translationY = outgoingOffset
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 200L
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener {
                val fraction = it.animatedFraction
                next.translationY = incomingOffset * (1f - fraction)
                previous.translationY = outgoingOffset + (finalOutgoingOffset - outgoingOffset) * fraction
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (slide === animation) {
                        slide = null
                        finishSlide()
                    }
                }
            })
        }
        slide = animator
        animator.start()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN && departing != null) {
            val page = getChildAt(displayedChild)
            if (event.y < page.y || event.y >= page.y + page.height) return false
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) hasPageTouch = false
        val handled = super.dispatchTouchEvent(event)
        if (action == MotionEvent.ACTION_DOWN) hasPageTouch = handled
        return handled
    }

    private fun cancelPageTouch() {
        if (!hasPageTouch) return
        hasPageTouch = false
        val now = SystemClock.uptimeMillis()
        val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        try {
            super.dispatchTouchEvent(cancel)
        } finally {
            cancel.recycle()
        }
    }

    private fun finishSlide() {
        val running = slide
        slide = null
        running?.cancel()
        departing?.let { page ->
            page.visibility = INVISIBLE
            page.translationY = 0f
            page.importantForAccessibility = departingAccessibility
        }
        departing = null
        getChildAt(displayedChild)?.translationY = 0f
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (h != oldh && slide != null) finishSlide()
    }

    override fun onDetachedFromWindow() {
        cancelPageTouch()
        finishSlide()
        super.onDetachedFromWindow()
    }
}
