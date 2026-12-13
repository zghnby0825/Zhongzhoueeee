/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.keyboard

import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceEnum

/** Named distance presets: larger distances require a more deliberate stroke. */
enum class StrokeGestureSensitivityLevel(
    override val stringRes: Int,
    val distanceDp: Int
) : ManagedPreferenceEnum {
    LOW(R.string.stroke_gesture_sensitivity_low, 75),
    MEDIUM(R.string.stroke_gesture_sensitivity_medium, 50),
    HIGH(R.string.stroke_gesture_sensitivity_high, 25)
}

/** Stroke takeover distances have the platform touch slop as their lower bound. */
internal object StrokeGestureSensitivity {
    val DEFAULT_VALUE = StrokeGestureSensitivityLevel.MEDIUM

    fun thresholdPx(level: StrokeGestureSensitivityLevel, density: Float, touchSlopPx: Float): Float {
        val safeDensity = density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val safeSlop = touchSlopPx.takeIf { it.isFinite() && it >= 0f } ?: 0f
        return maxOf(level.distanceDp * safeDensity, safeSlop)
    }

    /** Map persisted 0–100 values from the former continuous slider to the nearest named tier. */
    fun fromLegacyValue(value: Int): StrokeGestureSensitivityLevel = when (value.coerceIn(0, 100)) {
        in 0..33 -> StrokeGestureSensitivityLevel.LOW
        in 34..66 -> StrokeGestureSensitivityLevel.MEDIUM
        else -> StrokeGestureSensitivityLevel.HIGH
    }
}
