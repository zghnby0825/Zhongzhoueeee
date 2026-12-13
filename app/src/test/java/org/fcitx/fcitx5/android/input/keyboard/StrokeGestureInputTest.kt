/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.keyboard

import android.view.MotionEvent
import android.view.ViewConfiguration
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.core.StrokeActionContext
import org.fcitx.fcitx5.android.core.StrokeActionTarget
import org.fcitx.fcitx5.android.core.StrokeFilterState
import org.fcitx.fcitx5.android.core.StrokeOperation
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.SplitKeyboardStateManager
import org.fcitx.fcitx5.android.data.theme.ThemePreset
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** MotionEvent arbitration tests. Child delivery is recorded, not a native engine/mock IME. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class StrokeGestureInputTest {
    private class Fixture {
        private val context = RuntimeEnvironment.getApplication()
        private val theme = ThemePreset.PixelLight
        init { SplitKeyboardStateManager.init(context) }
        // AlphabetKey builds the punctuation action eagerly; it must be non-empty.
        val keyboard = object : BaseKeyboard(context, theme, { listOf(listOf(AlphabetKey("a", "!"))) }) {
            override fun currentLayoutSignature() = "stroke-test"
        }
        val key = TextKeyView(context, theme, KeyDef.Appearance.Text("a", 16f)).apply {
            strokeStartEnabled = true
        }
        var state = StrokeFilterState(available = true, context = StrokeActionContext(1, 2))
        var source = CandidateFilterSource("source", CandidateFilterMode.PINYIN)
        var enabled = true
        var cancels = 0
        val keys = mutableListOf<Int>()
        val strokes = mutableListOf<StrokeActionTarget>()
        val input = StrokeGestureInput(keyboard, theme, { state }, { source }, { enabled },
            { _, _ -> key }, { cancels++; key.cancelGestures() }, { strokes += it })

        fun send(action: Int, x: Float = 0f, time: Long = 0, fingers: Int = 1, flags: Int = 0, y: Float = 20f) {
            val properties = Array(fingers) { index -> MotionEvent.PointerProperties().apply { id = index } }
            val coords = Array(fingers) { MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f } }
            val event = MotionEvent.obtain(0, time, action, fingers, properties, coords,
                0, 0, 1f, 1f, 0, 0, 0, flags)
            try { input.dispatch(event) { keys += it.actionMasked; true } }
            finally { event.recycle() }
        }
    }

    private fun fixture(block: (Fixture) -> Unit) {
        val preferences = AppPrefs.getInstance().keyboard
        val preference = preferences.longPressDelay
        val sensitivity = preferences.strokeGestureSensitivity
        val old = preference.getValue()
        val oldSensitivity = sensitivity.getValue()
        preference.setValue(300)
        sensitivity.setValue(StrokeGestureSensitivity.DEFAULT_VALUE)
        val f = Fixture()
        try { block(f) } finally {
            f.input.cancel()
            f.keyboard.onDetach()
            preference.setValue(old)
            sensitivity.setValue(oldSensitivity)
        }
    }

    private fun movementBetweenThresholds(f: Fixture): Float {
        val density = f.keyboard.resources.displayMetrics.density
        val slop = ViewConfiguration.get(f.keyboard.context).scaledTouchSlop.toFloat()
        val low = StrokeGestureSensitivity.thresholdPx(StrokeGestureSensitivityLevel.LOW, density, slop)
        val high = StrokeGestureSensitivity.thresholdPx(StrokeGestureSensitivityLevel.HIGH, density, slop)
        assertTrue("Fixture must expose different low/high thresholds", low > high)
        return (low + high) / 2f
    }

    @Test fun sensitivityPreferenceChangesTakeoverForTheSameMovement() = fixture { f ->
        val preference = AppPrefs.getInstance().keyboard.strokeGestureSensitivity
        val movement = movementBetweenThresholds(f)
        preference.setValue(StrokeGestureSensitivityLevel.LOW)
        f.send(MotionEvent.ACTION_DOWN)
        f.send(MotionEvent.ACTION_UP, movement, 20)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), f.keys)
        assertTrue(f.strokes.isEmpty())
        f.keys.clear()
        preference.setValue(StrokeGestureSensitivityLevel.HIGH)
        f.send(MotionEvent.ACTION_DOWN)
        f.send(MotionEvent.ACTION_UP, movement, 20)
        f.send(MotionEvent.ACTION_UP, movement, 21)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), f.keys)
        assertEquals(listOf(StrokeActionTarget(f.state.context, StrokeOperation.HORIZONTAL)), f.strokes)
    }

    @Test fun sensitivityIsSnapshottedAtDownAndChangesOnlyTheNextGesture() = fixture { f ->
        val preference = AppPrefs.getInstance().keyboard.strokeGestureSensitivity
        val movement = movementBetweenThresholds(f)
        preference.setValue(StrokeGestureSensitivityLevel.LOW)
        f.send(MotionEvent.ACTION_DOWN)
        preference.setValue(StrokeGestureSensitivityLevel.HIGH)
        f.send(MotionEvent.ACTION_UP, movement, 20)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), f.keys)
        assertTrue(f.strokes.isEmpty())
        f.keys.clear()
        f.send(MotionEvent.ACTION_DOWN)
        preference.setValue(StrokeGestureSensitivityLevel.LOW)
        f.send(MotionEvent.ACTION_UP, movement, 20)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), f.keys)
        assertEquals(1, f.strokes.size)
        f.keys.clear()
        f.send(MotionEvent.ACTION_DOWN)
        f.send(MotionEvent.ACTION_UP, movement, 20)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), f.keys)
        assertEquals(1, f.strokes.size)
    }

    @Test fun earlyMovementCanReachEachStrokeDistanceAfterTheLongPressDeadline() = fixture { f ->
        val slop = ViewConfiguration.get(f.keyboard.context).scaledTouchSlop.toFloat()
        val density = f.keyboard.resources.displayMetrics.density
        for (level in StrokeGestureSensitivityLevel.entries) {
            AppPrefs.getInstance().keyboard.strokeGestureSensitivity.setValue(level)
            val threshold = StrokeGestureSensitivity.thresholdPx(level, density, slop)
            assertTrue(slop < threshold)
            f.keys.clear()
            f.strokes.clear()
            f.send(MotionEvent.ACTION_DOWN)
            f.send(MotionEvent.ACTION_MOVE, slop, 50)
            f.send(MotionEvent.ACTION_MOVE, threshold - 1f, 310)
            assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_MOVE), f.keys)
            f.send(MotionEvent.ACTION_UP, threshold, 320)
            assertEquals(MotionEvent.ACTION_CANCEL, f.keys.last())
            assertEquals(listOf(StrokeActionTarget(f.state.context, StrokeOperation.HORIZONTAL)), f.strokes)
        }
    }

    @Test fun highestSensitivityStillPreservesLongPressAndPreCaptureCancel() = fixture { f ->
        AppPrefs.getInstance().keyboard.strokeGestureSensitivity.setValue(StrokeGestureSensitivityLevel.HIGH)
        val movement = movementBetweenThresholds(f)
        f.send(MotionEvent.ACTION_DOWN)
        f.send(MotionEvent.ACTION_UP, movement, 300)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), f.keys)
        f.keys.clear()
        f.send(MotionEvent.ACTION_DOWN)
        f.send(MotionEvent.ACTION_CANCEL, time = 5)
        f.send(MotionEvent.ACTION_UP, movement, 20)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), f.keys)
        assertTrue(f.strokes.isEmpty())
    }

    @Test fun shortTapAndLongHoldStayWithKeys() = fixture { f ->
        f.send(MotionEvent.ACTION_DOWN)
        f.send(MotionEvent.ACTION_UP, 1f, 20)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), f.keys)
        f.keys.clear()
        f.send(MotionEvent.ACTION_DOWN)
        f.send(MotionEvent.ACTION_MOVE, 200f, 400)
        f.input.invalidateContext() // a long-press action changed the composition
        f.send(MotionEvent.ACTION_UP, 220f, 450)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP), f.keys)
        assertEquals(0, f.cancels)
        assertTrue(f.strokes.isEmpty())
    }

    @Test fun capturedCrossKeyStrokeCancelsChildrenAndDispatchesOnlyOnce() = fixture { f ->
        f.send(MotionEvent.ACTION_DOWN)
        f.send(MotionEvent.ACTION_MOVE, 200f, 20)
        f.send(MotionEvent.ACTION_UP, 300f, 40)
        f.send(MotionEvent.ACTION_UP, 300f, 41) // residual UP is not a second key
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), f.keys)
        assertEquals(listOf(StrokeActionTarget(f.state.context, StrokeOperation.HORIZONTAL)), f.strokes)
    }

    @Test fun liftBelowSamplingDistanceUsesItsActualDirectionAndDispatchesOnce() = fixture { f ->
        val density = f.keyboard.resources.displayMetrics.density
        val downX = 100f * density
        val downY = 20f * density
        val endY = downY + 100f * density
        for ((sign, operation) in listOf(-1f to StrokeOperation.LEFT_FALLING, 1f to StrokeOperation.DOT)) {
            f.keys.clear()
            f.strokes.clear()
            val moveX = downX + sign * 36f * density
            val liftX = downX + sign * 37f * density
            // 19.8 degrees at MOVE, 20.3 at UP; the last 1dp is below the 1.5dp sample spacing.
            f.send(MotionEvent.ACTION_DOWN, downX, y = downY)
            f.send(MotionEvent.ACTION_MOVE, moveX, 20, y = endY)
            f.send(MotionEvent.ACTION_MOVE, liftX, 25, y = endY)
            assertTrue(f.strokes.isEmpty())
            f.send(MotionEvent.ACTION_UP, liftX, 30, y = endY)
            f.send(MotionEvent.ACTION_UP, liftX, 31, y = endY)
            assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), f.keys)
            assertEquals(listOf(StrokeActionTarget(f.state.context, operation)), f.strokes)
        }
    }

    @Test fun cancelledLiftNearDirectionBoundaryNeverDispatches() = fixture { f ->
        val density = f.keyboard.resources.displayMetrics.density
        val downX = 100f * density
        val downY = 20f * density
        val endY = downY + 100f * density
        f.send(MotionEvent.ACTION_DOWN, downX, y = downY)
        f.send(MotionEvent.ACTION_MOVE, downX - 36f * density, 20, y = endY)
        f.send(MotionEvent.ACTION_UP, downX - 37f * density, 30,
            flags = MotionEvent.FLAG_CANCELED, y = endY)
        f.send(MotionEvent.ACTION_UP, downX - 37f * density, 31, y = endY)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), f.keys)
        assertTrue(f.strokes.isEmpty())
    }

    @Test fun cancelBeforeCaptureSwallowsResidualUpThenNextTapWorks() = fixture { f ->
        f.send(MotionEvent.ACTION_DOWN)
        f.send(MotionEvent.ACTION_CANCEL, time = 5)
        f.send(MotionEvent.ACTION_UP, time = 10)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), f.keys)
        f.send(MotionEvent.ACTION_DOWN)
        f.send(MotionEvent.ACTION_UP, time = 20)
        assertEquals(MotionEvent.ACTION_UP, f.keys.last())
        assertTrue(f.strokes.isEmpty())
    }

    @Test fun layoutAndContextChangesCancelCapturedButPendingContextDoesNotEatTap() = fixture { f ->
        f.send(MotionEvent.ACTION_DOWN)
        f.input.cancel() // reload/resize/detach hook
        f.send(MotionEvent.ACTION_UP, 200f, 20)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), f.keys)
        f.keys.clear()
        f.send(MotionEvent.ACTION_DOWN)
        f.source = f.source.copy(owner = "another-layout")
        f.send(MotionEvent.ACTION_UP, 200f, 20)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), f.keys)
        f.keys.clear()
        f.send(MotionEvent.ACTION_DOWN)
        f.state = f.state.copy(context = StrokeActionContext(1, 3))
        f.send(MotionEvent.ACTION_UP, 1f, 20)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), f.keys)
        f.send(MotionEvent.ACTION_DOWN)
        f.send(MotionEvent.ACTION_MOVE, 200f, 20)
        f.state = f.state.copy(context = StrokeActionContext(1, 4))
        f.send(MotionEvent.ACTION_UP, 300f, 40)
        assertTrue(f.strokes.isEmpty())
    }

    @Test fun multiPointerBeforeCapturePassesThroughButAfterCaptureCancels() = fixture { f ->
        val pointerDown = MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        f.send(MotionEvent.ACTION_DOWN)
        f.send(pointerDown, time = 5, fingers = 2)
        f.send(MotionEvent.ACTION_UP, time = 20)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_UP), f.keys)
        f.keys.clear()
        f.send(MotionEvent.ACTION_DOWN)
        f.send(MotionEvent.ACTION_MOVE, 200f, 20)
        f.send(pointerDown, 210f, 25, fingers = 2)
        f.send(MotionEvent.ACTION_UP, 300f, 40)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), f.keys)
        assertTrue(f.strokes.isEmpty())
    }

    @Test fun flaggedUpAndNonLetterOrDisabledInputNeverDispatchStrokes() = fixture { f ->
        f.send(MotionEvent.ACTION_DOWN)
        f.send(MotionEvent.ACTION_UP, 200f, 20, flags = MotionEvent.FLAG_CANCELED)
        assertEquals(MotionEvent.ACTION_CANCEL, f.keys.last())
        f.key.strokeStartEnabled = false // space/backspace are excluded at binding time
        f.send(MotionEvent.ACTION_DOWN)
        f.send(MotionEvent.ACTION_UP, 200f, 20)
        assertEquals(MotionEvent.ACTION_UP, f.keys.last())
        f.key.strokeStartEnabled = true
        f.enabled = false
        f.send(MotionEvent.ACTION_DOWN)
        f.send(MotionEvent.ACTION_UP, 200f, 20)
        assertTrue(f.strokes.isEmpty())
    }
}
