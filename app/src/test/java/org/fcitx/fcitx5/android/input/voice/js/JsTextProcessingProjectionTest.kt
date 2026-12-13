/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import android.text.Spanned
import android.text.style.UnderlineSpan
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.InputConnectionWrapper
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.cancel
import org.junit.After
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.core.FormattedText
import org.fcitx.fcitx5.android.core.TextFormatFlag
import org.fcitx.fcitx5.android.input.FcitxInputMethodService
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class JsTextProcessingProjectionTest {
    private val services = mutableListOf<FcitxInputMethodService>()
    private fun service() = Robolectric.buildService(FcitxInputMethodService::class.java).get().also(services::add)
    @After fun closeServices() { services.forEach { it.lifecycleScope.cancel() } }
    private fun formatted(value: String) = FormattedText(arrayOf(value), intArrayOf(TextFormatFlag.Underline.flag), value.length)

    @Test fun previewReplacesOneComposingRegionAndConfirmationDoesNotDuplicateIt() {
        val service = service()
        val ic = BaseInputConnection(View(service), true)
        ReflectionHelpers.setField(service, "mStartedInputConnection", ic)
        assertTrue(service.renderTextProcessing(formatted("原文"), 0))
        assertEquals("原文", ic.editable.toString())
        val span = ic.editable as Spanned
        assertTrue(span.getSpans(0, span.length, UnderlineSpan::class.java).isNotEmpty())
        assertTrue(service.renderTextProcessing(formatted("result"), 0))
        assertEquals("result", ic.editable.toString())
        assertTrue(service.finishTextProcessing(ic, "result", 0))
        assertEquals("result", ic.editable.toString())
        assertEquals(-1, BaseInputConnection.getComposingSpanStart(requireNotNull(ic.editable)))
    }

    @Test fun keepingOriginalReplacesAnEditedPreviewExactlyOnce() {
        val service = service()
        val ic = BaseInputConnection(View(service), true)
        ReflectionHelpers.setField(service, "mStartedInputConnection", ic)
        service.renderTextProcessing(formatted("edited result"), 0)
        assertTrue(service.finishTextProcessing(ic, "完整原文😀", 0))
        assertEquals("完整原文😀", ic.editable.toString())
    }

    @Test fun hidingReleasesComposingButKeepsCurrentText() {
        val service = service()
        val ic = BaseInputConnection(View(service), true)
        ReflectionHelpers.setField(service, "mStartedInputConnection", ic)
        service.renderTextProcessing(formatted("preview"), 0)
        service.releaseTextProcessing()
        assertEquals("preview", ic.editable.toString())
        assertEquals(-1, BaseInputConnection.getComposingSpanStart(requireNotNull(ic.editable)))
    }

    @Test fun anOldConnectionCannotReceiveAResultAfterEditorReplacement() {
        val service = service()
        val old = BaseInputConnection(View(service), true)
        val replacement = BaseInputConnection(View(service), true)
        ReflectionHelpers.setField(service, "mStartedInputConnection", old)
        service.renderTextProcessing(formatted("原文"), 0)
        ReflectionHelpers.setField(service, "mStartedInputConnection", replacement)
        assertFalse(service.finishTextProcessing(old, "late result", 0))
        assertEquals("原文", old.editable.toString())
        assertEquals("", replacement.editable.toString())
    }

    @Test fun aRejectedComposingRequestIsReportedWithoutACommitFallback() {
        val service = service()
        val underlying = BaseInputConnection(View(service), true)
        var commits = 0
        val rejecting = object : InputConnectionWrapper(underlying, false) {
            override fun setComposingText(text: CharSequence, newCursorPosition: Int) = false
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean { commits++; return true }
        }
        ReflectionHelpers.setField(service, "mStartedInputConnection", rejecting)
        assertFalse(service.renderTextProcessing(formatted("source"), 0))
        service.abandonTextProcessingProjection()
        assertEquals(0, commits)
        assertEquals("", underlying.editable.toString())
    }
}
