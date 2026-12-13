/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.content.DialogInterface
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import androidx.core.view.allViews
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.ViewModelProvider
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceGroup
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceProvider
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.ui.common.SettingsUiActivity
import org.fcitx.fcitx5.android.ui.main.MainViewModel
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [28], qualifiers = "w360dp-h640dp-mdpi", application = FcitxApplication::class,
    shadows = [EditorApplicationShadow::class],
)
class ThemeSettingsFragmentTest {

    private var restorePreferences: (() -> Unit)? = null

    @Before
    fun rememberSettings() {
        val prefs = ThemeManager.prefs
        val followsSystem = prefs.followSystemDayNightTheme.getValue()
        val keyEffectsEnabled = prefs.keyEffectEnabled.getValue()
        val customColorEnabled = prefs.keyEffectCustomColorEnabled.getValue()
        val customColor = prefs.keyEffectCustomColor.getValue()
        restorePreferences = {
            prefs.followSystemDayNightTheme.setValue(followsSystem)
            prefs.keyEffectEnabled.setValue(keyEffectsEnabled)
            prefs.keyEffectCustomColorEnabled.setValue(customColorEnabled)
            prefs.keyEffectCustomColor.setValue(customColor)
        }
    }

    @After
    fun restoreSettings() {
        restorePreferences?.invoke()
    }

