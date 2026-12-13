/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.ui.main.settings.behavior.editor

import android.content.Context
import android.content.DialogInterface
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.menu.MenuBuilder
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.input.action.TextProcessingAction
import org.fcitx.fcitx5.android.input.config.ButtonsLayoutConfig
import org.fcitx.fcitx5.android.input.config.ConfigProvider
import org.fcitx.fcitx5.android.input.config.ConfigProviders
import org.fcitx.fcitx5.android.input.config.ConfigurableButton
import org.fcitx.fcitx5.android.input.voice.js.JsServiceModeBinding
import org.fcitx.fcitx5.android.input.voice.js.JsVoicePluginMeta
import org.fcitx.fcitx5.android.input.voice.js.JsVoicePluginRecord
import org.fcitx.fcitx5.android.input.voice.js.JsVoicePluginStore
import org.fcitx.fcitx5.android.input.voice.js.JsVoiceProviders
import org.fcitx.fcitx5.android.input.voice.js.JsVoiceServices
import org.fcitx.fcitx5.android.ui.common.WrappingActionRow
import org.fcitx.fcitx5.android.ui.main.settings.behavior.ButtonsCustomizerActivity
import org.fcitx.fcitx5.android.ui.main.settings.behavior.ButtonsCustomizerActivity.ListItem
import org.fcitx.fcitx5.android.ui.main.settings.behavior.ButtonsCustomizerActivity.Section
import org.fcitx.fcitx5.android.utils.Locales
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowPopupMenu
import org.robolectric.util.ReflectionHelpers

