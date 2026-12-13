/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2023 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.data.theme

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.annotation.StringRes
import androidx.core.content.edit
import androidx.preference.Preference
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreference
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceCategory
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceEnum
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceUi
import org.fcitx.fcitx5.android.input.keyboard.KeyEffectStyle
import org.fcitx.fcitx5.android.input.keyboard.LandedDirection

class ThemePrefs(sharedPreferences: SharedPreferences) :
    ManagedPreferenceCategory(R.string.theme, sharedPreferences) {

    private fun themePreference(
        @StringRes
        title: Int,
        key: String,
        defaultValue: Theme,
        @StringRes
        summary: Int? = null,
        enableUiOn: (() -> Boolean)? = null
    ): ManagedThemePreference {
        val pref = ManagedThemePreference(sharedPreferences, key, defaultValue)
        val ui = ManagedThemePreferenceUi(title, key, defaultValue, summary, enableUiOn)
        pref.register()
        ui.registerUi()
        return pref
    }

    val keyBorder = switch(R.string.key_border, "key_border", true)

    val keyBorderStroke = switch(
        R.string.key_border_stroke, "key_border_stroke", false,
        enableUiOn = { keyBorder.getValue() }
    )

    val specialKeyOvalShape = switch(R.string.special_key_oval_shape, "special_key_oval_shape", true)

    enum class KeyRippleMode(override val stringRes: Int) : ManagedPreferenceEnum {
        None(R.string.none),
        Spread(R.string.key_ripple_spread),
        KeyOnly(R.string.key_ripple_key_only)
    }

    val keyRippleMode = enumList(R.string.key_ripple_mode, "key_ripple_mode", KeyRippleMode.None)

    // 柔性反馈：按键按下时的果冻形变，默认关闭。
    val keyJellyEnabled = switch(R.string.key_jelly_enable, "key_jelly_enabled", false)

    val keyJellyScale = int(
        R.string.key_jelly_scale,
        "key_jelly_scale",
        50,
        10,
        80,
        "%",
        5,
        enableUiOn = { keyJellyEnabled.getValue() }
    )

    val keyJellyDuration = int(
        R.string.key_jelly_duration,
        "key_jelly_duration",
        500,
        100,
        1000,
        "ms",
        50,
        enableUiOn = { keyJellyEnabled.getValue() }
    )

    val keyJellyTilt = int(
        R.string.key_jelly_tilt,
        "key_jelly_tilt",
        0,
        0,
        90,
        "°",
        5,
        enableUiOn = { keyJellyEnabled.getValue() }
    )

    val keyJellyBgSquash = int(
        R.string.key_jelly_bg_squash,
        "key_jelly_bg_squash",
        75,
        0,
        100,
        "%",
        5,
        enableUiOn = { keyJellyEnabled.getValue() }
    )

    init {
        val legacyKey = "key_ripple_effect"
        if (sharedPreferences.contains(legacyKey)) {
            sharedPreferences.edit {
                if (!sharedPreferences.contains(keyRippleMode.key)) {
                    val enabled = try {
                        sharedPreferences.getBoolean(legacyKey, false)
                    } catch (_: ClassCastException) {
                        false
                    }
                    putString(keyRippleMode.key, if (enabled) KeyRippleMode.Spread.name else KeyRippleMode.None.name)
                }
                remove(legacyKey)
            }
        }
    }

    val wideKeyFaceIcons = switch(
        R.string.wide_key_face_icons, "wide_key_face_icons", false,
        summary = R.string.wide_key_face_icons_summary
    )

    // 「指尖生花」按键特效：默认关闭，避免改变原有的按键观感。
    val keyEffectEnabled = switch(R.string.key_effect_enable, "key_effect_enabled", false)

    val keyEffectStyle = enumList(
        R.string.key_effect_style,
        "key_effect_style",
        KeyEffectStyle.OFF,
        enableUiOn = { keyEffectEnabled.getValue() }
    )

    val keyEffectSpeed = int(
        R.string.key_effect_speed,
        "key_effect_speed",
        100,
        30,
        300,
        "%",
        10,
        enableUiOn = { keyEffectEnabled.getValue() }
    )

    val keyEffectDensity = int(
        R.string.key_effect_density,
        "key_effect_density",
        100,
        30,
        200,
        "%",
        10,
        enableUiOn = { keyEffectEnabled.getValue() }
    )

    // 按键光效自定义主色：关闭时跟随主题强调色。
    val keyEffectCustomColorEnabled = switch(
        R.string.key_effect_custom_color_enabled,
        "key_effect_custom_color_enabled",
        false,
        enableUiOn = { keyEffectEnabled.getValue() }
    )

    val keyEffectCustomColor = ManagedPreference.PString(
        sharedPreferences,
        "key_effect_custom_color",
        "", // 启用自定义颜色时，空值表示每次触发随机取色。
    ).also { preference ->
        preference.register()
        object : ManagedPreferenceUi<Preference>(
            preference.key,
            enableUiOn = { keyEffectEnabled.getValue() && keyEffectCustomColorEnabled.getValue() },
        ) {
            override fun createUi(context: Context) = Preference(context).apply {
                key = preference.key
                isPersistent = false
                isIconSpaceReserved = false
                isSingleLineTitle = false
                setTitle(R.string.key_effect_custom_color)
            }
        }.registerUi()
    }

    // 「落字」上屏特效：文字上屏时逐字飘散，默认关闭。
    val landedEffectEnabled = switch(R.string.landed_effect_enable, "landed_effect_enabled", false)

    val landedEffectDirection = enumList(
        R.string.landed_effect_direction,
        "landed_effect_direction",
        LandedDirection.UP,
        enableUiOn = { landedEffectEnabled.getValue() }
    )

    // 落字字号：相对基准字号的百分比。基准为键盘高度的 11%。
    val landedEffectSize = int(
        R.string.landed_effect_size,
        "landed_effect_size",
        100,
        40,
        200,
        "%",
        10,
        enableUiOn = { landedEffectEnabled.getValue() }
    )

    // 落字速度：100% 为基准，倍率越大，播放时间越短。
    val landedEffectSpeed = int(
        R.string.landed_effect_speed,
        "landed_effect_speed",
        100,
        30,
        300,
        "%",
        10,
        enableUiOn = { landedEffectEnabled.getValue() }
    )

    // 落字字符类别控制：三类可独立勾选。默认全开。
    val landedAllowHan = switch(
        R.string.landed_allow_han, "landed_allow_han", true,
        enableUiOn = { landedEffectEnabled.getValue() }
    )
    val landedAllowAlpha = switch(
        R.string.landed_allow_alpha, "landed_allow_alpha", true,
        enableUiOn = { landedEffectEnabled.getValue() }
    )
    val landedAllowSymbol = switch(
        R.string.landed_allow_symbol, "landed_allow_symbol", true,
        enableUiOn = { landedEffectEnabled.getValue() }
    )

    // InputView reads these when emitting a hit or an accepted commit.
    val typingEffectPrefNames = setOf(
        keyEffectEnabled.key, keyEffectStyle.key, keyEffectSpeed.key, keyEffectDensity.key,
        keyEffectCustomColorEnabled.key, keyEffectCustomColor.key,
        landedEffectEnabled.key, landedEffectDirection.key, landedEffectSize.key, landedEffectSpeed.key,
        landedAllowHan.key, landedAllowAlpha.key, landedAllowSymbol.key,
    )

    val moveMainTextForAltLabel = switch(
        R.string.move_main_text_for_alt_label,
        "move_main_text_for_alt_label",
        true
    )

    /**
     * 把上/下滑的副标签放到按键侧边，而不是等键高不够才自动退到角落。
     * 关闭时保持原有行为：只有键高容不下「主字符 + 标签」时才退到角落。
     */
    val altLabelOnSide = switch(
        R.string.alt_label_on_side,
        "alt_label_on_side",
        false
    )

    enum class AltLabelSide(override val stringRes: Int) : ManagedPreferenceEnum {
        Right(R.string.alt_label_side_right),
        Left(R.string.alt_label_side_left);
    }

    val altLabelSide = enumList(
        R.string.alt_label_side,
        "alt_label_side",
        AltLabelSide.Right,
        enableUiOn = { altLabelOnSide.getValue() }
    )

    /**
     * 显示按键副标签（字母键的标点提示、功能键的划动提示）。
     *
     * 关掉后键面只剩图标或主字符；图标层本身不受影响，开关只控制那行小字。
     */
    val showKeyAltLabels = switch(
        R.string.show_key_alt_labels,
        "show_key_alt_labels",
        true,
        summary = R.string.show_key_alt_labels_summary
    )

    val keyHorizontalMargin: ManagedPreference.PInt
    val keyHorizontalMarginLandscape: ManagedPreference.PInt

    init {
        val (primary, secondary) = twinInt(
            R.string.key_horizontal_margin,
            R.string.portrait,
            "key_horizontal_margin",
            2,
            R.string.landscape,
            "key_horizontal_margin_landscape",
            3,
            0,
            24,
            "dp"
        )
        keyHorizontalMargin = primary
        keyHorizontalMarginLandscape = secondary
    }

    val keyVerticalMargin: ManagedPreference.PInt
    val keyVerticalMarginLandscape: ManagedPreference.PInt

    init {
        val (primary, secondary) = twinInt(
            R.string.key_vertical_margin,
            R.string.portrait,
            "key_vertical_margin",
            3,
            R.string.landscape,
            "key_vertical_margin_landscape",
            4,
            0,
            24,
            "dp"
        )
        keyVerticalMargin = primary
        keyVerticalMarginLandscape = secondary
    }

    val keyRadius = int(R.string.key_radius, "key_radius", 12, 0, 48, "dp")

    val preeditRadius = int(R.string.preedit_radius, "preedit_radius", 0, 0, 48, "dp")

    val toolbarRadius = int(R.string.toolbar_radius, "toolbar_radius", 0, 0, 48, "dp")

    val textEditingButtonRadius =
        int(R.string.text_editing_button_radius, "text_editing_button_radius", 12, 0, 48, "dp")

    val clipboardEntryRadius =
        int(R.string.clipboard_entry_radius, "clipboard_entry_radius", 8, 0, 48, "dp")

    // 工具栏候选条里被选中候选的高亮圆角（dp）。注意**不是**独立候选窗口——那边由
    // AppPrefs.candidates.candidateHighlightRadius 控制。此项作用于 CandidateItemUi
    // 的 activeBackground。
    val candidateBarHighlightRadius =
        int(R.string.candidate_bar_highlight_radius, "candidate_bar_highlight_radius", 4, 0, 48, "dp")

    // 旧版本的音节按钮使用 keyRadius。首次初始化时沿用当时的值，此后两项独立。
    val auxBarRadius = int(R.string.aux_bar_radius, "aux_bar_radius", 12, 0, 48, "dp")

    init {
        if (!sharedPreferences.contains(auxBarRadius.key)) {
            sharedPreferences.edit { putInt(auxBarRadius.key, keyRadius.getValue().coerceIn(0, 48)) }
        }
    }

    // 工具栏候选高亮**内部**的水平内边距（dp），即「高亮边框 ↔ 候选文字」的左右间距。
    // 作用于 CandidateItemUi 的高亮层（内层 content），独立候选窗口不受影响。0 表示文字
    // 紧贴高亮边框。
    //
    // 它不再是「高亮距格子边缘的距离」：格子边缘 ↔ 高亮之间固定为 4dp（上下左右都一样，
    // 见 HorizontalCandidateComponent.ITEM_HORIZONTAL_PADDING_DP），所以高亮整体离格子边缘
    // 的距离恒为 `4dp + 本项`，且**上下也不再贴边**。
    //
    // 之所以把内缩改到「高亮层自己的内边距」上，是因为高亮此前画在 item 根视图上并按格子宽度
    // 铺满，文字到高亮边框的间距 = 格子内边距 − 内缩量，短候选时只剩 2dp 左右，看起来就是
    // 文字贴着高亮框（且候选变长/被 flexGrow 拉宽时还会再变）。现在高亮层宽度恒等于
    // 「文字 + 左右各本项」，间距与候选长短、拉伸都无关。
    //
    // 默认值 8dp 与 boomker/fcitx5-android 的 HORIZONTAL_CANDIDATE_HIGHLIGHT_PADDING_DP 一致；
    // 改默认值不影响已经调过此项的老用户（SharedPreferences 里存过值就以存值为准）。
    val candidateBarHighlightInset =
        int(R.string.candidate_bar_highlight_inset, "candidate_bar_highlight_inset", 8, 0, 24, "dp")

    enum class PunctuationPosition(override val stringRes: Int) : ManagedPreferenceEnum {
        None(R.string.punctuation_pos_none),
        Bottom(R.string.punctuation_pos_bottom),
        TopRight(R.string.punctuation_pos_top_right),
        TopCenter(R.string.punctuation_pos_top_center);
    }

    val punctuationPosition = enumList(
        R.string.punctuation_position,
        "punctuation_position",
        PunctuationPosition.Bottom
    )

    enum class NavbarBackground(override val stringRes: Int) : ManagedPreferenceEnum {
        None(R.string.navbar_bkg_none),
        ColorOnly(R.string.navbar_bkg_color_only),
        Full(R.string.navbar_bkg_full);
    }

    val navbarBackground = enumList(
        R.string.navbar_background,
        "navbar_background",
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) NavbarBackground.Full else NavbarBackground.ColorOnly,
        // 35+ forces edge to edge
        enableUiOn = { Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM }
    ).apply {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            sharedPreferences.edit {
                remove(this@apply.key)
            }
        }
    }

    /**
     * When [followSystemDayNightTheme] is disabled, this theme is used.
     * This is effectively an internal preference which does not need UI.
     */
    val normalModeTheme = ManagedThemePreference(
        sharedPreferences, "normal_mode_theme", ThemeManager.DefaultTheme
    ).also {
        it.register()
    }

    val followSystemDayNightTheme = switch(
        R.string.follow_system_day_night_theme,
        "follow_system_dark_mode",
        true,
        summary = R.string.follow_system_day_night_theme_summary
    )

    /**
     * 每次键盘升起时从主题库随机挑一个主题设为当前主题。
     * 与「随机主题」（随机生成配色）无关，这里只是在**已有**主题之间轮换。
     */
    val randomThemeOnShow = switch(
        R.string.random_theme_on_show,
        "random_theme_on_show",
        false,
        summary = R.string.random_theme_on_show_summary
    )

    /** 关闭跟随系统夜间模式时保留的固定亮暗选择。 */
    val fixedDarkMode = ManagedPreference.PBool(
        sharedPreferences,
        "theme_fixed_dark_mode",
        false,
    ).also { it.register() }

    val lightModeTheme = themePreference(
        R.string.light_mode_theme,
        "light_mode_theme",
        if (BuildConfig.DEBUG) ThemePreset.MaterialLight else ThemePreset.PixelLight,
        enableUiOn = {
            followSystemDayNightTheme.getValue()
        })

    val darkModeTheme = themePreference(
        R.string.dark_mode_theme,
        "dark_mode_theme",
        if (BuildConfig.DEBUG) ThemePreset.MaterialDark else ThemePreset.PixelDark,
        enableUiOn = {
            followSystemDayNightTheme.getValue()
        })

    val dayNightModePrefNames = setOf(
        followSystemDayNightTheme.key,
        lightModeTheme.key,
        darkModeTheme.key
    )
}
