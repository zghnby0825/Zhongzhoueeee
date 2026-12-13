/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input

import android.text.InputType
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class RandomThemeSessionTest {
    @Test fun randomizesOncePerEditorIncludingConsecutiveUnidentifiedFields() {
        val service = Robolectric.buildService(FcitxInputMethodService::class.java).get()
        val enabled = ThemeManager.prefs.randomThemeOnShow
        val original = enabled.getValue()
        val editor = EditorSessionTracker.Editor("test.app", 0, InputType.TYPE_CLASS_TEXT, 0)
        fun show(restarting: Boolean): String {
            ReflectionHelpers.callInstanceMethod<Unit>(service, "maybeRandomizeThemeOnShow",
                ClassParameter.from(Boolean::class.javaPrimitiveType!!, restarting))
            return ThemeManager.activeThemeFamily().id
        }
        try {
            val initial = ThemeManager.activeThemeFamily().id
            service.editorSession.start(editor, false)
            enabled.setValue(false)
            assertEquals(initial, show(false))
            enabled.setValue(true)
            val first = show(false)
            assertNotEquals(initial, first)
            service.editorSession.start(editor, true)
            assertEquals(first, show(true))
            assertEquals(first, show(false))
            service.editorSession.end()
            service.editorSession.start(editor, false)
            assertNotEquals(first, show(false))
        } finally {
            enabled.setValue(original)
        }
    }
}
