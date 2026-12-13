/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import org.junit.Assert.*
import org.junit.Test

class JsTextProcessingStateTest {
    @Test fun cancellationAndLateResultNeverReplaceNewerSource() {
        val state = JsTextProcessingState()
        state.start(8192)
        state.insert("原文")
        val cancelled = requireNotNull(state.process())
        state.resume()
        state.insert("继续")
        assertFalse(state.complete(cancelled, "late result"))
        assertEquals("原文继续", state.text)
        val current = requireNotNull(state.process())
        assertFalse(state.complete(cancelled, "older request"))
        assertTrue(state.complete(current, "new result"))
        assertEquals("new result", state.text)
        assertEquals("原文继续", state.source)
    }

    @Test fun previewEditsAreIndependentOfOriginalForKeepOriginal() {
        val state = JsTextProcessingState()
        state.start(8192)
        state.insert("原文")
        assertTrue(state.complete(requireNotNull(state.process()), "hello😀"))
        state.backspace()
        assertEquals("hello", state.text)
        state.select(1, 4)
        state.backspace()
        assertEquals("ho", state.text)
        assertEquals("原文", state.source)
    }

    @Test fun overflowReturnsTheEntireInsertionIncludingSurrogatePairs() {
        val state = JsTextProcessingState()
        state.start(4)
        state.insert("甲😀")
        assertEquals("甲😀乙丙", state.insert("乙丙"))
        assertEquals("甲😀", state.source)
        assertEquals(5, "甲😀乙丙".length)
    }

    @Test fun overflowInMiddleDoesNotLoseTheSuffixOrSelectedTextRules() {
        val state = JsTextProcessingState()
        state.start(4)
        state.insert("abcd")
        state.select(1, 2)
        assertEquals("aXYZcd", state.insert("XYZ"))
        assertEquals("abcd", state.source)
    }

    @Test fun newlineAndBackspaceAreSourceEditsWithoutHostSendAction() {
        val state = JsTextProcessingState()
        state.start(8192)
        state.insert("甲")
        state.insert(NEWLINE)
        state.insert("😀")
        assertEquals("甲" + NEWLINE + "😀", state.source)
        state.backspace()
        assertEquals("甲" + NEWLINE, state.source)
        state.backspace()
        assertEquals("甲", state.source)
    }

    @Test fun emptyAndOversizedResultsReturnToEditableSource() {
        for (invalid in listOf("", "x".repeat(8193))) {
            val state = JsTextProcessingState()
            state.start(8192)
            state.insert("原文")
            assertFalse(state.complete(requireNotNull(state.process()), invalid))
            assertEquals(JsTextProcessingState.Phase.Capturing, state.phase)
            assertEquals("原文", state.text)
            state.insert("补充")
            assertEquals("原文补充", state.text)
        }
    }

    @Test fun endingOrReplacingSessionRevokesOutstandingRequest() {
        val state = JsTextProcessingState()
        state.start(8192)
        state.insert("旧")
        val old = requireNotNull(state.process())
        state.clear()
        assertFalse(state.complete(old, "late"))
        state.start(8192)
        state.insert("新")
        assertFalse(state.complete(old, "late"))
        assertEquals("新", state.text)
    }

    @Test fun selectionOutsideSourceCannotChangeTheControlledRegion() {
        val state = JsTextProcessingState()
        state.start(8192)
        state.insert("source")
        assertFalse(state.select(-1, 1))
        assertFalse(state.select(0, 7))
        state.insert("!")
        assertEquals("source!", state.text)
    }

    @Test fun aCursorOrSelectionCannotSplitASurrogatePair() {
        val state = JsTextProcessingState()
        state.start(8192)
        state.insert("A😀B")
        assertFalse(state.select(2, 2))
        assertFalse(state.select(1, 2))
        assertTrue(state.select(1, 3))
        state.backspace()
        assertEquals("AB", state.source)
    }

    companion object { private val NEWLINE = 10.toChar().toString() }
}
