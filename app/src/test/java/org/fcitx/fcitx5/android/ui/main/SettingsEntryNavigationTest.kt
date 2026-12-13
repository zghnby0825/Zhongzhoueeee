/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.ui.main

import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.Looper
import android.os.UserManager
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.menu.MenuItemImpl
import androidx.navigation.fragment.NavHostFragment
import androidx.navigation.fragment.findNavController
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.preference.PreferenceManager
import androidx.preference.SwitchPreferenceCompat
import com.google.android.material.appbar.MaterialToolbar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.DirectRimeConfig
import org.fcitx.fcitx5.android.core.FcitxAPI
import org.fcitx.fcitx5.android.core.RawConfig
import org.fcitx.fcitx5.android.daemon.FcitxConnection
import org.fcitx.fcitx5.android.testing.FcitxDaemonTestDelegate
import org.fcitx.fcitx5.android.testing.FcitxDaemonTestShadow
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.input.keyboard.StrokeGestureSensitivityLevel
import org.fcitx.fcitx5.android.ui.main.modified.MyListPreferenceDialogFragment
import org.fcitx.fcitx5.android.ui.main.settings.behavior.KeyboardGroupFragment
import org.fcitx.fcitx5.android.ui.main.settings.behavior.AdvancedSettingsFragment
import org.fcitx.fcitx5.android.ui.main.settings.behavior.DataBackupFragment
import org.fcitx.fcitx5.android.ui.main.settings.behavior.RimeSchemeUpdatesFragment
import org.fcitx.fcitx5.android.ui.main.settings.group.SettingsGroupFragment
import org.fcitx.fcitx5.android.ui.main.settings.im.InputMethodConfigFragment
import org.fcitx.fcitx5.android.ui.main.settings.behavior.webdav.WebDavSyncActivity
import org.fcitx.fcitx5.android.ui.main.settings.im.RimeEngineManagerActivity
import org.fcitx.fcitx5.android.ui.main.settings.voice.JsVoicePluginsActivity
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.fcitx.fcitx5.android.ui.main.settings.search.SettingsSearchIndex
import org.fcitx.fcitx5.android.ui.main.settings.SettingsRoute
import org.fcitx.fcitx5.android.utils.Const
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 35], application = FcitxApplication::class,
    shadows = [EditorApplicationShadow::class, FcitxDaemonTestShadow::class])
class SettingsEntryNavigationTest {
    private var originalAppPrefs: AppPrefs? = null
    private lateinit var navigationStorage: SharedPreferences

    @Before fun prepareDaemon() {
        val application = RuntimeEnvironment.getApplication()
        originalAppPrefs = AppPrefs.getInstance()
        // The editor shadow binds AppPrefs to editor-test, but real preference widgets use the
        // default file. Rebind only this test to the same storage used by PreferenceManager.
        val storageContext = if (Build.VERSION.SDK_INT >= 24 &&
            !application.getSystemService(UserManager::class.java).isUserUnlocked) {
            application.createDeviceProtectedStorageContext()
        } else application
        navigationStorage = PreferenceManager.getDefaultSharedPreferences(storageContext)
        ReflectionHelpers.setStaticField(AppPrefs::class.java, "instance", null)
        AppPrefs.init(navigationStorage)
        FcitxDaemonTestShadow.install(SettingsNavigationDaemonDelegate())
    }

    @After fun resetDaemon() {
        try {
            if (::navigationStorage.isInitialized) {
                val current = AppPrefs.getInstance()
                val listener = ReflectionHelpers.getField<SharedPreferences.OnSharedPreferenceChangeListener>(
                    current, "onSharedPreferenceChangeListener")
                navigationStorage.unregisterOnSharedPreferenceChangeListener(listener)
            }
        } finally {
            originalAppPrefs?.let { ReflectionHelpers.setStaticField(AppPrefs::class.java, "instance", it) }
            FcitxDaemonTestShadow.reset()
        }
    }

    private fun page(block: (MainActivity, () -> PreferenceFragmentCompat) -> Unit) {
        // STARTED is enough to navigate; About's foreground release check is outside this test.
        val controller = Robolectric.buildActivity(MainActivity::class.java, Intent()).create().start().visible()
        try {
            val activity = controller.get()
            val nav = activity.supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as NavHostFragment
            fun current(): PreferenceFragmentCompat {
                nav.childFragmentManager.executePendingTransactions()
                return nav.childFragmentManager.primaryNavigationFragment as PreferenceFragmentCompat
            }
            block(activity, ::current)
        } finally { controller.stop().destroy() }
    }

