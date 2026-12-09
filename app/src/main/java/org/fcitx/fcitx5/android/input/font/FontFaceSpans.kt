/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.font

import android.graphics.Paint
import android.graphics.Typeface
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.TextWatcher
import android.text.style.MetricAffectingSpan
import android.widget.TextView
import java.util.WeakHashMap

/** A reusable span that only replaces metrics, preserving color/action/other spans. */
class FontFaceSpan(val typeface: Typeface) : MetricAffectingSpan() {
    override fun updateDrawState(paint: TextPaint) {
        paint.typeface = typeface
    }

    override fun updateMeasureState(paint: TextPaint) {
        paint.typeface = typeface
    }
}

/** Applies the configured ordered font faces at code-point boundaries. */
object FontFaceSpans {
    private data class Binding(
        var role: FontRole,
        var style: Int,
        var applying: Boolean = false,
    )

    private val bindings = WeakHashMap<TextView, Binding>()
    private val glyphPaints = LinkedHashMap<Typeface, Paint>(16)

    fun bind(textView: TextView, role: FontRole, style: Int) {
        val binding = bindings[textView]
        if (binding == null) {
            val created = Binding(role, style)
            bindings[textView] = created
            textView.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    val current = bindings[textView] ?: return
                    val source = s ?: return
                    if (!current.applying) {
                        current.applying = true
                        try {
                            val rendered = render(source, current.style)
                            if (rendered !== source) {
                                source.getSpans(0, source.length, FontFaceSpan::class.java).forEach(source::removeSpan)
                                if (rendered is Spanned) rendered.getSpans(0, rendered.length, FontFaceSpan::class.java).forEach {
                                    source.setSpan(it, rendered.getSpanStart(it), rendered.getSpanEnd(it), rendered.getSpanFlags(it))
                                }
                                (textView as? org.fcitx.fcitx5.android.input.AutoScaleTextView)?.invalidateTextMetrics()
                            }
                        } finally { current.applying = false }
                    }
                }
            })
        } else {
            binding.role = role
            binding.style = style
        }
        apply(textView, textView.text ?: return, role, style)
    }

    fun apply(textView: TextView, role: FontRole, style: Int = Typeface.NORMAL, data: FontSets.Snapshot = FontSets.snapshot) {
        bind(textView, role, style)
        val current = bindings[textView] ?: return
        if (!current.applying) apply(textView, textView.text ?: return, role, style, data)
    }

    fun render(source: CharSequence, style: Int, data: FontSets.Snapshot = FontSets.snapshot): CharSequence {
        val boundActive = data === FontSets.snapshot && FontSets.activeBoundTypeface() != null
        val existing = source is Spanned && source.getSpans(0, source.length, FontFaceSpan::class.java).isNotEmpty()
        if ((boundActive || !data.config.facesEnabled || data.faces.isEmpty()) && !existing) return source
        val builder = SpannableStringBuilder(source)
        builder.getSpans(0, builder.length, FontFaceSpan::class.java).forEach(builder::removeSpan)
        if (boundActive || !data.config.facesEnabled || data.faces.isEmpty()) return builder
        fun resolve(codePoint: Int): FontSets.ResolvedFace? {
            // Private-use characters retain the input method's root font spans.
            if (codePoint in 0xE000..0xF8FF || codePoint in 0xF0000..0xFFFFD || codePoint in 0x100000..0x10FFFD) return null
            return data.faces.firstOrNull { it.face.matches(codePoint) && hasGlyph(it.typeface, codePoint) }
        }
        var changed = false
        var index = 0
        while (index < builder.length) {
            val first = Character.codePointAt(builder, index)
            val firstEnd = clusterEnd(builder, index)
            val resolved = resolve(first)
            if (resolved == null) {
                index = firstEnd
                continue
            }
            var end = firstEnd
            while (end < builder.length) {
                val next = Character.codePointAt(builder, end)
                val same = resolve(next) === resolved
                if (!same) break
                end = clusterEnd(builder, end)
            }
            val styled = if (style == Typeface.NORMAL) resolved.typeface
                else Typeface.create(resolved.typeface, style)
            builder.setSpan(
                FontFaceSpan(styled),
                index,
                end,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            changed = true
            index = end
        }
        return if (changed || existing) builder else source
    }

    private fun apply(
        textView: TextView,
        source: CharSequence,
        role: FontRole,
        style: Int,
        data: FontSets.Snapshot = FontSets.snapshot,
    ) {
        val binding = bindings[textView] ?: return
        if (binding.applying) return
        binding.applying = true
        try {
            val current = textView.text ?: return
            val hadOwnSpan = current is Spanned &&
                current.getSpans(0, current.length, FontFaceSpan::class.java).isNotEmpty()
            val rendered = render(current, style, data)
            if (hadOwnSpan || rendered !== current) {
                textView.setText(rendered, TextView.BufferType.SPANNABLE)
            }
        } finally {
            binding.applying = false
        }
    }

    private fun hasGlyph(typeface: Typeface, codePoint: Int): Boolean {
        if (glyphPaints.size >= 64 && typeface !in glyphPaints) glyphPaints.clear()
        val paint = glyphPaints.getOrPut(typeface) { Paint(Paint.ANTI_ALIAS_FLAG).apply { this.typeface = typeface } }
        return paint.hasGlyph(String(Character.toChars(codePoint)))
    }

    private fun clusterEnd(text: CharSequence, start: Int): Int {
        val first = Character.codePointAt(text, start)
        var end = start + Character.charCount(first)
        if (first in 0x1F1E6..0x1F1FF && end < text.length &&
            Character.codePointAt(text, end) in 0x1F1E6..0x1F1FF) end += 2
        while (end < text.length) {
            val cp = Character.codePointAt(text, end)
            val kind = Character.getType(cp)
            when {
                cp == 0x200D && end + 1 < text.length -> {
                    end++
                    end += Character.charCount(Character.codePointAt(text, end))
                }
                kind == Character.NON_SPACING_MARK.toInt() || kind == Character.COMBINING_SPACING_MARK.toInt() ||
                    kind == Character.ENCLOSING_MARK.toInt() || cp in 0xFE00..0xFE0F ||
                    cp in 0xE0100..0xE01EF || cp in 0x1F3FB..0x1F3FF || cp in 0xE0020..0xE007F ->
                    end += Character.charCount(cp)
                else -> break
            }
        }
        return end
    }
}
