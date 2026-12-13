/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.bar

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Application
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class KawaiiBarPagesTest {
    @Test fun movingPageAcceptsTapsOnlyWithinItsVisibleBounds() {
        withPages { bar, idle, candidate, _ ->
            val idleEvents = mutableListOf<Int>()
            val candidateEvents = mutableListOf<Int>()
            idle.setOnTouchListener { _, event -> idleEvents.add(event.actionMasked); true }
            candidate.setOnTouchListener { _, event -> candidateEvents.add(event.actionMasked); true }

            assertTrue(touch(bar, MotionEvent.ACTION_DOWN, 30f))
            bar.showPage(1, -1)
            setSlideTime(bar)
            assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), idleEvents)
            assertFalse(touch(bar, MotionEvent.ACTION_DOWN, 55f))
            assertTrue(touch(bar, MotionEvent.ACTION_DOWN, 5f))
            assertTrue(touch(bar, MotionEvent.ACTION_UP, 5f))
            assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), candidateEvents)
        }
    }

    @Test fun reversalKeepsOffsetsAndImmediateTitleSwitchResetsBothPages() {
        withPages { bar, idle, candidate, title ->
            bar.showPage(1, -1)
            setSlideTime(bar)
            val idleOffset = idle.translationY
            val candidateOffset = candidate.translationY
            bar.showPage(0, 1)
            assertEquals(idleOffset, idle.translationY, 0.01f)
            assertEquals(candidateOffset, candidate.translationY, 0.01f)

            bar.showPage(2)
            assertEquals(View.VISIBLE, title.visibility)
            for (page in listOf(idle, candidate)) {
                assertEquals(View.INVISIBLE, page.visibility)
                assertEquals(0f, page.translationY, 0f)
            }
        }
    }

    private fun withPages(block: (KawaiiBarPages, View, View, View) -> Unit) {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val pages = KawaiiBarPages(activity)
            val children = List(3) {
                View(activity).also { pages.addView(it, FrameLayout.LayoutParams(-1, -1)) }
            }
            pages.showPage(0)
            activity.setContentView(pages)
            pages.measure(exactly(200), exactly(60))
            pages.layout(0, 0, 200, 60)
            block(pages, children[0], children[1], children[2])
        }
    }

    private fun setSlideTime(bar: KawaiiBarPages) {
        ReflectionHelpers.getField<ValueAnimator>(bar, "slide").currentPlayTime = 60
    }

    private fun exactly(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)

    private fun touch(bar: KawaiiBarPages, action: Int, y: Float): Boolean {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, 20f, y, 0)
        return try { bar.dispatchTouchEvent(event) } finally { event.recycle() }
    }
}
