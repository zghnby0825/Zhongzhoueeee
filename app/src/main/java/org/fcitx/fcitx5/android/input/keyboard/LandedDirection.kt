/*
 * 「落字」上屏特效的飘散方向。
 *
 * 与 [KeyEffectStyle] 一样实现 ManagedPreferenceEnum，直接作为偏好项使用。
 * 默认向上：文字上屏后从键盘中部向上飘散淡出。
 */
package org.fcitx.fcitx5.android.input.keyboard

import androidx.annotation.StringRes
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceEnum

enum class LandedDirection(
    @StringRes override val stringRes: Int
) : ManagedPreferenceEnum {
    UP(R.string.landed_direction_up),
    DOWN(R.string.landed_direction_down),
    LEFT(R.string.landed_direction_left),
    RIGHT(R.string.landed_direction_right);
}
