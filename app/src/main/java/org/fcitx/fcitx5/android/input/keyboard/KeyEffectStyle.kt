/*
 * 按键特效样式定义。
 *
 * 效果名称与分类参考同文输入法大海版 v6「指尖生花」，
 * 本文件为 fcitx5-android 上的独立实现，仅复用效果命名与视觉意图。
 */
package org.fcitx.fcitx5.android.input.keyboard

import androidx.annotation.StringRes
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceEnum

/**
 * 「指尖生花」按键特效。
 *
 * 每个按键按下时，在按键位置生成一个短生命周期的视觉效果。
 * 绘制全部由 [KeyEffectView] 用 Canvas 完成，不依赖 native 层。
 */
enum class KeyEffectStyle(
    @StringRes override val stringRes: Int
) : ManagedPreferenceEnum {
    OFF(R.string.key_effect_off),
    FINGER_FLOWER(R.string.key_effect_finger_flower),
    STARDUST(R.string.key_effect_stardust),
    INK_WASH(R.string.key_effect_ink_wash),
    SPLASH(R.string.key_effect_splash),
    RIPPLE(R.string.key_effect_ripple),
    TWINKLE(R.string.key_effect_twinkle),
    HEARTBEAT(R.string.key_effect_heartbeat),
    METEOR(R.string.key_effect_meteor),
    DRAGON(R.string.key_effect_dragon),
    RANDOM(R.string.key_effect_random);

    companion object {
        /** 随机时从真正会产生绘制效果的模式里挑，排除 OFF / RANDOM。 */
        private val drawableStyles = entries.filter { it != OFF && it != RANDOM }

        fun randomDrawable(): KeyEffectStyle = drawableStyles.random()
    }
}