    private fun PreferenceGroup.entries(): List<Preference> = (0 until preferenceCount).map(::getPreference)
    private fun PreferenceGroup.find(title: CharSequence): Preference = entries().firstOrNull { it.title == title }
        ?: entries().filterIsInstance<PreferenceGroup>().firstNotNullOfOrNull { group ->
            runCatching { group.find(title) }.getOrNull()
        } ?: error("Missing preference: $title")

    @Test fun freshBehaviorPageDefaultsToMediumAndDoesNotExposeDistances() = page { activity, current ->
        val preferences = AppPrefs.getInstance().keyboard
        val key = preferences.strokeGestureSensitivity.key
        val storage = preferences.strokeGestureSensitivity.sharedPreferences
        val previous = storage.all[key]
        try {
            assertTrue(storage.edit().remove(key).commit())
            assertEquals(StrokeGestureSensitivityLevel.MEDIUM, preferences.strokeGestureSensitivity.getValue())
            val host = activity.supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as NavHostFragment
            host.navController.navigate(SettingsRoute.KeyboardGroup(KeyboardGroupFragment.GROUP_BEHAVIOR))
            val sensitivity = requireNotNull((current() as KeyboardGroupFragment)
                .findPreference<ListPreference>(key))
            assertEquals("MEDIUM", sensitivity.value)
            assertEquals(listOf("低", "中", "高"), sensitivity.entries.toList())
            assertEquals("中", sensitivity.summary.toString())
            assertFalse(sensitivity.summary.toString().contains("dp"))
            assertFalse(sensitivity.summary.toString().any(Char::isDigit))
            assertNull(sensitivity.dialogMessage)
        } finally {
            val editor = storage.edit()
            when (previous) {
                null -> editor.remove(key)
                is String -> editor.putString(key, previous)
                else -> error("Unexpected sensitivity fixture type: ${previous.javaClass.simpleName}")
            }
            assertTrue(editor.commit())
        }
    }

    @Test fun behaviorPagePlacesSensitivityDirectlyBelowTheStrokeSwitchWithThreeChoices() = page { activity, current ->
        val preferences = AppPrefs.getInstance().keyboard
        val oldEnabled = preferences.strokeGestureEnabled.getValue()
        val oldSensitivity = preferences.strokeGestureSensitivity.getValue()
        try {
            preferences.strokeGestureEnabled.setValue(true)
            preferences.strokeGestureSensitivity.setValue(StrokeGestureSensitivityLevel.HIGH)
            val host = activity.supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as NavHostFragment
            host.navController.navigate(SettingsRoute.KeyboardGroup(KeyboardGroupFragment.GROUP_BEHAVIOR))
            val behavior = current() as KeyboardGroupFragment
            val entries = behavior.preferenceScreen.entries()
            val switchIndex = entries.indexOfFirst { it.key == preferences.strokeGestureEnabled.key }
            assertTrue(switchIndex >= 0)
            val sensitivity = entries[switchIndex + 1] as ListPreference
            assertEquals(preferences.strokeGestureSensitivity.key, sensitivity.key)
            assertSame(preferences.strokeGestureSensitivity.sharedPreferences, sensitivity.sharedPreferences)
            assertEquals(listOf("低", "中", "高"), sensitivity.entries.toList())
            assertEquals(listOf("LOW", "MEDIUM", "HIGH"), sensitivity.entryValues.toList())
            assertEquals(StrokeGestureSensitivityLevel.HIGH, preferences.strokeGestureSensitivity.getValue())
            assertEquals("HIGH", requireNotNull(sensitivity.sharedPreferences)
                .getString(preferences.strokeGestureSensitivity.key, null))
            assertTrue(sensitivity.isEnabled)
            val strokeSwitch = entries[switchIndex] as SwitchPreferenceCompat
            assertNull(strokeSwitch.summary)
            assertNull(sensitivity.dialogMessage)
            assertEquals("高", sensitivity.summary.toString())
        } finally {
            preferences.strokeGestureEnabled.setValue(oldEnabled)
            preferences.strokeGestureSensitivity.setValue(oldSensitivity)
        }
    }

