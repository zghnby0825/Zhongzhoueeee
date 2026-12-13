/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import android.content.Context
import android.view.inputmethod.InputConnection
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Collections
import java.util.WeakHashMap
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.FcitxAPI
import org.fcitx.fcitx5.android.core.FcitxEvent
import org.fcitx.fcitx5.android.core.FcitxKeyMapping
import org.fcitx.fcitx5.android.core.FormattedText
import org.fcitx.fcitx5.android.core.Key
import org.fcitx.fcitx5.android.core.KeyCodec
import org.fcitx.fcitx5.android.core.KeyState
import org.fcitx.fcitx5.android.core.KeyStates
import org.fcitx.fcitx5.android.core.KeySym
import org.fcitx.fcitx5.android.core.TextFormatFlag
import org.fcitx.fcitx5.android.core.editorUnicode
import org.fcitx.fcitx5.android.data.prefs.SettingsUiPreferences
import org.fcitx.fcitx5.android.input.EditorSessionTracker
import org.fcitx.fcitx5.android.input.FcitxInputMethodService
import org.fcitx.fcitx5.android.utils.Locales
import org.fcitx.fcitx5.android.utils.toast
import kotlin.coroutines.resume

/** Native inputModes need the user's mode choice, never an App's editor permission. */
internal object JsTextProcessing {
    enum class State { Idle, Capturing, Processing, Preview }
    data class Target(val pluginId: String, val serviceId: String, val modeId: String) {
        val command: String get() = requireNotNull(JsServiceModeBinding.encode(pluginId, serviceId, modeId))
    }
    private val updates = MutableStateFlow(0L)
    val changes: StateFlow<Long> = updates.asStateFlow()
    private val controllers = Collections.newSetFromMap(WeakHashMap<JsTextProcessingController, Boolean>())
    internal fun register(controller: JsTextProcessingController) { synchronized(controllers) { controllers += controller } }
    internal fun changed() { updates.value += 1 }
    private fun invalidate(pluginId: String? = null) {
        synchronized(controllers) { controllers.toList() }.forEach { it.invalidateSource(pluginId) }
    }
    fun onPluginSourceChanging(pluginId: String) = invalidate(pluginId)
    fun onPluginAuthorizationChanging(pluginId: String) = invalidate(pluginId)
    fun onPluginsChanged() = invalidate()
    fun close(service: FcitxInputMethodService) = service.textProcessing.detach()

    fun parseTarget(command: String): Target? = JsServiceModeBinding.decode(command)?.let {
        Target(it.pluginId, it.serviceId, it.modeId)
    }

    fun toggle(service: FcitxInputMethodService, target: Target? = null): Boolean = service.textProcessing.toggle(target)
    fun choose(service: FcitxInputMethodService) = service.textProcessing.choose()
    fun chooseMode(service: FcitxInputMethodService) = choose(service)
    fun confirm(service: FcitxInputMethodService): Boolean = service.textProcessing.confirm()
    fun cancel(service: FcitxInputMethodService): Boolean = service.textProcessing.keepOriginal()
    fun isActive(service: FcitxInputMethodService): Boolean = service.textProcessing.isActive
    fun state(service: FcitxInputMethodService, target: Target? = null): State = service.textProcessing.state(target)
    fun statusLabel(service: FcitxInputMethodService): String? = service.textProcessing.statusLabel()
}

