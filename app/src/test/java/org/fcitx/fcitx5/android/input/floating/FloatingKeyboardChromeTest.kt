/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.floating

import android.graphics.Region
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.ThemePreset
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import splitties.dimensions.dp
import android.app.Activity

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 35], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class FloatingKeyboardChromeTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private var starts = 0
    private var moves = 0
    private var ends = 0
    private var docked = 0
    private var reset = 0
    private var reveals = 0
    private var corner: FloatingCorner? = null
    private val listener = object : FloatingKeyboardChrome.Listener {
        override fun onStart(corner: FloatingCorner?, rawX: Float, rawY: Float) {
            starts++
            this@FloatingKeyboardChromeTest.corner = corner
        }
        override fun onMove(corner: FloatingCorner?, rawX: Float, rawY: Float) { moves++ }
        override fun onEnd(cancelled: Boolean) { ends++ }
    }
    private lateinit var chrome: FloatingKeyboardChrome

    @Before fun setUp() {
        AppPrefs.getInstance().advanced.disableAnimation.setValue(true)
        chrome = FloatingKeyboardChrome(context, ThemePreset.PixelLight, listener,
            { docked++ }, { reset++ }, { reveals++; chrome.setControlsVisible(true); chrome.frame.showBriefly() }, {})
        Robolectric.buildActivity(Activity::class.java).setup().get().setContentView(chrome.footer)
        shadowOf(Looper.getMainLooper()).idle()
        layout(chrome.footer, context.dp(320), context.dp(48))
        layout(chrome.frame, context.dp(800), context.dp(800))
        chrome.frame.positionTo(context.dp(100), context.dp(100), context.dp(500), context.dp(500), 10f, 10f)
    }

    @Test fun hiddenResetAndGripConsumeTheFirstTapOnlyToReveal() {
        chrome.setControlsVisible(false)
        tap(chrome.footer, chrome.resetButton.x + context.dp(24), context.dp(24).toFloat(), 100)
        assertTrue(chrome.controlsVisible)
        assertEquals(0, reset)
        assertEquals(0, starts)
        assertEquals(0, docked)
        tap(chrome.footer, chrome.resetButton.x + context.dp(24), context.dp(24).toFloat(), 500)
        assertEquals(1, reset)

        chrome.setControlsVisible(false)
        fun gripTap(time: Long) = tap(chrome.footer, chrome.dragHandle.x + chrome.dragHandle.width / 2f,
            context.dp(24).toFloat(), time)
        gripTap(900)
        gripTap(1100)
        assertEquals(0, docked)
        gripTap(1250)
        assertEquals(1, docked)
    }

    @Test fun gripDragStartsAfterSlopAndCannotTurnIntoADoubleTap() {
        val grip = chrome.dragHandle
        tap(grip, 15f, 15f, 100)
        touch(grip, MotionEvent.ACTION_DOWN, 15f, 15f, 250, 250)
        touch(grip, MotionEvent.ACTION_MOVE, 16f, 16f, 250, 270)
        assertEquals(0, starts)
        touch(grip, MotionEvent.ACTION_MOVE, context.dp(60).toFloat(), 15f, 250, 290)
        assertEquals(1, starts)
        assertNull(corner)
        touch(grip, MotionEvent.ACTION_UP, context.dp(80).toFloat(), 15f, 250, 320)
        assertEquals(1, ends)
        assertEquals(2, moves)
        tap(grip, 15f, 15f, 400)
        assertEquals(0, docked)
    }

    @Test fun cornerOuterTargetsDisappearWhileTheMiddleAndKeyAreaPassThrough() {
        val region = Region()
        chrome.frame.show()
        chrome.frame.collectTouchableBounds(region)
        assertTrue(region.contains(context.dp(80), context.dp(80)))
        assertFalse(region.contains(context.dp(300), context.dp(80)))
        assertFalse(touch(chrome.frame, MotionEvent.ACTION_DOWN, context.dp(125).toFloat(),
            context.dp(125).toFloat(), 100, 100))
        assertTrue(touch(chrome.frame, MotionEvent.ACTION_DOWN, context.dp(90).toFloat(),
            context.dp(90).toFloat(), 200, 200))
        assertEquals(FloatingCorner.TopLeft, corner)
        touch(chrome.frame, MotionEvent.ACTION_CANCEL, 0f, 0f, 200, 250)
        assertEquals(1, ends)
        region.setEmpty()
        chrome.frame.collectTouchableBounds(region)
        assertTrue(region.isEmpty)
        assertFalse(touch(chrome.frame, MotionEvent.ACTION_DOWN, context.dp(90).toFloat(),
            context.dp(90).toFloat(), 300, 300))
    }

    @Test fun movingAndFadingDoNotRequestLayoutAndStopCancelsGestures() {
        chrome.frame.show()
        chrome.frame.positionTo(110, 120, 510, 520, 10f, 10f)
        chrome.frame.hide()
        chrome.setControlsVisible(false)
        assertFalse(chrome.frame.isLayoutRequested)
        assertFalse(chrome.footer.isLayoutRequested)
        chrome.stop()
        assertEquals(0f, chrome.frame.alpha)
    }

    @Test fun geometryChangesInvalidateTheDrawingEvenWhileTransparent() {
        assertEquals(0f, chrome.frame.alpha)
        shadowOf(chrome.frame).clearWasInvalidated()
        chrome.frame.positionTo(120, 130, 620, 630, 10f, 10f)
        assertTrue("A later alpha animation must not reuse the old corner display list",
            shadowOf(chrome.frame).wasInvalidated())
        assertFalse(chrome.frame.isLayoutRequested)
    }

    @Test fun footerControlsKeep48dpTargetsAndStaySeparateAtMinimumWidth() {
        layout(chrome.footer, context.dp(180), context.dp(48))
        assertEquals(context.dp(48), chrome.resetButton.width)
        assertEquals(context.dp(48), chrome.resetButton.height)
        assertEquals(context.dp(48), chrome.dragHandle.height)
        assertTrue(chrome.dragHandle.right <= chrome.resetButton.left)
    }

    private fun tap(view: View, x: Float, y: Float, time: Long) {
        touch(view, MotionEvent.ACTION_DOWN, x, y, time, time)
        touch(view, MotionEvent.ACTION_UP, x, y, time, time + 40)
        shadowOf(Looper.getMainLooper()).idle()
    }
    private fun touch(view: View, action: Int, x: Float, y: Float, down: Long, time: Long): Boolean =
        MotionEvent.obtain(down, time, action, x, y, 0).let { event ->
            try { view.dispatchTouchEvent(event) } finally { event.recycle() }
        }
    private fun layout(view: View, width: Int, height: Int) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, width, height)
    }
}