    @Test fun sensitivityListDialogWritesThroughAndReopenedPageKeepsValueAfterToggling() = page { activity, current ->
        val preferences = AppPrefs.getInstance().keyboard
        val oldEnabled = preferences.strokeGestureEnabled.getValue()
        val oldSensitivity = preferences.strokeGestureSensitivity.getValue()
        val host = activity.supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as NavHostFragment
        fun openBehavior(): KeyboardGroupFragment {
            host.navController.navigate(SettingsRoute.KeyboardGroup(KeyboardGroupFragment.GROUP_BEHAVIOR))
            return current() as KeyboardGroupFragment
        }
        try {
            preferences.strokeGestureEnabled.setValue(true)
            preferences.strokeGestureSensitivity.setValue(StrokeGestureSensitivityLevel.MEDIUM)
            val behavior = openBehavior()
            val sensitivity = requireNotNull(behavior.findPreference<ListPreference>(preferences.strokeGestureSensitivity.key))
            assertSame(preferences.strokeGestureSensitivity.sharedPreferences, sensitivity.sharedPreferences)
            val dialogManager = behavior.parentFragmentManager
            val dialogTag = behavior.javaClass.name
            assertNull("A previous preference dialog must not block this click",
                dialogManager.findFragmentByTag(dialogTag))
            sensitivity.performClick()
            // MyPreferenceFragment uses the page's class name and commits show() asynchronously.
            // Finish this page's transaction; a global latest dialog may be null or unrelated.
            dialogManager.executePendingTransactions()
            shadowOf(Looper.getMainLooper()).idle()
            val dialogFragment = requireNotNull(dialogManager.findFragmentByTag(dialogTag)
                as? MyListPreferenceDialogFragment) { "Sensitivity list dialog was not created" }
            try {
                assertSame("The dialog must belong to the clicked sensitivity preference",
                    sensitivity, dialogFragment.preference)
                val dialog = requireNotNull(dialogFragment.dialog as? AlertDialog) {
                    "Sensitivity list dialog must create an AppCompat AlertDialog"
                }
                assertTrue("Sensitivity list dialog must be showing", dialog.isShowing)
                assertNull(sensitivity.dialogMessage)
                val messageView = dialog.findViewById<TextView>(android.R.id.message)
                assertTrue("Sensitivity choices must not show an explanation", messageView?.text.isNullOrEmpty())
                assertEquals(1, dialog.listView.checkedItemPosition)
                assertTrue("Selecting low sensitivity must be handled",
                    dialog.listView.performItemClick(null, 0, 0L))
                shadowOf(Looper.getMainLooper()).idle()
                dialogManager.executePendingTransactions()
                assertFalse("Selecting a choice must close the sensitivity dialog", dialog.isShowing)
                assertNull("The selected dialog must be removed", dialogManager.findFragmentByTag(dialogTag))
                assertEquals(StrokeGestureSensitivityLevel.LOW, preferences.strokeGestureSensitivity.getValue())
                assertEquals("LOW", requireNotNull(sensitivity.sharedPreferences)
                    .getString(preferences.strokeGestureSensitivity.key, null))
                assertEquals("LOW", sensitivity.value)
                assertEquals("低", sensitivity.summary.toString())
            } finally {
                dialogFragment.dismiss()
                dialogManager.executePendingTransactions()
                shadowOf(Looper.getMainLooper()).idle()
            }

            val switch = requireNotNull(behavior.findPreference<SwitchPreferenceCompat>(preferences.strokeGestureEnabled.key))
            switch.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(preferences.strokeGestureEnabled.getValue())
            assertFalse(sensitivity.isEnabled)
            assertEquals(StrokeGestureSensitivityLevel.LOW, preferences.strokeGestureSensitivity.getValue())
            switch.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(preferences.strokeGestureEnabled.getValue())
            assertTrue(sensitivity.isEnabled)
            assertEquals(StrokeGestureSensitivityLevel.LOW, preferences.strokeGestureSensitivity.getValue())

            assertTrue(host.navController.popBackStack())
            current()
            val reopened = requireNotNull(openBehavior()
                .findPreference<ListPreference>(preferences.strokeGestureSensitivity.key))
            assertNotSame(sensitivity, reopened)
            assertSame(preferences.strokeGestureSensitivity.sharedPreferences, reopened.sharedPreferences)
            assertEquals(StrokeGestureSensitivityLevel.LOW, preferences.strokeGestureSensitivity.getValue())
            assertEquals("LOW", requireNotNull(reopened.sharedPreferences)
                .getString(preferences.strokeGestureSensitivity.key, null))
            assertEquals("LOW", reopened.value)
            assertEquals("低", reopened.summary.toString())
            assertTrue(reopened.isEnabled)
        } finally {
            preferences.strokeGestureEnabled.setValue(oldEnabled)
            preferences.strokeGestureSensitivity.setValue(oldSensitivity)
        }
    }

