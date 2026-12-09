/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.candidates

import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import androidx.test.platform.app.InstrumentationRegistry
import org.fcitx.fcitx5.android.input.AutoScaleTextView
import org.fcitx.fcitx5.android.input.font.FontFace
import org.fcitx.fcitx5.android.input.font.FontFaceSpan
import org.fcitx.fcitx5.android.input.font.FontFaceSpans
import org.fcitx.fcitx5.android.input.font.FontRange
import org.fcitx.fcitx5.android.input.font.FontSet
import org.fcitx.fcitx5.android.input.font.FontSets
import org.fcitx.fcitx5.android.input.font.SystemFamilies
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.ceil

class CandidateTypefaceTest {
    @Test fun rangeFontsKeepCombiningClustersAndExistingCandidateColors() {
        val face = FontFace(systemFamily = SystemFamilies.Serif.id, ranges = listOf(FontRange('A'.code, 1)))
        val snapshot = FontSets.Snapshot(
            config = FontSet(facesEnabled = true, faces = listOf(face)),
            faces = listOf(FontSets.ResolvedFace(face, Typeface.SERIF)),
        )
        val source = SpannableString("A\u0301 中\uE001")
        val commentColor = ForegroundColorSpan(android.graphics.Color.GREEN)
        source.setSpan(commentColor, 3, 4, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val rendered = FontFaceSpans.render(source, Typeface.NORMAL, snapshot) as Spanned
        assertEquals(source.toString(), rendered.toString())
        val spans = rendered.getSpans(0, rendered.length, FontFaceSpan::class.java)
        assertEquals(1, spans.size)
        assertEquals(0, rendered.getSpanStart(spans.single()))
        assertEquals(2, rendered.getSpanEnd(spans.single()))
        assertEquals(Typeface.SERIF, spans.single().typeface)
        assertEquals(3, rendered.getSpanStart(commentColor))
        assertEquals(4, rendered.getSpanEnd(commentColor))
    }

    @Test fun replacingTypefaceRemeasuresUnchangedText() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var failure: Throwable? = null
        instrumentation.runOnMainSync {
            try {
                val text = AutoScaleTextView(instrumentation.targetContext).apply {
                    setPadding(0, 0, 0, 0)
                    textSize = 32f
                    typeface = Typeface.MONOSPACE
                    text = "MMMMMMMM"
                }
                val widthSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                val heightSpec = View.MeasureSpec.makeMeasureSpec(80, View.MeasureSpec.EXACTLY)
                text.measure(widthSpec, heightSpec)
                val oldWidth = text.measuredWidth
                text.typeface = Typeface.SERIF
                text.measure(widthSpec, heightSpec)
                val expectedWidth = ceil(text.paint.measureText(text.text.toString())).toInt()
                assertNotEquals("The font fixture must change the natural width", oldWidth, expectedWidth)
                assertEquals("Unchanged text must use the new font's width", expectedWidth, text.measuredWidth)
            } catch (error: Throwable) { failure = error }
        }
        failure?.let { throw it }
    }
}