/** Main-thread presentation controller; the only native operations use the service's existing FIFO. */
internal class JsTextProcessingController(private val service: FcitxInputMethodService) {
    private data class Mode(val descriptor: JsServiceDescriptor, val mode: JsServiceInputMode) {
        val target get() = JsTextProcessing.Target(descriptor.pluginId, descriptor.serviceId, mode.id)
        val label get() = "${mode.label} · ${descriptor.pluginLabel}"
    }
    private val model = JsTextProcessingState()
    private var selected: Mode? = null
    private var token: EditorSessionTracker.Token? = null
    private var connection: InputConnection? = null
    private var sourceRevision = -1L
    @Volatile private var stale = false
    @Volatile private var providerId: String? = null
    @Volatile private var authorityRevision = 0L
    private var anchor = 0
    private var projectedLength = 0
    private var projected = false
    private var projectedText = ""
    private val consumedKeys = mutableSetOf<Triple<Int, Int, Boolean>>()
    private var preedit = FormattedText.Empty
    private var voicePartial = ""
    @Volatile private var call: Job? = null
    private var sourceLease: Job? = null
    private var chooser: Job? = null
    private var chooserDialog: android.app.Dialog? = null
    private var pendingCommands = 0
    private var serial = 0L
    val isActive get() = model.phase != JsTextProcessingState.Phase.Idle
    val needsOrderedKeys get() = isActive || pendingCommands > 0 || consumedKeys.any { !it.third }
    private val locale get() = Locales.uiLanguageTag
    private val preferences get() = service.getSharedPreferences("js_text_processing", Context.MODE_PRIVATE)

    fun state(target: JsTextProcessing.Target? = null): JsTextProcessing.State {
        if (target != null && target != selected?.target) return JsTextProcessing.State.Idle
        return JsTextProcessing.State.valueOf(model.phase.name)
    }

    fun statusLabel(): String? {
        val mode = selected ?: return null
        val resource = when (model.phase) {
            JsTextProcessingState.Phase.Idle -> return null
            JsTextProcessingState.Phase.Capturing -> R.string.js_text_service_capturing
            JsTextProcessingState.Phase.Processing -> R.string.js_text_service_processing
            JsTextProcessingState.Phase.Preview -> R.string.js_text_service_preview
        }
        return service.getString(resource, mode.mode.label)
    }

    private fun permitted(): Boolean = service.canUseTextProcessing() &&
        !FcitxApplication.getInstance().isDirectBootMode

    init { JsTextProcessing.register(this) }

    fun invalidateSource(pluginId: String?) {
        if (pluginId != null && providerId != null && pluginId != providerId) return
        stale = true
        call?.cancel()
        authorityRevision++
        service.lifecycleScope.launch(Dispatchers.Main.immediate) { chooser?.cancel(); detach(preserve = true) }
    }

    private fun current(): Boolean = isActive && !stale && token?.isCurrent() == true &&
        connection === service.applicationInputConnection && service.jsAppInputConnection == null &&
        sourceRevision == JsVoiceServices.sourceRevision && permitted()

    private suspend fun modes(): List<Mode> = JsVoiceServices.catalog(locale).flatMap { descriptor ->
        descriptor.inputModes.orEmpty().map { Mode(descriptor, it) }
    }