    @Test fun homeHasOnlyTheKeyboardTestActionAndAboutIsTheLastMoreEntry() = page { activity, current ->
        val home = current() as MainFragment
        val menu = home.requireView().findViewById<MaterialToolbar>(R.id.toolbar).menu
        assertEquals(1, menu.size())
        val testInput = menu.getItem(0)
        assertEquals(R.id.keyboard_test_entry, testInput.itemId)
        assertTrue(testInput.isVisible && testInput.isEnabled)
        assertTrue((testInput as MenuItemImpl).requiresActionButton())
        val more = home.preferenceScreen.find(activity.getString(R.string.settings_home_category_more)) as PreferenceGroup
        assertEquals(activity.getString(R.string.about), more.entries().last().title)
        assertFalse(more.entries().any { it.title == activity.getString(R.string.faq) || it.title == activity.getString(R.string.developer) })
    }

    @Test fun aboutOpensFromHomeAndFaqFollowsTheGuideAndOpensItsUrl() = page { activity, current ->
        val home = current()
        home.preferenceScreen.find(activity.getString(R.string.about)).performClick()
        val about = current() as AboutFragment
        val entries = about.preferenceScreen.entries()
        val guide = entries.indexOfFirst { it.title == activity.getString(R.string.direct_rime_about_guide) }
        val faq = entries[guide + 1]
        assertEquals(activity.getString(R.string.faq), faq.title)
        faq.performClick()
        val intent = shadowOf(activity).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(Const.faqUrl, intent.data.toString())
        val indexed = SettingsSearchIndex.entries(activity).single { it.titleRes == R.string.faq }
        assertEquals(SettingsRoute.About, indexed.route)
        assertEquals(listOf(R.string.about), indexed.pathRes)
    }

    @Test fun jsPluginSettingsOpensTheSameManagerFromConvenienceAndVoice() = page { activity, current ->
        current().preferenceScreen.find(activity.getString(R.string.settings_group_convenience)).performClick()
        val convenience = current() as SettingsGroupFragment
        convenience.preferenceScreen.find(activity.getString(R.string.js_voice_plugins_title)).performClick()
        val shortcut = shadowOf(activity).nextStartedActivity
        assertEquals(JsVoicePluginsActivity::class.java.name, shortcut.component?.className)
        assertTrue(convenience.findNavController().popBackStack())
        current().preferenceScreen.find(activity.getString(R.string.settings_group_input)).performClick()
        current().preferenceScreen.find(activity.getString(R.string.keyboard_category_voice)).performClick()
        current().preferenceScreen.find(activity.getString(R.string.js_voice_plugins_title)).performClick()
        val original = shadowOf(activity).nextStartedActivity
        assertEquals(shortcut.component, original.component)
        val indexed = SettingsSearchIndex.entries(activity).single { it.titleRes == R.string.js_voice_plugins_title }
        assertEquals(JsVoicePluginsActivity::class.java, indexed.activityClass)
        assertEquals(listOf(R.string.settings_search_group_android, R.string.settings_group_convenience), indexed.pathRes)
    }

    @Test fun developerOpensFromAdvanced() = page { activity, current ->
        current().preferenceScreen.find(activity.getString(R.string.settings_group_advanced)).performClick()
        val advanced = current() as AdvancedSettingsFragment
        advanced.preferenceScreen.find(activity.getString(R.string.developer)).performClick()
        assertTrue(current() is DeveloperFragment)
    }

    @Test fun customSchemeUpdateImmediatelyFollowsWanxiangInTheSameGroup() = page { activity, current ->
        val rimeEngine = current().preferenceScreen.find(activity.getString(R.string.settings_home_category_rime_engine)) as PreferenceGroup
        assertEquals(
            listOf(
                activity.getString(R.string.rime_settings),
                activity.getString(R.string.wanxiang_group)
            ),
            rimeEngine.entries().map { it.title }
        )
        rimeEngine.find(activity.getString(R.string.wanxiang_group)).performClick()
        val group = current() as RimeSchemeUpdatesFragment
        assertEquals(listOf(activity.getString(R.string.wanxiang_update), activity.getString(R.string.scheme_update_title)), group.preferenceScreen.entries().map { it.title })
        group.preferenceScreen.entries()[1].performClick()
        assertEquals(org.fcitx.fcitx5.android.ui.main.rimeupdate.RimeSchemeUpdateActivity::class.java.name,
            shadowOf(activity).nextStartedActivity.component?.className)
        val indexed = SettingsSearchIndex.entries(activity).single { it.titleRes == R.string.scheme_update_title }
        assertEquals(org.fcitx.fcitx5.android.ui.main.rimeupdate.RimeSchemeUpdateActivity::class.java, indexed.activityClass)
    }