/** Exercise settings cards, add menus and Save; the picker never writes the toolbar itself. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN", application = FcitxApplication::class,
    shadows = [EditorApplicationShadow::class])
class ButtonsCustomizerTextModeTest {
    private val pluginId = "toolbar-text-mode-fixture"
    private val providerId = "js:" + pluginId
    private val serviceId = "text.assist"
    private val pluginLabel = "工具栏模式夹具"
    private val controllers = mutableListOf<ActivityController<ButtonsCustomizerActivity>>()
    private lateinit var originalProvider: ConfigProvider
    private lateinit var file: File
    private var originalMode: String? = null
    private val preferences get() = RuntimeEnvironment.getApplication()
        .getSharedPreferences("js_text_processing", Context.MODE_PRIVATE)

    @Before fun installFixture() {
        originalMode = preferences.getString("mode", null)
        preferences.edit().putString("mode", command("english")).commit()
        val source = """
            foxy.plugin.register({id:'toolbar-text-mode-fixture',name:'工具栏模式夹具',version:'1',hosts:[],features:[]});
            foxy.service.register({id:'text.assist',version:1,label:'文字处理',
              input:{type:'object',properties:{text:{type:'string'}},required:['text']},
              output:{type:'object',properties:{text:{type:'string'}},required:['text']},
              inputModes:[{id:'polish',label:'润色'},{id:'english',label:'英语'}],
              handle:function(c){return {text:c.input.text};}});
        """.trimIndent()
        val meta = JsVoicePluginMeta(pluginId, pluginLabel, "1", emptyList(), emptyList(), emptyList())
        assertTrue(JsVoicePluginStore.save(JsVoicePluginRecord(meta, pluginId + ".js", 1), source))
        JsVoiceProviders.reload()
        val descriptors = runBlocking { withTimeout(15_000L) { JsVoiceServices.catalog(Locales.uiLanguageTag) } }
        assertEquals(listOf("polish", "english"), descriptors.single {
            it.pluginId == providerId && it.serviceId == serviceId
        }.inputModes!!.map { it.id })
        file = File(RuntimeEnvironment.getApplication().filesDir, "toolbar-text-mode-test/ButtonsLayout.json")
        file.parentFile!!.mkdirs()
        file.writeText(Json.encodeToString(ButtonsLayoutConfig.default().copy(
            kawaiiBarButtons = emptyList(), statusAreaButtons = emptyList(),
        )))
        originalProvider = ConfigProviders.provider
        ConfigProviders.provider = object : ConfigProvider {
            override fun textKeyboardLayoutFile(): File? = null
            override fun textKeyboardLayoutJson() = JsonObject(emptyMap())
            override fun popupPresetFile(): File? = null
            override fun fontsetFile(): File? = null
            override fun buttonsLayoutConfigFile() = file
            override fun writeFontsetPathMap(pathMap: Map<String, List<String>>): Result<File> =
                Result.failure(UnsupportedOperationException())
        }
    }

    @After fun restoreFixture() {
        ShadowPopupMenu.getLatestPopupMenu()?.dismiss()
        ShadowDialog.getShownDialogs().filter { it.isShowing }.forEach { it.dismiss() }
        controllers.reversed().forEach { it.pause().stop().destroy() }
        if (::originalProvider.isInitialized) ConfigProviders.provider = originalProvider
        preferences.edit().apply {
            if (originalMode == null) remove("mode") else putString("mode", originalMode)
        }.commit()
        JsVoicePluginStore.delete(pluginId)
        JsVoiceProviders.reload()
    }

    @Test fun toolbarPlusSelectionChangesOnlyDraftUntilSaveAndReopensTheFullTarget() =
        assertPlusSelectionPersistsOnlyOnSave(Section.KawaiiBar)

    @Test fun statusAreaPlusSelectionChangesOnlyDraftUntilSaveAndReopensTheFullTarget() =
        assertPlusSelectionPersistsOnlyOnSave(Section.StatusArea)

    @Test fun cancellingEitherPlusPickerDoesNotInsertEvenTheGenericButtonOrDirtyThePage() {
        for (section in listOf(Section.KawaiiBar, Section.StatusArea)) {
            val activity = open()
            val menu = saveMenu(activity)
            val before = items(activity).toList()
            val bytes = file.readText()
            val picker = plusPicker(activity, section)
            assertSharedPicker(picker)
            assertEquals(before, items(activity))
            assertFalse(menu.getItem(0).isEnabled)
            if (section == Section.KawaiiBar) picker.cancel()
            else picker.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(picker.isShowing)
            assertEquals(before, items(activity))
            assertEquals(bytes, file.readText())
            assertFalse(menu.getItem(0).isEnabled)
            assertEquals(command("english"), preferences.getString("mode", null))
        }
    }

    @Test fun availableCardRequiresSectionConfirmationAndCancellingTheSectionDoesNotInsert() {
        val activity = open()
        val menu = saveMenu(activity)
        val before = items(activity).toList()
        val bytes = file.readText()
        card(activity) { it is ListItem.AddButtonItem && it.buttonDef.id == TextProcessingAction.id }.performClick()
        val picker = awaitPicker()
        assertSharedPicker(picker)
        modeButton(picker, "polish").performClick()
        assertFalse(picker.isShowing)
        val section = ShadowDialog.getLatestDialog() as AlertDialog
        assertNotSame(picker, section)
        assertEquals(listOf(activity.getString(R.string.kawaii_bar_section),
            activity.getString(R.string.status_area_section)), (0 until section.listView.adapter.count)
            .map { section.listView.adapter.getItem(it).toString() })
        assertEquals(before, items(activity))
        assertEquals(bytes, file.readText())
        section.cancel()
        assertEquals(before, items(activity))
        assertFalse(menu.getItem(0).isEnabled)
        assertEquals(bytes, file.readText())
    }

    @Test fun genericChoiceIsAnUnboundDraftAndDoesNotChangeTheRuntimeRememberedMode() {
        val activity = open()
        val menu = saveMenu(activity)
        val bytes = file.readText()
        val picker = plusPicker(activity, Section.KawaiiBar)
        val generic = descendants(picker.window!!.decorView).filterIsInstance<MaterialButton>()
            .single { it.tag == TextProcessingAction.id }
        generic.performClick()
        val added = buttons(activity).single { it.button.id == TextProcessingAction.id }
        assertEquals(ConfigurableButton(TextProcessingAction.id), added.button)
        assertEquals(Section.KawaiiBar, added.section)
        assertEquals(bytes, file.readText())
        assertTrue(menu.getItem(0).isEnabled)
        assertEquals(command("english"), preferences.getString("mode", null))
    }

    @Test fun reopeningTheAddPickerFiltersTheDraftTargetBeforeAnythingHasBeenSaved() {
        val activity = open()
        val bytes = file.readText()
        modeButton(plusPicker(activity, Section.KawaiiBar), "polish").performClick()
        val second = plusPicker(activity, Section.StatusArea)
        val targets = descendants(second.window!!.decorView).filterIsInstance<MaterialButton>().map { it.tag }
        assertFalse(targets.contains(target("polish")))
        assertTrue(targets.contains(target("english")))
        assertTrue(targets.contains(TextProcessingAction.id))
        assertEquals(1, buttons(activity).count { it.button.id == command("polish") })
        assertEquals(bytes, file.readText())
        second.cancel()
    }

    private fun assertPlusSelectionPersistsOnlyOnSave(section: Section) {
        val activity = open()
        val menu = saveMenu(activity)
        val bytes = file.readText()
        val before = items(activity).toList()
        val picker = plusPicker(activity, section)
        assertSharedPicker(picker)
        assertEquals(before, items(activity))
        assertEquals(bytes, file.readText())
        val choice = modeButton(picker, "polish")
        assertEquals("润色", choice.text.toString())
        choice.performClick()
        assertFalse(picker.isShowing)
        val added = buttons(activity).single { it.button.id == command("polish") }
        assertEquals(section, added.section)
        assertEquals(ConfigurableButton(command("polish"), label = "润色 · " + pluginLabel), added.button)
        assertEquals(target("polish"), JsServiceModeBinding.decode(added.button.id))
        assertFalse(buttons(activity).any { it.button.id == TextProcessingAction.id })
        assertEquals(bytes, file.readText())
        assertEquals(command("english"), preferences.getString("mode", null))
        assertTrue(menu.getItem(0).isEnabled)
        assertTrue(activity.onOptionsItemSelected(menu.getItem(0)))
        assertNotEquals(bytes, file.readText())
        assertFalse(menu.getItem(0).isEnabled)
        val saved = Json.decodeFromString<ButtonsLayoutConfig>(file.readText())
        val savedButtons = if (section == Section.KawaiiBar) saved.kawaiiBarButtons else saved.statusAreaButtons
        assertEquals(listOf(added.button), savedButtons.filter { it.id == command("polish") })
        assertEquals(target("polish"), JsServiceModeBinding.decode(savedButtons.single { it.id == command("polish") }.id))
        val reopened = buttons(open()).single { it.button.id == command("polish") }
        assertEquals(added, reopened)
    }

    private fun open() = Robolectric.buildActivity(ButtonsCustomizerActivity::class.java)
        .setup().also { controllers += it }.get()

    private fun items(activity: ButtonsCustomizerActivity): List<ListItem> = ReflectionHelpers.getField(activity, "items")
    private fun buttons(activity: ButtonsCustomizerActivity) = items(activity).filterIsInstance<ListItem.ButtonItem>()
    private fun saveMenu(activity: ButtonsCustomizerActivity) = MenuBuilder(activity).also {
        activity.onCreateOptionsMenu(it)
        assertFalse(it.getItem(0).isEnabled)
    }

    private fun card(activity: ButtonsCustomizerActivity, predicate: (ListItem) -> Boolean): View {
        val position = items(activity).indexOfFirst(predicate)
        assertTrue("The actual settings row must be available", position >= 0)
        val recycler = ReflectionHelpers.callInstanceMethod<RecyclerView>(activity, "getRecyclerView")
        recycler.scrollToPosition(position)
        val root = activity.window.decorView
        root.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 1080, 2400)
        shadowOf(Looper.getMainLooper()).idle()
        val holder = recycler.findViewHolderForAdapterPosition(position)
        assertNotNull("The actual add control must have a bound view", holder)
        return holder!!.itemView
    }

    private fun plusPicker(activity: ButtonsCustomizerActivity, section: Section): AlertDialog {
        card(activity) { if (section == Section.KawaiiBar) it is ListItem.AddButtonPlaceholder
            else it is ListItem.StatusAreaAddButtonPlaceholder }.performClick()
        val popup = requireNotNull(ShadowPopupMenu.getLatestPopupMenu())
        val entry = (0 until popup.menu.size()).map { popup.menu.getItem(it) }
            .single { it.title == activity.getString(R.string.js_text_service) }
        assertTrue(shadowOf(popup).onMenuItemClickListener.onMenuItemClick(entry))
        popup.dismiss()
        return awaitPicker()
    }

    private fun awaitPicker(): AlertDialog = runBlocking {
        withTimeout(10_000L) {
            var picker: AlertDialog? = null
            while (picker == null) {
                shadowOf(Looper.getMainLooper()).idle()
                picker = (ShadowDialog.getLatestDialog() as? AlertDialog)?.takeIf { dialog ->
                    dialog.isShowing && descendants(dialog.window!!.decorView).any {
                        (it.tag as? JsServiceModeBinding.Target)?.pluginId == providerId
                    }
                }
                if (picker == null) delay(1)
            }
            requireNotNull(picker)
        }
    }

    private fun assertSharedPicker(dialog: AlertDialog) {
        assertTrue(dialog.isShowing)
        assertNull("Grouped mode choices must replace the old list dialog", dialog.listView)
        assertTrue(descendants(dialog.window!!.decorView).any { it is WrappingActionRow })
        assertEquals(2, descendants(dialog.window!!.decorView).filterIsInstance<MaterialButton>()
            .count { (it.tag as? JsServiceModeBinding.Target)?.pluginId == providerId })
    }
    private fun modeButton(dialog: AlertDialog, mode: String) = descendants(dialog.window!!.decorView)
        .filterIsInstance<MaterialButton>().single { it.tag == target(mode) }
    private fun target(mode: String) = JsServiceModeBinding.Target(providerId, serviceId, mode)
    private fun command(mode: String) = requireNotNull(JsServiceModeBinding.encode(providerId, serviceId, mode))
    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
}
