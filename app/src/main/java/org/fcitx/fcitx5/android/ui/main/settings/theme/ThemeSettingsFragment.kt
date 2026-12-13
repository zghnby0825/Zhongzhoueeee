/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.graphics.Color
import android.graphics.Rect
import android.widget.ScrollView
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.view.doOnNextLayout
import androidx.core.widget.NestedScrollView
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceGroup
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreference
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceFragment
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceUi
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import java.util.Locale

class ThemeSettingsFragment : ManagedPreferenceFragment(ThemeManager.prefs) {

    private val prefs = ThemeManager.prefs

    private lateinit var switchPreference: SwitchPreferenceCompat
    private var fixedModePreference: Preference? = null
    private var lightModePreference: Preference? = null
    private var darkModePreference: Preference? = null
    private var effectColorDialog: AlertDialog? = null

    override fun populatePreferenceScreen(screen: PreferenceScreen) {
        val context = screen.context
        val remaining = prefs.managedPreferencesUi.associateBy { it.key }.toMutableMap()

        fun addRow(group: PreferenceGroup, ui: ManagedPreferenceUi<*>) {
            group.addPreference(ui.createUi(context).apply { isEnabled = ui.isEnabled() })
        }

        fun addCategory(@StringRes title: Int, vararg preferences: ManagedPreference<*>) {
            val category = PreferenceCategory(context).apply {
                setTitle(title)
                isIconSpaceReserved = false
                isSingleLineTitle = false
            }
            screen.addPreference(category)
            preferences.forEach { preference ->
                remaining.remove(preference.key)?.let { addRow(category, it) }
            }
        }

        screen.addPreference(Preference(context).apply {
            key = "theme_global_settings_scope"
            isSelectable = false
            isIconSpaceReserved = false
            setSummary(R.string.theme_global_settings_summary)
        })

        with(prefs) {
            addCategory(
                R.string.theme_style_skin_appearance,
                followSystemDayNightTheme, lightModeTheme, darkModeTheme, randomThemeOnShow,
            )
            addCategory(
                R.string.theme_style_key_shapes,
                keyBorder, keyBorderStroke, specialKeyOvalShape, keyRadius,
                keyHorizontalMargin, keyVerticalMargin,
            )
            addCategory(
                R.string.theme_style_key_labels,
                showKeyAltLabels, punctuationPosition, moveMainTextForAltLabel,
                altLabelOnSide, altLabelSide, wideKeyFaceIcons,
            )
            addCategory(
                R.string.theme_style_candidate_area,
                toolbarRadius, preeditRadius, auxBarRadius,
                candidateBarHighlightRadius, candidateBarHighlightInset,
            )
            addCategory(
                R.string.theme_style_panels,
                textEditingButtonRadius, clipboardEntryRadius, navbarBackground,
            )
            addCategory(
                R.string.keyboard_category_feedback,
                keyRippleMode, keyJellyEnabled, keyJellyScale, keyJellyDuration,
                keyJellyTilt, keyJellyBgSquash,
            )
            addCategory(
                R.string.theme_style_typing_effects,
                keyEffectEnabled, keyEffectStyle, keyEffectSpeed, keyEffectDensity,
                keyEffectCustomColorEnabled, keyEffectCustomColor,
            )
            addCategory(
                R.string.theme_style_landed_effects,
                landedEffectEnabled, landedEffectDirection, landedEffectSize, landedEffectSpeed,
                landedAllowHan, landedAllowAlpha, landedAllowSymbol,
            )
        }
        remaining.values.forEach { addRow(screen, it) }
    }