    @Test fun engineSettingsGroupPrecedesDailyAdjustments() = page { activity, current ->
        val categories = current().preferenceScreen.entries().filterIsInstance<PreferenceGroup>()
        assertEquals(activity.getString(R.string.settings_home_category_rime_engine), categories.first().title)
        assertEquals(activity.getString(R.string.settings_home_category_daily), categories[1].title)
    }

    private fun rimePage(raw: RawConfig, block: (MainActivity, InputMethodConfigFragment) -> Unit) {
        val api = Proxy.newProxyInstance(FcitxAPI::class.java.classLoader, arrayOf(FcitxAPI::class.java)) { _, method, args ->
            when (method.name) {
                "getImConfig" -> {
                    assertEquals("rime", args!![0])
                    raw
                }
                else -> error("Unexpected engine read: ${method.name}")
            }
        } as FcitxAPI
        FcitxDaemonTestShadow.install(SettingsNavigationDaemonDelegate(api))
        page { activity, current ->
            current().preferenceScreen.find(activity.getString(R.string.rime_settings)).performClick()
            val rime = current() as InputMethodConfigFragment
            shadowOf(Looper.getMainLooper()).idle()
            block(activity, rime)
        }
    }

    @Test fun engineVariantsOpensFromRimeSettingsWhenConfigurationIsUnavailable() = rimePage(RawConfig()) { activity, rime ->
        val variants = rime.preferenceScreen.findPreference<Preference>("rime_engine_variants")!!
        assertSame(variants, rime.preferenceScreen.entries().first())
        rime.preferenceScreen.find(activity.getString(R.string.direct_rime_config_unavailable))
        variants.performClick()
        assertEquals(RimeEngineManagerActivity::class.java.name, shadowOf(activity).nextStartedActivity.component?.className)
    }

    @Test fun engineVariantsRemainsReachableWhenConfigurationProtocolIsNewer() {
        val raw = RawConfig(arrayOf(
            RawConfig("cfg", emptyArray()),
            RawConfig("desc", arrayOf(RawConfig("External", "fcitx://test?app_proto=999")))
        ))
        rimePage(raw) { activity, rime ->
            assertEquals(activity.getString(R.string.rime_engine_variants_title), rime.preferenceScreen.entries().first().title)
            rime.preferenceScreen.find(activity.getString(R.string.config_protocol_not_supported_title))
            rime.preferenceScreen.findPreference<Preference>("rime_engine_variants")!!.performClick()
            assertEquals(RimeEngineManagerActivity::class.java.name, shadowOf(activity).nextStartedActivity.component?.className)
        }
    }

