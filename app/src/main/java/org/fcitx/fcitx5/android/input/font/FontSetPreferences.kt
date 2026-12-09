/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.font

import android.content.Context

/** Preference for the user-selected global font set. Theme bindings remain higher priority. */
object FontSetPreferences {
    private const val PREFS_NAME = "font_sets"
    private const val KEY_ACTIVE_SET = "active_font_set"

    fun active(context: Context): String? =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE_SET, null)

    fun setActive(context: Context, name: String?) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ACTIVE_SET, name)
            .apply()
    }
}
