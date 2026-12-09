/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input

/** Display-only glyphs; never use these characters as Rime input or committed text. */
internal fun strokeSequenceGlyphs(sequence: String): String = buildString(sequence.length) {
    sequence.forEach { code ->
        append(when (code) {
            'h' -> '㇐'
            's' -> '㇑'
            'p' -> '㇓'
            'n' -> '㇔'
            'z' -> '㇖'
            else -> code
        })
    }
}
