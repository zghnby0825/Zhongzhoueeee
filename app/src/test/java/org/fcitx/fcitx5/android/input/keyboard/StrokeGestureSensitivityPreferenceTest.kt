/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.keyboard

import android.content.Context
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.AppPrefsMigration
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceUi
import org.fcitx.fcitx5.android.ui.main.settings.SettingsRoute
import org.fcitx.fcitx5.android.ui.main.settings.behavior.KeyboardGroupFragment
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.fcitx.fcitx5.android.ui.main.settings.search.SettingsSearchIndex
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class StrokeGestureSensitivityPreferenceTest {
    private val context = RuntimeEnvironment.getApplication()
    private val storage = context.getSharedPreferences("stroke-gesture-sensitivity-test", Context.MODE_PRIVATE)
    private val key = "stroke_gesture_sensitivity"

    @Before fun clearStorage() { assertTrue(storage.edit().clear().commit()) }

    @Test fun freshInstallPreservesOptInAndUsesMiddleDefaultWithoutWritingIt() {
        val prefs = AppPrefs(storage).keyboard
        assertFalse(prefs.strokeGestureEnabled.getValue())
        assertEquals(StrokeGestureSensitivityLevel.MEDIUM, prefs.strokeGestureSensitivity.getValue())
        assertFalse(storage.contains(key))
        assertEquals(50f, StrokeGestureSensitivity.thresholdPx(prefs.strokeGestureSensitivity.getValue(), 1f, 8f), 0f)
    }

    @Test fun threeChoicesFollowTheSwitchAndStayInTheBehaviorGroup() {
        val prefs = AppPrefs(storage).keyboard
        val ui = prefs.managedPreferencesUi
        val switchIndex = ui.indexOfFirst { it.key == prefs.strokeGestureEnabled.key }
        val sensitivity = ui[switchIndex + 1] as ManagedPreferenceUi.StringList<*>
        assertEquals(key, sensitivity.key)
        assertEquals(R.string.stroke_gesture_sensitivity, sensitivity.title)
        assertEquals(StrokeGestureSensitivityLevel.MEDIUM, sensitivity.defaultValue)
        assertEquals(StrokeGestureSensitivityLevel.values().toList(), sensitivity.entryValues)
        assertEquals(listOf(R.string.stroke_gesture_sensitivity_low,
            R.string.stroke_gesture_sensitivity_medium, R.string.stroke_gesture_sensitivity_high), sensitivity.entryLabels)
        assertEquals(listOf("低", "中", "高"), sensitivity.entryLabels.map { context.getString(it) })
        assertFalse(sensitivity.isEnabled())
        prefs.strokeGestureEnabled.setValue(true)
        assertTrue(sensitivity.isEnabled())
        prefs.strokeGestureEnabled.setValue(false)
        assertFalse(sensitivity.isEnabled())
        assertTrue(key in KeyboardGroupFragment.KEYS_BY_GROUP.getValue(KeyboardGroupFragment.GROUP_BEHAVIOR))
    }

    @Test fun eachLevelSurvivesRecreationAndTogglingWithoutChangingOtherSettings() {
        val prefs = AppPrefs(storage).keyboard
        prefs.longPressDelay.setValue(470)
        for (level in StrokeGestureSensitivityLevel.values()) {
            prefs.strokeGestureSensitivity.setValue(level)
            prefs.strokeGestureEnabled.setValue(true)
            prefs.strokeGestureEnabled.setValue(false)
            val restored = AppPrefs(storage).keyboard
            assertFalse(restored.strokeGestureEnabled.getValue())
            assertEquals(level.name, storage.getString(key, null))
            assertEquals(level, restored.strokeGestureSensitivity.getValue())
            assertEquals(470, restored.longPressDelay.getValue())
        }
    }

    @Test fun invalidStoredValueFallsBackToTheMiddleLevel() {
        val prefs = AppPrefs(storage).keyboard
        assertTrue(storage.edit().putString(key, "invalid").commit())
        assertEquals(StrokeGestureSensitivityLevel.MEDIUM, prefs.strokeGestureSensitivity.getValue())
        assertTrue(storage.edit().putBoolean(key, true).commit())
        assertEquals(StrokeGestureSensitivityLevel.MEDIUM, prefs.strokeGestureSensitivity.getValue())
        assertEquals(50f, StrokeGestureSensitivity.thresholdPx(prefs.strokeGestureSensitivity.getValue(), 1f, 8f), 0f)
    }

    @Test fun allSensitivityTiersHaveNamedLabelsWithoutExtraDescription() {
        val labels = listOf(
            R.string.stroke_gesture_sensitivity_low,
            R.string.stroke_gesture_sensitivity_medium,
            R.string.stroke_gesture_sensitivity_high
        ).map { context.getString(it) }
        assertEquals(listOf("低", "中", "高"), labels)
        val prefs = AppPrefs(storage).keyboard
        val switch = prefs.managedPreferencesUi.single { it.key == prefs.strokeGestureEnabled.key }
            as ManagedPreferenceUi.Switch
        assertNull(switch.summary)
        assertNull(switch.createUi(context).summary)
        val sensitivity = prefs.managedPreferencesUi.single { it.key == key }
            as ManagedPreferenceUi.StringList<*>
        val preference = sensitivity.createUi(context)
        preference.value = "HIGH"
        assertEquals("高", preference.summary.toString())
        assertNull(preference.dialogMessage)
    }

    @Test fun legacyIntegerSettingsMigrateToNearestNamedLevel() {
        val expected = listOf(
            0 to StrokeGestureSensitivityLevel.LOW,
            50 to StrokeGestureSensitivityLevel.MEDIUM,
            100 to StrokeGestureSensitivityLevel.HIGH
        )
        for ((legacyValue, level) in expected) {
            assertTrue(storage.edit().clear()
                .putInt("app_prefs_migration_version", 2)
                .putInt(key, legacyValue)
                .commit())
            AppPrefsMigration.apply(storage)
            assertEquals(3, storage.getInt("app_prefs_migration_version", 0))
            assertEquals(level.name, storage.getString(key, null))
            assertEquals(level, AppPrefs(storage).keyboard.strokeGestureSensitivity.getValue())
        }
    }

    @Test fun unsetLegacySettingKeepsDefaultAndMigrationDoesNotRewriteNamedLevel() {
        assertTrue(storage.edit().putInt("app_prefs_migration_version", 2).commit())
        AppPrefsMigration.apply(storage)
        assertFalse(storage.contains(key))
        assertEquals(StrokeGestureSensitivityLevel.MEDIUM,
            AppPrefs(storage).keyboard.strokeGestureSensitivity.getValue())
        assertTrue(storage.edit().putString(key, "LOW").commit())
        AppPrefsMigration.apply(storage)
        assertEquals("LOW", storage.getString(key, null))
    }

    @Test fun restoredSliderValueIsRepairedRegardlessOfMigrationVersion() {
        for (version in listOf(3, 4)) {
            assertTrue(storage.edit().putInt("app_prefs_migration_version", version).putInt(key, 0).commit())
            AppPrefsMigration.apply(storage)
            assertEquals("LOW", storage.getString(key, null))
            assertEquals(version, storage.getInt("app_prefs_migration_version", 0))
        }
    }

    @Test fun unsupportedValuesAreRepairedBeforeTheSettingsWidgetReadsAString() {
        assertTrue(storage.edit().putInt("app_prefs_migration_version", 2).putBoolean(key, true).commit())
        AppPrefsMigration.apply(storage)
        assertEquals("MEDIUM", storage.getString(key, null))

        assertTrue(storage.edit().putString(key, "invalid").commit())
        AppPrefsMigration.apply(storage)
        assertEquals("MEDIUM", storage.getString(key, null))
    }

    @Test fun searchEntryTargetsTheBehaviorPageAndExactPreference() {
        val entry = SettingsSearchIndex.entries(context).single { it.titleRes == R.string.stroke_gesture_sensitivity }
        assertEquals(SettingsRoute.KeyboardGroup(KeyboardGroupFragment.GROUP_BEHAVIOR), entry.route)
        assertEquals(key, entry.preferenceKey)
        assertTrue(entry.keywords.contains("灵敏度"))
        assertTrue(entry.keywords.contains("误触"))
    }
}
