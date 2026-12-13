/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.prefs

import android.content.SharedPreferences
import androidx.core.content.edit
import org.fcitx.fcitx5.android.input.keyboard.StrokeGestureSensitivity
import org.fcitx.fcitx5.android.input.keyboard.StrokeGestureSensitivityLevel
import org.fcitx.fcitx5.android.utils.DeviceUtil
import timber.log.Timber

object AppPrefsMigration {

    private const val MIGRATION_VERSION_KEY = "app_prefs_migration_version"
    private const val KEYPRESS_WORKAROUND_MIGRATION_VERSION = 2
    private const val STROKE_SENSITIVITY_MIGRATION_VERSION = 3
    private const val STROKE_SENSITIVITY_KEY = "stroke_gesture_sensitivity"

    fun apply(sharedPreferences: SharedPreferences) {
        val version = sharedPreferences.getInt(MIGRATION_VERSION_KEY, 0)
        val sensitivity = sensitivityToRepair(sharedPreferences)
        if (version >= STROKE_SENSITIVITY_MIGRATION_VERSION && sensitivity == null) return

        sharedPreferences.edit(commit = true) {
            if (version < KEYPRESS_WORKAROUND_MIGRATION_VERSION) {
                val enabled = DeviceUtil.isVivoOriginOS || DeviceUtil.isMIUI
                putBoolean("vivo_keypress_workaround", enabled)
            }
            if (sensitivity != null) putString(STROKE_SENSITIVITY_KEY, sensitivity.name)
            if (version < STROKE_SENSITIVITY_MIGRATION_VERSION) {
                putInt(MIGRATION_VERSION_KEY, STROKE_SENSITIVITY_MIGRATION_VERSION)
            }
        }
        if (sensitivity != null) Timber.i("Migrated stroke gesture sensitivity to ${sensitivity.name}")
    }

    // A slider build or a restored backup can write the old type after migration has run.
    private fun sensitivityToRepair(prefs: SharedPreferences): StrokeGestureSensitivityLevel? {
        val name = try {
            prefs.getString(STROKE_SENSITIVITY_KEY, null) ?: return null
        } catch (_: ClassCastException) {
            val value = prefs.all[STROKE_SENSITIVITY_KEY]
            return if (value is Int) StrokeGestureSensitivity.fromLegacyValue(value)
            else StrokeGestureSensitivity.DEFAULT_VALUE
        }
        return if (StrokeGestureSensitivityLevel.entries.any { it.name == name }) null
        else StrokeGestureSensitivity.DEFAULT_VALUE
    }
}
