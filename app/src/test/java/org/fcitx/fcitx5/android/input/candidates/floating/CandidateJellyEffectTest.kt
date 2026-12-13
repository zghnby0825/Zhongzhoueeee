/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.candidates.floating

import android.animation.ValueAnimator
import android.app.Application
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CandidateJellyEffectTest {
    @Test fun tapsFollowThePaintedPanelAndKeepTheirGestureCoordinates() {
        val view = View(RuntimeEnvironment.getApplication()).apply { layout(0, 0, 240, 100) }
        val effect = CandidateJellyEffect(view, 100, 420)
        ReflectionHelpers.setField(effect, "deformation", 0.3f)

        assertFalse(touch(effect, MotionEvent.ACTION_DOWN, 2f) { error("Outside the painted panel") })
        assertTrue(touch(effect, MotionEvent.ACTION_DOWN, 29f) { mapped ->
            assertEquals(20f, mapped.y, 0.01f)
            true
        })

        ReflectionHelpers.setField(effect, "deformation", 0f)
        assertTrue(touch(effect, MotionEvent.ACTION_UP, 29f) { mapped ->
            assertEquals(20f, mapped.y, 0.01f)
            true
        })
        assertTrue(touch(effect, MotionEvent.ACTION_DOWN, 29f) { mapped ->
            assertEquals(29f, mapped.y, 0f)
            true
        })
    }

    @Test fun interruptingAnimationPreservesNinePatchOutlinePolicy() {
        val view = View(RuntimeEnvironment.getApplication()).apply { clipToOutline = false }
        val effect = CandidateJellyEffect(view, 100, 420)
        effect.start()
        effect.cancel()
        assertFalse(view.clipToOutline)
    }

    @Test fun continuousCursorUpdatesKeepTheCurrentPoseAndAnimator() {
        val view = View(RuntimeEnvironment.getApplication()).apply { layout(0, 0, 240, 100) }
        val effect = CandidateJellyEffect(view, 100, 420)
        effect.startMove(12f, 0f)
        val animator = ReflectionHelpers.getField<ValueAnimator>(effect, "moveAnimator")
        val pose = ReflectionHelpers.getField<FloatArray>(effect, "movePose")
        animator.currentPlayTime = 48L
        assertTrue(effect.isDeformed)
        repeat(60) { i ->
            val before = pose.copyOf()
            effect.startMove(4f, 0f)
            if (i >= 30) effect.startMove(0f, -8f)
            assertSame(animator, ReflectionHelpers.getField<ValueAnimator>(effect, "moveAnimator"))
            assertArrayEquals(before, pose, 0f)
            ShadowSystemClock.advanceBy(Duration.ofMillis(16))
            animator.currentPlayTime = 48L + (i + 1) * 16L
        }
        assertTrue("The latest vertical motion must drive the skew", pose[3] > 0f)
        assertEquals(48L + 60 * 16 + 336, animator.duration)
        animator.currentPlayTime = animator.duration
        assertFalse(effect.isDeformed)
        animator.end()
        assertFalse(animator.isStarted)
        effect.startMove(-10f, 0f)
        assertSame(animator, ReflectionHelpers.getField<ValueAnimator>(effect, "moveAnimator"))
        effect.cancel()
        assertFalse(effect.isDeformed)
    }

    private fun touch(
        effect: CandidateJellyEffect,
        action: Int,
        y: Float,
        dispatch: (MotionEvent) -> Boolean,
    ): Boolean {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, 40f, y, 0)
        return try {
            effect.dispatchTouchEvent(event, dispatch)
        } finally {
            event.recycle()
        }
    }
}