    fun choose() {
        if (!permitted()) { service.toast(R.string.js_text_service_sensitive); return }
        val editor = service.editorSession.capture() ?: return
        val originalConnection = service.applicationInputConnection ?: return
        val authority = authorityRevision
        chooser?.cancel()
        chooserDialog?.dismiss()
        chooser = service.lifecycleScope.launch {
            try {
                val revision = JsVoiceServices.sourceRevision
                val choices = JsServiceModeBinding.available(locale)
                if (!editor.isCurrent() || service.applicationInputConnection !== originalConnection ||
                    revision != JsVoiceServices.sourceRevision || authority != authorityRevision || !permitted()) return@launch
                if (choices.isEmpty()) { service.toast(R.string.js_text_service_none); return@launch }
                val context = SettingsUiPreferences.themedContext(service, SettingsUiPreferences.read(service))
                val currentTarget = selected?.target ?: preferences.getString("mode", null)?.let(JsTextProcessing::parseTarget)
                val dialog = JsServiceModePicker.create(context, choices,
                    selectedTarget = currentTarget?.let { JsServiceModeBinding.Target(it.pluginId, it.serviceId, it.modeId) },
                ) { choice ->
                    if (choice != null && editor.isCurrent() && service.applicationInputConnection === originalConnection &&
                        revision == JsVoiceServices.sourceRevision && authority == authorityRevision && permitted()) {
                        toggle(JsTextProcessing.Target(choice.target.pluginId, choice.target.serviceId, choice.target.modeId))
                    }
                }
                chooserDialog = dialog
                dialog.setOnDismissListener { if (chooserDialog === dialog) chooserDialog = null }
                service.showDialog(dialog)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { service.toast(R.string.js_text_service_none) }
        }
    }

    fun toggle(target: JsTextProcessing.Target?): Boolean {
        if (!permitted()) { service.toast(R.string.js_text_service_sensitive); return false }
        if (target == null && !isActive && preferences.getString("mode", null).isNullOrEmpty()) { choose(); return true }
        if (isActive && model.phase == JsTextProcessingState.Phase.Processing) {
            resume()
            if (target == null || target == selected?.target) return true
        }
        val editor = service.editorSession.capture() ?: return false
        val originalConnection = service.applicationInputConnection ?: return false
        val revision = JsVoiceServices.sourceRevision
        val authority = authorityRevision
        pendingCommands++
        val job = service.postTextProcessingJob {
            try {
                val desired = target ?: withContext(Dispatchers.Main.immediate) {
                    selected?.target ?: preferences.getString("mode", null)?.let(JsTextProcessing::parseTarget)
                }
                if (desired == null) return@postTextProcessingJob
                val activeMode = withContext(Dispatchers.Main.immediate) { selected?.takeIf { isActive && it.target == desired } }
                val mode = activeMode ?: modes().firstOrNull { it.target == desired }
                withContext(Dispatchers.Main.immediate) {
                    if (!editor.isCurrent() || service.applicationInputConnection !== originalConnection ||
                        revision != JsVoiceServices.sourceRevision || authority != authorityRevision || !permitted()) return@withContext
                    if (mode == null) { preferences.edit().remove("mode").apply(); service.toast(R.string.js_text_service_missing); return@withContext }
                }
                if (mode == null || !editor.isCurrent() || revision != JsVoiceServices.sourceRevision || authority != authorityRevision) return@postTextProcessingJob
                // select() publishes asynchronously. The real event marker confirms all commits
                // reached Main, outside the native owner, before changing capture state.
                service.confirmRimeForTextProcessing(this)
                withContext(Dispatchers.Main.immediate) {
                    if (!editor.isCurrent() || service.applicationInputConnection !== originalConnection ||
                        revision != JsVoiceServices.sourceRevision || authority != authorityRevision || !permitted()) return@withContext
                    if (selected?.target == desired && isActive) {
                        when (model.phase) {
                            JsTextProcessingState.Phase.Capturing -> process()
                            JsTextProcessingState.Phase.Processing -> resume()
                            JsTextProcessingState.Phase.Preview -> finish(model.result)
                            else -> Unit
                        }
                    } else {
                        if (isActive && !finish(model.text)) return@withContext
                        start(mode, editor, originalConnection, revision)
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { withContext(Dispatchers.Main.immediate) { fail() } }
        }
        job.invokeOnCompletion { service.lifecycleScope.launch(Dispatchers.Main.immediate) { pendingCommands-- } }
        return true
    }

    private fun start(mode: Mode, editor: EditorSessionTracker.Token, ic: InputConnection, revision: Long) {
        selected = mode
        providerId = mode.descriptor.pluginId
        stale = false
        token = editor
        connection = ic
        sourceRevision = revision
        anchor = service.currentInputSelection.start
        projectedLength = 0
        projected = false
        preedit = FormattedText.Empty
        voicePartial = ""
        model.start(mode.mode.inputLimit(mode.descriptor))
        preferences.edit().putString("mode", mode.target.command).apply()
        val expected = ++serial
        sourceLease = service.lifecycleScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try { JsVoiceServices.withCurrentSource(revision) { awaitCancellation() } }
            finally { if (serial == expected) detach(preserve = true) }
        }
        changed()
    }

    fun confirm(): Boolean {
        if (!isActive) return false
        return enqueueFinish(original = false)
    }

    fun keepOriginal(): Boolean {
        if (!isActive) return false
        return enqueueFinish(original = true)
    }

    private fun enqueueFinish(original: Boolean): Boolean {
        val expected = serial
        pendingCommands++
        val job = service.postTextProcessingJob {
            try {
                service.confirmRimeForTextProcessing(this)
                withContext(Dispatchers.Main.immediate) {
                    if (expected == serial && current()) finish(if (original) model.source else model.text)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { withContext(Dispatchers.Main.immediate) { fail() } }
        }
        job.invokeOnCompletion { service.lifecycleScope.launch(Dispatchers.Main.immediate) { pendingCommands-- } }
        return true
    }

    private fun process() {
        if (!current() || !verifyProjection()) { detach(preserve = true); return }
        val mode = selected ?: return
        val request = model.process() ?: run { service.toast(R.string.js_text_service_empty); return }
        val expected = serial
        call = service.lifecycleScope.launch {
            try {
                val host = JsServiceHost(locale, secretOf = JsVoiceSettingsStore::secret,
                    authorizeHost = { provider, host -> approveHost(expected, provider, host) }, sourceRevision = sourceRevision)
                val output = host.callInputMode(mode.descriptor, mode.mode.id, request.text)
                if (expected == serial && current()) {
                    if (!verifyProjection()) detach(preserve = true)
                    else if (model.complete(request, output)) render()
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if (expected == serial && current()) fail() }
        }
        changed()
    }

    private suspend fun approveHost(expected: Long, provider: String, host: String): Boolean =
        withContext(Dispatchers.Main.immediate) {
            if (expected != serial || !current() || selected?.descriptor?.pluginId != provider) return@withContext false
            suspendCancellableCoroutine { continuation ->
                val answer = { allowed: Boolean ->
                    if (continuation.isActive) continuation.resume(allowed && expected == serial && current())
                }
                val context = SettingsUiPreferences.themedContext(service, SettingsUiPreferences.read(service))
                val dialog = MaterialAlertDialogBuilder(context)
                    .setTitle(R.string.js_voice_network_title)
                    .setMessage(service.getString(R.string.js_app_endpoint_message, host))
                    .setPositiveButton(R.string.js_app_allow) { _, _ -> answer(true) }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> answer(false) }
                    .setOnCancelListener { answer(false) }
                    .create()
                continuation.invokeOnCancellation { service.lifecycleScope.launch(Dispatchers.Main.immediate) { dialog.dismiss() } }
                service.showDialog(dialog)
                if (!dialog.isShowing) answer(false)
            }
        }

    private fun resume() {
        call?.cancel()
        call = null
        model.resume()
        render()
    }

    private fun fail() {
        if (!isActive) return
        model.resume()
        render()
        service.toast(R.string.js_text_service_failed)
    }

    /** Intercept committed text, never raw Rime input. null means this controller is inactive. */
    fun capture(text: String, cursor: Int = -1): Boolean? {
        if (!isActive) return null
        if (!current()) { detach(preserve = true); return null }
        if (model.phase == JsTextProcessingState.Phase.Processing) resume()
        if (model.phase == JsTextProcessingState.Phase.Preview) { finish(model.result); return null }
        preedit = FormattedText.Empty
        voicePartial = ""
        val overflow = model.insert(text)
        if (overflow != null) {
            val accepted = finish(overflow)
            service.toast(R.string.js_text_service_limit)
            return accepted
        }
        if (cursor >= 0) {
            val position = model.selectionStart - text.length + cursor.coerceIn(0, text.length)
            model.select(position, position)
        }
        return render()
    }

    fun preedit(text: FormattedText): Boolean {
        if (!isActive) return false
        if (!current()) { detach(preserve = true); return false }
        preedit = text
        render()
        return true
    }

    fun voice(text: String, final: Boolean): Boolean {
        if (!isActive) return false
        if (!current()) { detach(preserve = true); return false }
        // Provider cleanup is not new input and must not cancel or confirm a text request.
        if (!final && text.isEmpty()) {
            if (voicePartial.isNotEmpty()) { voicePartial = ""; render() }
            return true
        }
        if (model.phase == JsTextProcessingState.Phase.Processing) resume()
        if (model.phase == JsTextProcessingState.Phase.Preview) { finish(model.result); return false }
        if (final) capture(text) else { voicePartial = text; render() }
        return true
    }

    /** Read back only our own region; filters and same-position external edits revoke replacement. */
    private fun verifyProjection(): Boolean {
        if (!projected) return true
        val ic = connection ?: return false
        val selection = service.currentInputSelection
        val start = selection.start - anchor
        val end = selection.end - anchor
        if (start !in 0..projectedText.length || end !in start..projectedText.length) return false
        val before = if (start == 0) "" else ic.getTextBeforeCursor(start, 0)?.toString() ?: return false
        val selected = if (start == end) "" else ic.getSelectedText(0)?.toString() ?: return false
        val afterLength = projectedText.length - end
        val after = if (afterLength == 0) "" else ic.getTextAfterCursor(afterLength, 0)?.toString() ?: return false
        return before + selected + after == projectedText
    }

    private fun render(): Boolean {
        if (!current() || !verifyProjection()) { detach(preserve = true); return false }
        val text = model.text
        val insertion = model.selectionStart
        val pending = preedit.toString() + voicePartial
        val rendered = text.substring(0, insertion) + pending + text.substring(insertion)
        val cursor = insertion + if (preedit.cursor >= 0) preedit.cursor else pending.length
        if (!projected && rendered.isEmpty()) { changed(); return true }
        val underline = TextFormatFlag.Underline.flag
        val formatted = FormattedText(
            arrayOf(text.substring(0, insertion), *preedit.strings, voicePartial, text.substring(insertion)),
            intArrayOf(underline, *preedit.flags.map { it or underline }.toIntArray(), underline, underline),
            cursor,
        )
        projectedLength = rendered.length
        projectedText = rendered
        projected = true
        if (!service.renderTextProcessing(formatted, anchor)) {
            // A false result is an uncertain editor request. Do not replay into this or another IC.
            detach(preserve = false)
            service.abandonTextProcessingProjection()
            return false
        }
        changed()
        return true
    }

    private fun finish(text: String): Boolean {
        if (!current() || !verifyProjection()) { detach(preserve = true); return false }
        val ic = connection ?: return false
        val write = projected || text.isNotEmpty()
        detach(preserve = false, invalidatePending = false)
        return !write || service.finishTextProcessing(ic, text, anchor)
    }

    fun detach(preserve: Boolean = true, invalidatePending: Boolean = true) {
        if (invalidatePending) authorityRevision++
        chooser?.cancel()
        chooser = null
        chooserDialog?.dismiss()
        chooserDialog = null
        if (!isActive && sourceLease == null) return
        serial++
        val oldConnection = connection
        val hadProjection = projected
        call?.cancel()
        call = null
        sourceLease?.cancel()
        sourceLease = null
        model.clear()
        preedit = FormattedText.Empty
        voicePartial = ""
        projected = false
        projectedText = ""
        connection = null
        token = null
        if (preserve && hadProjection && oldConnection === service.applicationInputConnection) service.releaseTextProcessing()
        changed()
    }

    fun directBackspace(selectionOnly: Boolean = false): Boolean {
        if (!isActive) return false
        if (!current()) { detach(preserve = true); return false }
        if (preedit.isNotEmpty()) return false
        if (model.phase == JsTextProcessingState.Phase.Processing) resume()
        if (!selectionOnly || model.selectionStart != model.selectionEnd) {
            model.backspace()
            render()
        }
        return true
    }

    private fun exitForSelection(): Boolean {
        val editor = token
        val ic = connection
        // The service keeps the projection and revokes native composition in one existing FIFO step.
        // Releasing composing here would select reset(), which can commit preedit at the new cursor.
        detach(preserve = false)
        service.finishTextProcessingOnCursorExit(editor, ic)
        return false
    }

    /** True only while this selection remains inside an active, editable capture region. */
    fun selection(start: Int, end: Int): Boolean {
        if (!isActive) return false
        if (!current() || start < anchor || end < anchor || start > anchor + projectedLength || end > anchor + projectedLength ||
            preedit.isNotEmpty() || voicePartial.isNotEmpty()) return exitForSelection()
        if (model.phase == JsTextProcessingState.Phase.Processing) {
            call?.cancel()
            call = null
            model.resume()
            changed()
        }
        if (!model.select(start - anchor, end - anchor)) return exitForSelection()
        return true
    }

    suspend fun key(api: FcitxAPI, sym: Int, states: UInt, up: Boolean): Boolean {
        if (up) return false
        val modified = states and (KeyState.Ctrl.state or KeyState.Alt.state or KeyState.Super.state) != 0u
        val unicode = KeySym(sym).editorUnicode
        val enter = sym == FcitxKeyMapping.FcitxKey_Return || sym == FcitxKeyMapping.FcitxKey_KP_Enter
        val backspace = sym == FcitxKeyMapping.FcitxKey_BackSpace
        val ordinary = !modified && (unicode >= 32 || enter || backspace)
        if (!ordinary) return false
        val active = withContext(Dispatchers.Main.immediate) {
            if (!current()) { if (isActive) detach(preserve = true); return@withContext false }
            if (model.phase == JsTextProcessingState.Phase.Processing) resume()
            if (model.phase == JsTextProcessingState.Phase.Preview) {
                if (backspace) { model.backspace(); render(); return@withContext true }
                finish(model.result)
                return@withContext enter || unicode == 32
            }
            null
        }
        if (active != null) return active
        if (!backspace && !enter) return false
        if (!api.isEmpty()) {
            if (!enter) return false
            service.confirmRimeForTextProcessing(api)
        }
        return withContext(Dispatchers.Main.immediate) {
            if (!current()) return@withContext false
            if (backspace) model.backspace() else model.insert("\n")?.let {
                finish(it); service.toast(R.string.js_text_service_limit); return@withContext true
            }
            render()
            true
        }
    }

    /** Physical keys that Rime forwards must enter capture as text, rather than bypassing it. */
    fun forwarded(event: FcitxEvent.KeyEvent.Data): Boolean {
        if (!isActive) return false
        val sym = event.sym.sym
        val backspace = sym == FcitxKeyMapping.FcitxKey_BackSpace
        val enter = sym == FcitxKeyMapping.FcitxKey_Return || sym == FcitxKeyMapping.FcitxKey_KP_Enter
        val modified = event.states.states and (KeyState.Ctrl.state or KeyState.Alt.state or KeyState.Super.state) != 0u
        if (modified || (!backspace && !enter && event.unicode < 32)) return false
        if (event.up) return true
        if (!current()) { detach(preserve = true); return false }
        if (model.phase == JsTextProcessingState.Phase.Processing) resume()
        if (backspace) { model.backspace(); render() }
        else capture(if (enter) "\n" else String(Character.toChars(event.unicode)))
        return true
    }

    fun orderedApi(api: FcitxAPI): FcitxAPI = object : FcitxAPI by api {
        override suspend fun sendKey(sym: Int, states: UInt, code: Int, up: Boolean, timestamp: Int) {
            service.awaitTextProcessingEvents(api)
            val id = Triple(sym, code, states and KeyState.Virtual.state != 0u)
            val consume = withContext(Dispatchers.Main.immediate) { up && consumedKeys.remove(id) }
            if (consume || key(api, sym, states, up)) {
                withContext(Dispatchers.Main.immediate) {
                    if (!up) consumedKeys += id
                    service.discardTextProcessingKey(timestamp)
                }
                return
            }
            api.sendKey(sym, states, code, up, timestamp)
            service.awaitTextProcessingEvents(api)
        }
        override suspend fun sendKey(sym: KeySym, states: KeyStates, code: Int, up: Boolean, timestamp: Int) =
            sendKey(sym.sym, states.states, code, up, timestamp)
        override suspend fun sendKey(c: Char, states: UInt, code: Int, up: Boolean, timestamp: Int) =
            sendKey(KeyCodec.fromUnicode(c.code), states, code, up, timestamp)
        override suspend fun sendKey(key: String, states: UInt, code: Int, up: Boolean, timestamp: Int) {
            val parsed = Key.parse(key)
            sendKey(parsed.sym, states or parsed.states.toUInt(), code, up, timestamp)
        }
    }

    private fun changed() { JsTextProcessing.changed() }
}
