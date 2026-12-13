/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.action

import android.content.Context
import android.view.View
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.daemon.FcitxConnection
import org.fcitx.fcitx5.android.data.prefs.SettingsUiPreferences
import org.fcitx.fcitx5.android.input.FcitxInputMethodService
import org.fcitx.fcitx5.android.input.voice.js.JsServiceModeBinding
import org.fcitx.fcitx5.android.input.voice.js.JsTextProcessing
import org.fcitx.fcitx5.android.input.wm.InputWindowManager

/** Generic mode selector and the last selected mode's capture/processing/preview toggle. */
data object TextProcessingAction : ButtonAction() {
    override val id = "text_processing"
    override val defaultIcon = R.drawable.ic_auto_awesome_24
    override val defaultLabelRes = R.string.js_text_service
    override val iconSlot = "toolbar.ai_assistant"
    override val hasLongPress = true

    override fun execute(context: Context, service: FcitxInputMethodService, fcitx: FcitxConnection,
        windowManager: InputWindowManager, view: View?, onActionComplete: (() -> Unit)?) {
        JsTextProcessing.toggle(service)
        onActionComplete?.invoke()
    }

    override fun isActive(service: FcitxInputMethodService): Boolean = JsTextProcessing.isActive(service)

    override fun onLongPress(context: Context, service: FcitxInputMethodService, fcitx: FcitxConnection,
        windowManager: InputWindowManager, view: View) = showTextProcessingMenu(service)
}

/** One exact provider/service/mode; the action is resolved against the current source at use time. */
internal data class JsServiceModeButtonAction(val target: JsServiceModeBinding.Target) : ButtonAction() {
    override val id = requireNotNull(JsServiceModeBinding.encode(target.pluginId, target.serviceId, target.modeId))
    override val defaultIcon = TextProcessingAction.defaultIcon
    override val defaultLabelRes = R.string.js_text_service
    override val iconSlot = TextProcessingAction.iconSlot
    override val hasLongPress = true
    private val processingTarget get() = JsTextProcessing.Target(target.pluginId, target.serviceId, target.modeId)

    override fun execute(context: Context, service: FcitxInputMethodService, fcitx: FcitxConnection,
        windowManager: InputWindowManager, view: View?, onActionComplete: (() -> Unit)?) {
        JsTextProcessing.toggle(service, processingTarget)
        onActionComplete?.invoke()
    }

    override fun isActive(service: FcitxInputMethodService): Boolean =
        JsTextProcessing.state(service, processingTarget) != JsTextProcessing.State.Idle

    override fun onLongPress(context: Context, service: FcitxInputMethodService, fcitx: FcitxConnection,
        windowManager: InputWindowManager, view: View) = showTextProcessingMenu(service)
}

private fun showTextProcessingMenu(service: FcitxInputMethodService) {
    val editor = service.editorSession.capture() ?: return
    val connection = service.applicationInputConnection ?: return
    val version = JsTextProcessing.changes.value
    val state = JsTextProcessing.state(service)
    val actions = buildList<Pair<Int, () -> Unit>> {
        add(R.string.js_text_service_choose to { JsTextProcessing.chooseMode(service) })
        if (state != JsTextProcessing.State.Idle) {
            add(R.string.js_text_service_keep_original to { JsTextProcessing.cancel(service); Unit })
        }
        if (state == JsTextProcessing.State.Preview) {
            add(R.string.js_text_service_insert_result to { JsTextProcessing.confirm(service); Unit })
        }
    }
    // The single idle action is just an unnecessary extra step before the real choices.
    if (actions.size == 1) {
        actions.single().second()
        return
    }
    val context = SettingsUiPreferences.themedContext(service, SettingsUiPreferences.read(service))
    service.showDialog(MaterialAlertDialogBuilder(context)
        .setTitle(JsTextProcessing.statusLabel(service) ?: service.getString(R.string.js_text_service))
        .setItems(actions.map { service.getString(it.first) }.toTypedArray()) { _, index ->
            if (editor.isCurrent() && service.applicationInputConnection === connection &&
                version == JsTextProcessing.changes.value) actions[index].second()
        }
        .setNegativeButton(android.R.string.cancel, null)
        .create())
}
