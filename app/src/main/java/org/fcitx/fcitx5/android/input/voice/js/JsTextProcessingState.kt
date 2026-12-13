/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

/** Editor-independent state. All offsets and limits use UTF-16, as Android and inputModes do. */
internal class JsTextProcessingState {
    enum class Phase { Idle, Capturing, Processing, Preview }
    data class Request(val revision: Long, val text: String)

    var phase = Phase.Idle
        private set
    var source = ""
        private set
    var result = ""
        private set
    var revision = 0L
        private set
    var selectionStart = 0
        private set
    var selectionEnd = 0
        private set
    private var limit = 8192
    private var request: Request? = null
    val text: String get() = if (phase == Phase.Preview) result else source

    fun start(inputLimit: Int) {
        clear()
        limit = inputLimit.coerceIn(1, 8192)
        phase = Phase.Capturing
    }

    fun select(start: Int, end: Int): Boolean {
        if (start !in 0..text.length || end !in 0..text.length) return false
        fun boundary(offset: Int) = offset == 0 || offset == text.length ||
            !Character.isHighSurrogate(text[offset - 1]) || !Character.isLowSurrogate(text[offset])
        if (!boundary(start) || !boundary(end)) return false
        selectionStart = minOf(start, end)
        selectionEnd = maxOf(start, end)
        return true
    }

    /** Returns the complete overflowing source; callers must insert it once, without clipping. */
    fun insert(value: String): String? {
        check(phase == Phase.Capturing || phase == Phase.Preview)
        val updated = text.replaceRange(selectionStart, selectionEnd, value)
        val cursor = selectionStart + value.length
        revision++
        if (phase == Phase.Capturing && updated.length > limit) return updated
        if (phase == Phase.Preview) result = updated else source = updated
        selectionStart = cursor
        selectionEnd = cursor
        return null
    }

    fun backspace() {
        check(phase == Phase.Capturing || phase == Phase.Preview)
        if (selectionStart == selectionEnd && selectionStart > 0) {
            selectionStart = Character.offsetByCodePoints(text, selectionStart, -1)
        }
        insert("")
    }

    fun process(): Request? {
        if (phase != Phase.Capturing || source.isEmpty()) return null
        phase = Phase.Processing
        return Request(++revision, source).also { request = it }
    }

    fun complete(expected: Request, value: String): Boolean {
        if (phase != Phase.Processing || request != expected || expected.revision != revision) return false
        if (value.isEmpty() || value.length > 8192) { resume(); return false }
        result = value
        phase = Phase.Preview
        request = null
        selectionStart = value.length
        selectionEnd = value.length
        revision++
        return true
    }

    fun resume() {
        if (phase != Phase.Processing) return
        phase = Phase.Capturing
        request = null
        selectionStart = source.length
        selectionEnd = source.length
        revision++
    }

    fun clear() {
        phase = Phase.Idle
        source = ""
        result = ""
        request = null
        selectionStart = 0
        selectionEnd = 0
        revision++
    }
}
