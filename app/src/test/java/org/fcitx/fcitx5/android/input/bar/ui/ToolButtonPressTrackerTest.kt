/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.bar.ui

import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class ToolButtonPressTrackerTest {
    @Test fun onlyPressedOrReleasedButtonsAreClearedOnce() {
        val tracker = ToolButton.PressTracker()
        val cleared = mutableListOf<Int>()
        val buttons = List(4) { index ->
            ToolButton(RuntimeEnvironment.getApplication()).also { button ->
                tracker.watch(button)
                button.onCancelGesturesListener = { cleared.add(index) }
            }
        }
        tracker.clear()
        assertEquals(emptyList<Int>(), cleared)
        buttons[1].isPressed = true
        buttons[1].isPressed = false
        buttons[1].isPressed = true
        buttons[2].isPressed = true
        buttons[2].isPressed = false
        tracker.clear()
        tracker.clear()
        assertEquals(listOf(1, 2), cleared.sorted())
        assertFalse(buttons[1].isPressed)
    }
}
