/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input

import android.text.InputType
import android.view.inputmethod.EditorInfo
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.core.CapabilityFlags
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class TypingEffectEditorTest {
    @Test fun passwordPinAndPrivateEditorsCannotRenderTypingEffects() {
        val service = Robolectric.buildService(FcitxInputMethodService::class.java).get()
        ReflectionHelpers.setField(service, "mDecorViewVisible", true)

        fun startEditor(type: Int, options: Int = 0) {
            val info = EditorInfo().apply {
                inputType = type
                imeOptions = options
            }
            service.editorSession.start(EditorSessionTracker.Editor("fixture", 1, type, options), false)
            ReflectionHelpers.setField(service, "capabilityFlags", CapabilityFlags.fromEditorInfo(info).flags.toLong())
        }

        startEditor(InputType.TYPE_CLASS_TEXT)
        assertTrue(service.canShowTypingEffects())
        startEditor(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        assertFalse(service.canShowTypingEffects())
        startEditor(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        assertFalse(service.canShowTypingEffects())
        startEditor(InputType.TYPE_CLASS_TEXT, EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
        assertFalse(service.canShowTypingEffects())

        startEditor(InputType.TYPE_CLASS_TEXT)
        service.editorSession.end()
        assertFalse(service.canShowTypingEffects())
    }
}
