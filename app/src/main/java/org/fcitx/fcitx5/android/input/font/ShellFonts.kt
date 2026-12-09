/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.font

import android.content.Context
import android.graphics.Typeface
import android.util.TypedValue
import android.widget.TextView

/** Applies the selected font role while retaining Goose's existing font-size provider. */
object ShellFonts {
    fun typeface(context: Context, style: Int = Typeface.NORMAL): Typeface =
        FontProviders.resolveTypeface("font", Typeface.create(Typeface.DEFAULT, style))

    fun apply(
        textView: TextView,
        baseSize: Float,
        unit: Int = TypedValue.COMPLEX_UNIT_SP,
        style: Int = Typeface.NORMAL,
        role: FontRole = FontRole.Base,
    ) {
        FontSets.initialize(textView.context.applicationContext)
        val fallback = typeface(textView.context, style)
        textView.setTypeface(FontProviders.resolveTypeface(role.key, fallback), style)
        textView.setTextSize(unit, FontProviders.getFontSize(role.key, baseSize))
        FontFaceSpans.bind(textView, role, style)
        (textView as? org.fcitx.fcitx5.android.input.AutoScaleTextView)?.invalidateTextMetrics()
    }

    fun applyStyle(textView: TextView, style: Int, role: FontRole = FontRole.Base) {
        val fallback = typeface(textView.context, style)
        textView.setTypeface(FontProviders.resolveTypeface(role.key, fallback), style)
        FontFaceSpans.bind(textView, role, style)
    }
}