    class HostActivity : SettingsUiActivity() {
        lateinit var viewport: NestedScrollView
            private set

        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            viewport = NestedScrollView(this)
            viewport.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(View(context), LinearLayout.LayoutParams(MATCH_PARENT, 240))
                addView(
                    FrameLayout(context).apply { id = R.id.theme_keyboard_style_container },
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
                )
            })
            setContentView(viewport)
        }

        fun attachSettings() = ThemeSettingsFragment().also {
            supportFragmentManager.beginTransaction()
                .replace(R.id.theme_keyboard_style_container, it)
                .commitNow()
        }
    }

    @Test
    fun allKeyboardStylePreferencesAreGrouped() {
        val prefs = ThemeManager.prefs
        val managedKeys = prefs.managedPreferencesUi.map { it.key }.sorted()
        Robolectric.buildActivity(HostActivity::class.java).setup().use { controller ->
            for (followsSystem in listOf(true, false)) {
                prefs.followSystemDayNightTheme.setValue(followsSystem)
                val fragment = controller.get().attachSettings()
                val screen = fragment.preferenceScreen
                val groups = (0 until screen.preferenceCount).map(screen::getPreference)
                    .filterIsInstance<PreferenceCategory>()
                assertEquals(8, groups.size)
                val groupedKeys = groups.flatMap { category ->
                    (0 until category.preferenceCount).map { category.getPreference(it).key }
                }
                assertEquals(managedKeys, groupedKeys.filterNot { it == "theme_fixed_appearance_mode" }.sorted())

                val follow = fragment.findPreference<Preference>(prefs.followSystemDayNightTheme.key)!!
                val fixed = fragment.findPreference<Preference>("theme_fixed_appearance_mode")!!
                val light = fragment.findPreference<Preference>(prefs.lightModeTheme.key)!!
                val dark = fragment.findPreference<Preference>(prefs.darkModeTheme.key)!!
                assertEquals(follow.parent, fixed.parent)
                assertEquals(follow.parent, light.parent)
                assertEquals(follow.parent, dark.parent)
                assertEquals(!followsSystem, fixed.isVisible)
                assertEquals(followsSystem, light.isVisible)
                assertEquals(followsSystem, dark.isVisible)
            }
        }
    }

    @Test
    fun searchScrollsTheOuterThemeViewportToTheGroupedRow() {
        Robolectric.buildActivity(HostActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val key = ThemeManager.prefs.landedAllowSymbol.key
            val viewModel = ViewModelProvider(activity)[MainViewModel::class.java]
            viewModel.requestPreferenceScroll(key)
            val fragment = activity.attachSettings()
            val viewport = activity.viewport
            shadowOf(Looper.getMainLooper()).idle()
            viewport.measure(
                MeasureSpec.makeMeasureSpec(360, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(640, MeasureSpec.EXACTLY),
            )
            viewport.layout(0, 0, 360, 640)
            shadowOf(Looper.getMainLooper()).idle()

            assertNull(viewModel.peekPendingPreferenceScrollKey())
            val list = fragment.listView
            val positions = list.adapter as PreferenceGroup.PreferencePositionCallback
            val position = positions.getPreferenceAdapterPosition(key)
            val row = checkNotNull(list.layoutManager?.findViewByPosition(position))
            val bounds = Rect(0, 0, row.width, row.height)
            viewport.offsetDescendantRectToMyCoords(row, bounds)
            assertTrue(viewport.scrollY > 0)
            assertTrue("Row $bounds starts above the viewport", bounds.top >= viewport.scrollY)
            assertTrue("Row $bounds extends below the viewport of height ${viewport.height} at ${viewport.scrollY}",
                bounds.bottom <= viewport.scrollY + viewport.height)
        }
    }

    @Test
    fun effectPreferencesLeaveThemeConsumersIdle() {
        val prefs = ThemeManager.prefs
        var notifications = 0
        val listener = ThemeManager.OnThemeChangeListener { notifications++ }
        val route = ReflectionHelpers.getStaticField<ManagedPreferenceProvider.OnChangeListener>(
            ThemeManager::class.java, "onThemePrefsChange",
        )
        ThemeManager.addOnChangedListener(listener)
        try {
            with(prefs) {
                listOf(keyEffectEnabled, keyEffectStyle, keyEffectSpeed, keyEffectDensity,
                    keyEffectCustomColorEnabled, keyEffectCustomColor, landedEffectEnabled,
                    landedEffectDirection, landedEffectSize, landedEffectSpeed,
                    landedAllowHan, landedAllowAlpha, landedAllowSymbol).forEach { route.onChange(it.key) }
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, notifications)
            route.onChange(prefs.keyBorder.key)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, notifications)
        } finally {
            ThemeManager.removeOnChangedListener(listener)
        }
    }

    @Test
    fun colorPickerPreviewsAlphaAndSavesOnlyOnConfirmation() {
        val prefs = ThemeManager.prefs
        prefs.keyEffectEnabled.setValue(false)
        prefs.keyEffectCustomColorEnabled.setValue(true)
        prefs.keyEffectCustomColor.setValue("#80336699")
        Robolectric.buildActivity(HostActivity::class.java).setup().use { controller ->
            val fragment = controller.get().attachSettings()
            val toggle = fragment.findPreference<Preference>(prefs.keyEffectCustomColorEnabled.key)!!
            val preference = fragment.findPreference<Preference>(prefs.keyEffectCustomColor.key)!!
            assertFalse(toggle.isEnabled)
            assertFalse(preference.isEnabled)
            prefs.keyEffectEnabled.setValue(true)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(toggle.isEnabled)
            assertTrue(preference.isEnabled)
            prefs.keyEffectCustomColorEnabled.setValue(false)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(preference.isEnabled)
            prefs.keyEffectCustomColorEnabled.setValue(true)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(preference.isEnabled)

            fun editColor(): AlertDialog {
                preference.performClick()
                val dialog = ShadowDialog.getLatestDialog() as AlertDialog
                val views = dialog.window!!.decorView.allViews.toList()
                assertFalse(views.any { it is EditText })
                val picker = views.filterIsInstance<EffectColorPickerView>().single()
                val preview = views.filterIsInstance<AlphaPreviewSlider>().single()
                assertEquals(0x80336699.toInt(), picker.color)
                preview.layout(0, 0, 200, 48)
                val touch = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 50f, 24f, 0)
                preview.dispatchTouchEvent(touch)
                touch.recycle()
                assertEquals(63, Color.alpha(picker.color))
                assertEquals("#80336699", prefs.keyEffectCustomColor.getValue())
                return dialog
            }

            editColor().getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("#80336699", prefs.keyEffectCustomColor.getValue())

            editColor().getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("#3F336699", prefs.keyEffectCustomColor.getValue())

            prefs.keyEffectEnabled.setValue(false)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(toggle.isEnabled)
            assertFalse(preference.isEnabled)
            assertTrue(prefs.keyEffectCustomColorEnabled.getValue())
            assertEquals("#3F336699", prefs.keyEffectCustomColor.getValue())
            prefs.keyEffectEnabled.setValue(true)
            shadowOf(Looper.getMainLooper()).idle()

            preference.performClick()
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            dialog.getButton(DialogInterface.BUTTON_NEUTRAL).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("", prefs.keyEffectCustomColor.getValue())
        }
    }
}