    override fun onPreferenceUiCreated(screen: PreferenceScreen) {
        val context = screen.context
        switchPreference = checkNotNull(screen.findPreference(prefs.followSystemDayNightTheme.key))
        switchPreference.summary = getString(R.string.follow_system_day_night_theme_summary)
        lightModePreference = screen.findPreference(prefs.lightModeTheme.key)
        darkModePreference = screen.findPreference(prefs.darkModeTheme.key)
        switchPreference.setOnPreferenceChangeListener { _, value ->
            ThemeManager.applyFollowSystemChange(value as Boolean)
            view?.post { refreshDayNightUi() }
            true
        }

        val fixedMode = Preference(context).apply {
            key = "theme_fixed_appearance_mode"
            title = getString(R.string.theme_fixed_appearance)
            order = switchPreference.order + 1
            isIconSpaceReserved = false
            isSingleLineTitle = false
            setOnPreferenceClickListener {
                MaterialAlertDialogBuilder(context)
                    .setTitle(R.string.theme_fixed_appearance)
                    .setSingleChoiceItems(
                        arrayOf(getString(R.string.theme_fixed_light), getString(R.string.theme_fixed_dark)),
                        if (prefs.fixedDarkMode.getValue()) 1 else 0,
                    ) { dialog, which ->
                        ThemeManager.setFixedAppearanceDark(which == 1)
                        dialog.dismiss()
                        refreshDayNightUi()
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
                true
            }
        }
        fixedModePreference = fixedMode
        checkNotNull(switchPreference.parent).addPreference(fixedMode)

        val effectColor = checkNotNull(screen.findPreference<Preference>(prefs.keyEffectCustomColor.key))
        refreshEffectColor(effectColor)
        effectColor.setOnPreferenceClickListener {
            showEffectColorPicker(effectColor)
            true
        }
        refreshDayNightUi()
    }

    override fun onResume() {
        super.onResume()
        refreshDayNightUi()
    }

    override fun onDestroyView() {
        effectColorDialog?.dismiss()
        effectColorDialog = null
        super.onDestroyView()
    }

    override fun scrollToPreference(preference: Preference) {
        super.scrollToPreference(preference)
        val list = listView
        // 等外层视口也完成布局，避免用列表的中间尺寸计算滚动范围。
        list.doOnNextLayout {
            list.post {
                if (!list.isAttachedToWindow) return@post
                val viewport = generateSequence(list.parent) { it.parent }
                    .filterIsInstance<NestedScrollView>().firstOrNull() ?: return@post
                val positions = list.adapter as? PreferenceGroup.PreferencePositionCallback ?: return@post
                val position = positions.getPreferenceAdapterPosition(preference)
                val row = list.layoutManager?.findViewByPosition(position) ?: return@post
                val bounds = Rect(0, 0, row.width, row.height)
                viewport.offsetDescendantRectToMyCoords(row, bounds)
                viewport.scrollTo(viewport.scrollX, bounds.top)
            }
        }
    }

    private fun refreshEffectColor(preference: Preference) {
        val stored = prefs.keyEffectCustomColor.getValue().trim()
        val selected = parseEffectColor(stored)
        preference.summary = when {
            stored.isEmpty() -> getString(R.string.key_effect_color_random)
            selected != null -> formatEffectColor(selected)
            else -> getString(R.string.key_effect_color_theme)
        }
    }

    private fun showEffectColorPicker(preference: Preference) {
        val builder = MaterialAlertDialogBuilder(preference.context)
        val savedColor = parseEffectColor(prefs.keyEffectCustomColor.getValue().trim())
        val picker = EffectColorPickerView(
            builder.context,
            savedColor ?: ThemeManager.activeTheme.accentKeyBackgroundColor,
        )
        fun saveColor(value: String) {
            prefs.keyEffectCustomColor.setValue(value)
            refreshEffectColor(preference)
        }
        effectColorDialog = builder
            .setTitle(R.string.key_effect_custom_color)
            .setView(ScrollView(builder.context).apply { addView(picker) })
            .setNeutralButton(R.string.key_effect_color_random) { _, _ -> saveColor("") }
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ -> saveColor(formatEffectColor(picker.color)) }
            .setOnDismissListener { effectColorDialog = null }
            .show()
    }

    private fun parseEffectColor(value: String): Int? {
        if (value.isEmpty()) return null
        return try {
            Color.parseColor(value)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun formatEffectColor(color: Int) = String.format(Locale.ROOT, "#%08X", color)

    private fun refreshDayNightUi() {
        val followsSystem = prefs.followSystemDayNightTheme.getValue()
        if (::switchPreference.isInitialized) switchPreference.isChecked = followsSystem
        // 关闭「跟随系统夜间模式」后，亮/暗两个主题项不再生效，整项收起而不是留灰。
        lightModePreference?.isVisible = followsSystem
        darkModePreference?.isVisible = followsSystem
        fixedModePreference?.apply {
            isVisible = !followsSystem
            summary = getString(
                if (prefs.fixedDarkMode.getValue()) R.string.theme_fixed_dark_summary
                else R.string.theme_fixed_light_summary,
            )
        }
    }
}
