/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.os.Bundle
import androidx.preference.SwitchPreferenceCompat
import androidx.preference.Preference
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceFragment
import org.fcitx.fcitx5.android.data.theme.ThemeManager

class ThemeSettingsFragment : ManagedPreferenceFragment(ThemeManager.prefs) {

    private val followSystemDayNightTheme = ThemeManager.prefs.followSystemDayNightTheme
    private val fixedDarkMode = ThemeManager.prefs.fixedDarkMode

    private lateinit var switchPreference: SwitchPreferenceCompat
    private var fixedModePreference: Preference? = null

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        super.onCreatePreferences(savedInstanceState, rootKey)
        preferenceScreen.addPreference(Preference(requireContext()).apply {
            key = "theme_global_settings_scope"
            order = Int.MIN_VALUE
            isSelectable = false
            isIconSpaceReserved = false
            setSummary(R.string.theme_global_settings_summary)
        })
        switchPreference = findPreference(followSystemDayNightTheme.key)!!
        switchPreference.summary = getString(R.string.follow_system_day_night_theme_summary)
        switchPreference.setOnPreferenceChangeListener { _, value ->
            ThemeManager.applyFollowSystemChange(value as Boolean)
            view?.post { refreshDayNightUi() }
            true
        }

        fixedModePreference = Preference(requireContext()).apply {
            key = "theme_fixed_appearance_mode"
            title = getString(R.string.theme_fixed_appearance)
            order = switchPreference.order + 1
            isIconSpaceReserved = false
            isSingleLineTitle = false
            setOnPreferenceClickListener {
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle(R.string.theme_fixed_appearance)
                    .setSingleChoiceItems(
                        arrayOf(getString(R.string.theme_fixed_light), getString(R.string.theme_fixed_dark)),
                        if (fixedDarkMode.getValue()) 1 else 0,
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
        preferenceScreen.addPreference(fixedModePreference!!)
        refreshDayNightUi()
    }

    override fun onResume() {
        super.onResume()
        refreshDayNightUi()
    }

    private fun refreshDayNightUi() {
        val followsSystem = followSystemDayNightTheme.getValue()
        if (::switchPreference.isInitialized) switchPreference.isChecked = followsSystem
        fixedModePreference?.apply {
            isVisible = !followsSystem
            summary = getString(
                if (fixedDarkMode.getValue()) R.string.theme_fixed_dark_summary
                else R.string.theme_fixed_light_summary,
            )
        }
    }
}