    @Test fun engineVariantsPrecedesNativeSettingsAndPasswordSwitch() {
        val raw = RawConfig(arrayOf(
            RawConfig("cfg", arrayOf(RawConfig("NativeOption", false))),
            RawConfig("desc", arrayOf(RawConfig("Rime", arrayOf(RawConfig("NativeOption", arrayOf(
                RawConfig("Type", "Boolean"), RawConfig("Description", "Engine option")
            ))))))
        ))
        rimePage(raw) { activity, rime ->
            assertEquals(listOf(activity.getString(R.string.rime_engine_variants_title),
                activity.getString(R.string.rime_assistant_title), "Engine option",
                activity.getString(R.string.use_single_rime_session),
                activity.getString(R.string.allow_ime_in_password_fields)),
                rime.preferenceScreen.entries().map { it.title })
            assertNull(rime.preferenceScreen.findPreference<Preference>("webdav_sync"))
        }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun rimeSettingsUseSimplifiedChineseWithEnglishSystemLanguage() {
        val descriptor = DirectRimeConfig(RuntimeEnvironment.getApplication()).describe()
        rimePage(descriptor) { _, rime ->
            val screen = rime.preferenceScreen
            assertEquals("中州韵引擎设置", rime.getPageTitle())
            listOf("启用的输入方案", "用户数据目录", "数据目录管理", "导入中州韵方案 ZIP",
                "重新部署", "同步用户词典").forEach { screen.find(it) }
            val preedit = screen.find("编辑器内预编辑") as ListPreference
            assertEquals(listOf("不显示", "编码", "候选预览"), preedit.entries.toList())
            assertEquals(listOf("No", "ComposingText", "CommitPreview"), preedit.entryValues.toList())
        }
    }

    @Test fun webDavSyncEntryLivesUnderDataBackupAndSearchUsesThatPath() = page { activity, current ->
        current().preferenceScreen.find(activity.getString(R.string.settings_group_data)).performClick()
        val backup = current() as DataBackupFragment
        val categories = backup.preferenceScreen.entries().filterIsInstance<PreferenceGroup>()
        assertEquals(activity.getString(R.string.webdav_sync_category), categories.last().title)
        val webdav = backup.preferenceScreen.findPreference<Preference>("webdav_sync")!!
        assertEquals(activity.getString(R.string.webdav_sync_title), webdav.title)
        webdav.performClick()
        assertEquals(WebDavSyncActivity::class.java.name,
            shadowOf(activity).nextStartedActivity.component?.className)

        val indexed = SettingsSearchIndex.entries(activity).single { it.titleRes == R.string.webdav_sync_title }
        assertEquals(WebDavSyncActivity::class.java, indexed.activityClass)
        assertEquals(
            listOf(R.string.settings_search_group_android, R.string.settings_group_data, R.string.webdav_sync_category),
            indexed.pathRes
        )
    }

    @Test fun engineSearchKeepsDirectActivityAndUsesRimeSettingsBreadcrumb() = page { activity, _ ->
        val entries = SettingsSearchIndex.entries(activity)
        val variants = entries.single { it.titleRes == R.string.rime_engine_variants_title }
        val breadcrumb = listOf(R.string.settings_search_group_android,
            R.string.settings_home_category_rime_engine, R.string.rime_settings)
        assertEquals(breadcrumb, variants.pathRes)
        assertEquals(RimeEngineManagerActivity::class.java, variants.activityClass)
        assertNull(variants.route)
        assertEquals(breadcrumb, entries.single { it.titleRes == R.string.allow_ime_in_password_fields }.pathRes)
    }

    @Test fun inputStatisticsIsLastInConvenienceAndSearchUsesThatBreadcrumb() = page { activity, current ->
        current().preferenceScreen.find(activity.getString(R.string.settings_group_convenience)).performClick()
        val convenience = current()
        assertEquals(activity.getString(R.string.stats_title), convenience.preferenceScreen.entries().last().title)
        convenience.preferenceScreen.find(activity.getString(R.string.stats_title)).performClick()
        assertEquals(org.fcitx.fcitx5.android.ui.main.stats.InputStatsActivity::class.java.name,
            shadowOf(activity).nextStartedActivity.component?.className)
        assertTrue(convenience.findNavController().popBackStack())
        current().preferenceScreen.find(activity.getString(R.string.settings_group_input)).performClick()
        assertTrue(runCatching { current().preferenceScreen.find(activity.getString(R.string.stats_title)) }.isFailure)
        val indexed = SettingsSearchIndex.entries(activity).single { it.titleRes == R.string.stats_title }
        assertEquals(listOf(R.string.settings_search_group_android, R.string.settings_group_convenience), indexed.pathRes)
        assertEquals(org.fcitx.fcitx5.android.ui.main.stats.InputStatsActivity::class.java, indexed.activityClass)
    }
}

/** Navigation and entry placement do not require starting a native input engine. */
private class SettingsNavigationDaemonDelegate(private val api: FcitxAPI? = null) : FcitxDaemonTestDelegate {
    override fun connect(name: String): FcitxConnection = object : FcitxConnection {
        override fun <T> runImmediately(block: org.fcitx.fcitx5.android.core.FcitxImmediateState.() -> T): T = error("Unexpected engine read")
        override suspend fun <T> runOnReady(block: suspend FcitxAPI.() -> T): T = api?.let { block(it) } ?: awaitCancellation()
        override fun runIfReady(block: suspend FcitxAPI.() -> Unit) {}
        override val lifecycleScope = CoroutineScope(Dispatchers.Unconfined)
    }
    override fun disconnect(name: String) {}
}
