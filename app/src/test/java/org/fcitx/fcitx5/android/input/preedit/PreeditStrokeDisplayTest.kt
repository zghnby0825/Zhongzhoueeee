/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.preedit

import android.graphics.Typeface
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.CharacterStyle
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.descendants
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.core.FcitxEvent
import org.fcitx.fcitx5.android.core.FormattedText
import org.fcitx.fcitx5.android.core.StrokeFilterState
import org.fcitx.fcitx5.android.core.TextFormatFlag
import org.fcitx.fcitx5.android.data.theme.ThemePreset
import org.fcitx.fcitx5.android.input.font.FontProviderApi
import org.fcitx.fcitx5.android.input.font.FontProviders
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Exercise the shared ordinary/floating renderer, not a copy of its string-building logic. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class PreeditStrokeDisplayTest {
    @Test fun allFiveStrokesKeepTheirOrderAndRepetitions() = fixture { f ->
        f.ui.update(panel(stroke = StrokeFilterState(sequence = "hspnzzshh", available = true)))

        // Only the boundary between the original encoding and the glyph sequence gets a space.
        f.assertDisplay("ni ㇐㇑㇓㇔㇖㇖㇑㇐㇐")
        assertNoCursor(f.up)
    }

    @Test fun unknownSequenceCharactersRemainUnchanged() = fixture { f ->
        f.ui.update(panel(stroke = StrokeFilterState(sequence = "h?Xz", available = true)))

        f.assertDisplay("ni ㇐?X㇖")
    }

    @Test fun consecutiveAppendUndoAndClearReplaceTheSuffix() = fixture { f ->
        val input = panel(stroke = StrokeFilterState(available = true))
        val frames = listOf(
            "" to "ni",
            "h" to "ni ㇐",
            "hs" to "ni ㇐㇑",
            "hsp" to "ni ㇐㇑㇓",
            "hs" to "ni ㇐㇑",
            "h" to "ni ㇐",
            "" to "ni",
            "nz" to "ni ㇔㇖",
            "" to "ni",
        )
        for ((sequence, expected) in frames) {
            f.ui.update(input.copy(stroke = input.stroke.copy(sequence = sequence)))
            f.assertDisplay(expected)
        }
    }

    @Test fun changingOnlyStrokeWithTheSameLengthRefreshesUnchangedEncoding() = fixture { f ->
        val input = panel(stroke = StrokeFilterState(sequence = "h", available = true))
        f.ui.update(input)
        f.assertDisplay("ni ㇐")

        val changed = input.copy(stroke = input.stroke.copy(sequence = "n"))
        assertSame(input.preedit, changed.preedit)
        assertSame(input.auxUp, changed.auxUp)
        assertSame(input.auxDown, changed.auxDown)
        f.ui.update(changed)
        f.assertDisplay("ni ㇔")
        f.ui.update(changed)
        f.assertDisplay("ni ㇔")
    }

    @Test fun unavailableAndDefaultStatesDoNotLeaveStaleStrokeText() = fixture { f ->
        val input = panel(
            auxDown = plain("说明"),
            stroke = StrokeFilterState(sequence = "hs", available = true),
        )
        for (inactive in listOf(
            StrokeFilterState(sequence = "hs", available = false),
            StrokeFilterState(),
        )) {
            f.ui.update(input)
            f.assertDisplay("ni ㇐㇑", "说明")
            f.ui.update(input.copy(stroke = inactive))
            f.assertDisplay("ni", "说明")
        }
        f.ui.update(FcitxEvent.InputPanelEvent.Data())
        f.assertDisplay("")
    }

    @Test fun strokesAloneAreVisibleWithoutLocalPreeditAndDisappearWhenInactive() = fixture { f ->
        // Client-side preedit leaves the local panel empty. Both empty cursor conventions
        // must render strokes without a leading separator or a synthetic cursor.
        for (emptyPreedit in listOf(FormattedText.Empty, plain("", cursor = 0))) {
            val input = panel(
                preedit = emptyPreedit,
                stroke = StrokeFilterState(sequence = "pn", available = true),
            )
            for (inactive in listOf(
                StrokeFilterState(available = true),
                StrokeFilterState(sequence = "pn", available = false),
                StrokeFilterState(),
            )) {
                f.ui.update(input)
                f.assertDisplay("㇓㇔")
                assertNoCursor(f.up)
                f.ui.update(input.copy(stroke = inactive))
                f.assertDisplay("")
            }
        }
    }

    @Test fun auxiliaryLinesAndSharedInputDataRemainUnmodified() = fixture { f ->
        val input = panel(
            preedit = FormattedText(arrayOf("ni"), intArrayOf(TextFormatFlag.Underline.flag), 2),
            auxUp = plain("提示:"),
            auxDown = plain("候选说明"),
            stroke = StrokeFilterState(sequence = "hs", available = true),
        )
        // Copy the mutable arrays as well: a shallow data-class copy would miss mutations.
        val original = input.copy(
            preedit = snapshot(input.preedit),
            auxUp = snapshot(input.auxUp),
            auxDown = snapshot(input.auxDown),
            tabs = input.tabs.copyOf(),
            auxBarActions = input.auxBarActions.copyOf(),
        )
        val clientPreedit = FcitxEvent.ClientPreeditEvent(input.preedit)

        f.ui.update(input)
        f.assertDisplay("提示:ni ㇐㇑", "候选说明")
        assertEquals(original, input)
        assertSame(input.preedit, clientPreedit.data)
        assertEquals(original.preedit, clientPreedit.data)

        f.ui.update(input.copy(stroke = StrokeFilterState()))
        f.assertDisplay("提示:ni", "候选说明")
        assertEquals(original, input)
        assertEquals(original.preedit, clientPreedit.data)
    }

    @Test fun middleCursorStaysInTheOriginalEncodingAfterAuxiliaryPrefix() = fixture { f ->
        val input = panel(
            preedit = plain("nihao", cursor = 2),
            auxUp = plain("拼音:"),
            stroke = StrokeFilterState(sequence = "hs", available = true),
        )
        f.ui.update(input)

        f.assertDisplay("拼音:ni|hao ㇐㇑")
        assertCursor(f.up, 5)
        f.ui.update(input.copy(stroke = input.stroke.copy(sequence = "hsp")))
        f.assertDisplay("拼音:ni|hao ㇐㇑㇓")
        assertCursor(f.up, 5)
    }

    @Test fun endCursorDoesNotMoveIntoTheAppendedStrokeSuffix() = fixture { f ->
        val input = panel(
            preedit = plain("ni", cursor = 2),
            stroke = StrokeFilterState(sequence = "hs", available = true),
        )
        f.ui.update(input)
        f.assertDisplay("ni ㇐㇑")
        // Existing rendering omits the cursor at the end of the original preedit.
        assertNoCursor(f.up)

        f.ui.update(input.copy(auxUp = plain("拼音:")))
        f.assertDisplay("拼音:ni ㇐㇑")
        assertNoCursor(f.up)
    }

    @Test fun supplementaryCharactersKeepUtf16CursorOffsetsAndSurrogatePairs() = fixture { f ->
        val input = panel(
            preedit = plain("𠀀a", cursor = 2),
            auxUp = plain("🙂:"),
            stroke = StrokeFilterState(sequence = "z", available = true),
        )
        f.ui.update(input)

        f.assertDisplay("🙂:𠀀|a ㇖")
        assertCursor(f.up, 5)
        f.ui.update(input.copy(preedit = input.preedit.copy(cursor = 3)))
        f.assertDisplay("🙂:𠀀a ㇖")
        assertNoCursor(f.up)
    }

    @Test fun originalFormattingSpansSurviveWithoutBleedingIntoStrokeSuffix() = fixture { f ->
        val input = panel(
            preedit = FormattedText(
                arrayOf("ni", "hao"),
                intArrayOf(
                    TextFormatFlag.Underline.flag or TextFormatFlag.Bold.flag,
                    TextFormatFlag.HighLight.flag or TextFormatFlag.Italic.flag,
                ),
                5,
            ),
            auxUp = FormattedText(arrayOf("提示:"), intArrayOf(TextFormatFlag.Strike.flag), -1),
            auxDown = FormattedText(arrayOf("说明"), intArrayOf(TextFormatFlag.Underline.flag), -1),
            stroke = StrokeFilterState(sequence = "hs", available = true),
        )
        f.ui.update(input)
        f.assertDisplay("提示:nihao ㇐㇑", "说明")

        val up = f.up.text as Spanned
        assertSpanRange(up, up.getSpans(0, up.length, StrikethroughSpan::class.java).single(), 0, 3)
        assertSpanRange(up, up.getSpans(0, up.length, UnderlineSpan::class.java).single(), 3, 5)
        val styles = up.getSpans(0, up.length, StyleSpan::class.java)
        assertEquals(2, styles.size)
        assertSpanRange(up, styles.single { it.style == Typeface.BOLD }, 3, 5)
        assertSpanRange(up, styles.single { it.style == Typeface.ITALIC }, 5, 8)
        val highlight = up.getSpans(0, up.length, BackgroundColorSpan::class.java).single()
        assertSpanRange(up, highlight, 5, 8)
        assertEquals(ThemePreset.PixelLight.genericActiveBackgroundColor, highlight.backgroundColor)
        assertEquals(0, up.getSpans(8, up.length, CharacterStyle::class.java).size)
        assertNoCursor(f.up)

        val down = f.down.text as Spanned
        assertSpanRange(down, down.getSpans(0, down.length, UnderlineSpan::class.java).single(), 0, 2)
    }

    @Test fun truncatedScanWarningUsesAuxiliaryTextWithoutAddingFilterControls() = fixture { f ->
        val input = panel(
            auxDown = plain("说明"),
            stroke = StrokeFilterState(sequence = "h", available = true, truncated = true),
        )
        f.ui.update(input)
        f.assertDisplay("ni ㇐", "说明 结果不全")
        assertEquals("说明 候选扫描已到上限或未完整读取，结果可能不全", f.down.contentDescription)
        assertEquals("说明", input.auxDown.toString())
        f.ui.update(input.copy(stroke = input.stroke.copy(truncated = false)))
        f.assertDisplay("ni ㇐", "说明")
        assertEquals(null, f.down.contentDescription)
        f.ui.update(input.copy(auxDown = FormattedText.Empty))
        f.assertDisplay("ni ㇐", "结果不全")
        f.ui.update(FcitxEvent.InputPanelEvent.Data())
        f.assertDisplay("")
        assertEquals(null, f.down.contentDescription)
    }

    private class Fixture(val ui: PreeditUi) {
        // Discover the real upper/lower TextViews through the public root, without reflection
        // or assumptions about the intermediate decoration wrappers.
        private val textViews = (ui.root as ViewGroup).descendants.filterIsInstance<TextView>().toList()

        init {
            assertEquals("PreeditUi must expose its two text rows", 2, textViews.size)
        }

        val up: TextView = textViews[0]
        val down: TextView = textViews[1]

        fun assertDisplay(upText: String, downText: String = "") {
            assertEquals("Upper encoding row", upText, up.text.toString())
            assertEquals("Lower auxiliary row", downText, down.text.toString())
            assertEquals(if (upText.isNotEmpty()) View.VISIBLE else View.GONE, up.visibility)
            assertEquals(if (downText.isNotEmpty()) View.VISIBLE else View.GONE, down.visibility)
            assertEquals("Shared renderer visibility", upText.isNotEmpty() || downText.isNotEmpty(), ui.visible)
        }
    }

    private fun fixture(block: (Fixture) -> Unit) {
        val context = RuntimeEnvironment.getApplication()
        val originalFonts = FontProviders.provider
        try {
            // Like CandidateRenderingStateTest, avoid asynchronous custom-font loading and
            // restore the global provider so this fixture cannot leak into other tests.
            FontProviders.provider = object : FontProviderApi {
                override fun clearCache() {}
                override val fontTypefaceMap = mutableMapOf<String, Typeface?>("preedit_font" to Typeface.DEFAULT)
                override val fontSizeMap = mutableMapOf("preedit_font" to 16f)
            }
            block(Fixture(PreeditUi(context, ThemePreset.PixelLight)))
        } finally {
            FontProviders.provider = originalFonts
        }
    }

    private fun panel(
        preedit: FormattedText = plain("ni"),
        auxUp: FormattedText = FormattedText.Empty,
        auxDown: FormattedText = FormattedText.Empty,
        stroke: StrokeFilterState = StrokeFilterState(),
    ) = FcitxEvent.InputPanelEvent.Data(
        preedit = preedit,
        auxUp = auxUp,
        auxDown = auxDown,
        tabs = emptyArray(),
        stroke = stroke,
    )

    private fun plain(text: String, cursor: Int = -1) =
        FormattedText(arrayOf(text), intArrayOf(TextFormatFlag.NoFlag.flag), cursor)

    private fun snapshot(text: FormattedText) =
        text.copy(strings = text.strings.copyOf(), flags = text.flags.copyOf())

    private fun assertNoCursor(view: TextView) {
        val text = view.text as? Spanned
        val count = text?.let { it.getSpans(0, it.length, PreeditUi.CursorSpan::class.java).size } ?: 0
        assertEquals("No synthetic cursor may enter the stroke suffix", 0, count)
    }

    private fun assertCursor(view: TextView, start: Int) {
        val text = view.text as Spanned
        val cursors = text.getSpans(0, text.length, PreeditUi.CursorSpan::class.java)
        assertEquals(1, cursors.size)
        assertSpanRange(text, cursors.single(), start, start + 1)
        assertEquals("|", text.subSequence(start, start + 1).toString())
    }

    private fun assertSpanRange(text: Spanned, span: Any, start: Int, end: Int) {
        assertEquals(start, text.getSpanStart(span))
        assertEquals(end, text.getSpanEnd(span))
        assertEquals(Spanned.SPAN_INCLUSIVE_EXCLUSIVE, text.getSpanFlags(span))
    }
}
