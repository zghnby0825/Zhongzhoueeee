/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.core

import kotlinx.coroutines.flow.SharedFlow

/**
 * Snapshot state that is safe to read without dispatching to the fcitx owner thread.
 *
 * Implementations publish these values through thread-safe state. When backed by a frontend
 * publication frame, the four display caches below are captured from one frame by one immediate
 * read; event flow, input session/candidate contexts, input admission, and readiness deliberately
 * remain live lifecycle state rather than frozen frame data. This interface deliberately excludes
 * owner operations so an immediate read cannot hide a session or input mutation behind a
 * supposedly non-blocking call.
 */
interface FcitxImmediateState {

    /**
     * Subscribe this flow to receive event sent from fcitx
     */
    val eventFlow: SharedFlow<FcitxEvent<*>>

    val inputSession: Long get() = 0
    val candidateActionContext: CandidateActionContext get() = CandidateActionContext(inputSession, 0)
    val candidateTabActionContext: CandidateTabActionContext get() = CandidateTabActionContext(inputSession, 0)
    val acceptsInput: Boolean get() = true

    val isReady: Boolean

    val inputMethodEntryCached: InputMethodEntry

    val statusAreaActionsCached: Array<Action>

    val clientPreeditCached: FormattedText

    val inputPanelCached: FcitxEvent.InputPanelEvent.Data
}

/**
 * API of fcitx that hides lifecycle stuffs from [Fcitx]
 *
 * Owner operations can be used from any coroutine because implementations dispatch them to the
 * fcitx owner or maintenance context as required. Members inherited from [FcitxImmediateState]
 * are already published state and do not dispatch.
 */
interface FcitxAPI : FcitxImmediateState {

    enum class AddonDep {
        Required,
        Optional
    }

    /**
     * Queue an ordered event after earlier owner work. A positive ID is acknowledged only when
     * the consumer handles its [FcitxEvent.InputBarrierEvent]; returning it does not imply delivery.
     * IDs increase throughout one backend instance, including stop/start. Zero means unsupported.
     * Cancellation or a stopped backend rejects admission. Never wait for the consumer on the owner.
     */
    suspend fun enqueueInputEventBarrier(): Long = 0

    /** Synchronous invalidation prevents queued results reaching a different editor. */
    fun invalidateInputSession(): Long = 0
    suspend fun startInputSession(generation: Long, program: String) {}

    /** A visible preedit frame has presented this transient hint; stale IDs are ignored. */
    suspend fun statusHintPresented(hintId: Long, frameUptimeMillis: Long) {}

    fun setLogRule(verbose: Boolean)

    fun getAddonReverseDependencies(addon: String): List<Pair<String, AddonDep>>

    fun translate(str: String, domain: String = "fcitx5"): String

    suspend fun save()

    /**
     * Return the sync root used by the active Rime deployment. This is owned by librime because
     * `installation.yaml` may override the default location.
     */
    suspend fun userDataSyncDirectory(): String? = null

    /** Run Rime's user-dictionary sync and return the exact root it wrote to. */
    suspend fun synchronizeUserDataAndGetDirectory(): String? = null

    /**
     * Save the input method profile and non-Rime addon state.
     *
     * Settings activity uses this so leaving settings does not trigger Rime's
     * user-data synchronization. Full [save] remains available for backup and
     * export paths that explicitly request Rime user-data synchronization.
     */
    suspend fun saveNonRimeState()

    suspend fun reloadConfig()

    suspend fun sendKey(key: String, states: UInt = 0u, code: Int = 0, up: Boolean = false, timestamp: Int = -1)

    suspend fun sendKey(c: Char, states: UInt = 0u, code: Int = 0, up: Boolean = false, timestamp: Int = -1)

    suspend fun sendKey(sym: Int, states: UInt = 0u, code: Int = 0, up: Boolean = false, timestamp: Int = -1)

    suspend fun sendKey(sym: KeySym, states: KeyStates, code: Int = 0, up: Boolean = false, timestamp: Int = -1)

    suspend fun select(idx: Int): Boolean
    suspend fun selectGlobal(idx: Int): Boolean = select(idx)
    suspend fun selectCandidateIfCurrent(idx: Int, global: Boolean, expected: CandidateActionContext): Boolean {
        if (idx < 0 || candidateActionContext != expected) return false
        return if (global) selectGlobal(idx) else select(idx)
    }
    suspend fun triggerGlobalCandidateAction(idx: Int, actionIdx: Int) = triggerCandidateAction(idx, actionIdx)
    suspend fun isEmpty(): Boolean
    suspend fun reset()
    /** [position] counts Unicode code points in the displayed client preedit. */
    suspend fun moveCursor(position: Int)
    suspend fun moveCursorIfCurrent(position: Int, expectedSession: Long, expectedPreedit: String): Boolean {
        if (inputSession != expectedSession || clientPreeditCached.toString() != expectedPreedit) return false
        moveCursor(position)
        return true
    }

    suspend fun availableIme(): Array<InputMethodEntry>
    suspend fun enabledIme(): Array<InputMethodEntry>

    suspend fun setEnabledIme(array: Array<String>)

    suspend fun toggleIme()
    suspend fun activateIme(ime: String)
    suspend fun enumerateIme(forward: Boolean = true)

    suspend fun currentIme(): InputMethodEntry

    suspend fun getGlobalConfig(): RawConfig

    suspend fun setGlobalConfig(config: RawConfig)

    suspend fun getAddonConfig(addon: String): RawConfig

    suspend fun setAddonConfig(addon: String, config: RawConfig)

    suspend fun getAddonSubConfig(addon: String, path: String): RawConfig

    suspend fun setAddonSubConfig(addon: String, path: String, config: RawConfig = RawConfig())

    suspend fun getImConfig(key: String): RawConfig

    suspend fun setImConfig(key: String, config: RawConfig)

    suspend fun addons(): Array<AddonInfo>
    suspend fun setAddonState(name: Array<String>, state: BooleanArray)

    suspend fun focus(focus: Boolean = true)
    suspend fun focusOutIn()
    suspend fun activate(uid: Int, pkgName: String)
    suspend fun deactivate(uid: Int)
    suspend fun setCapFlags(flags: CapabilityFlags)

    suspend fun statusArea(): Array<Action>

    suspend fun activateAction(id: Int)

    /**
     * Toggle one Rime engine option in the current input session.
     *
     * Evo engines use this to switch the active `input_types` option immediately; the persisted
     * choice lives in the scheme's custom patch and is applied again on the next deployment.
     * Returns false when no session is active or the engine rejects the option.
     */
    suspend fun setRimeOption(name: String, enabled: Boolean): Boolean = false

    suspend fun getCandidates(offset: Int, limit: Int): Array<CandidateWord>

    suspend fun getCandidateActions(idx: Int): Array<CandidateAction>
    suspend fun triggerCandidateAction(idx: Int, actionIdx: Int)

    suspend fun triggerCandidateActionIfCurrent(
        idx: Int, actionIdx: Int, global: Boolean, expected: CandidateActionContext
    ): Boolean {
        if (idx < 0 || candidateActionContext != expected) return false
        if (global) triggerGlobalCandidateAction(idx, actionIdx) else triggerCandidateAction(idx, actionIdx)
        return true
    }

    suspend fun activateSchemaActionIfCurrent(id: Int, expectedInputSession: Long): Boolean {
        if (inputSession != expectedInputSession) return false
        activateAction(id)
        return true
    }

    suspend fun setCandidatePagingMode(mode: Int)
    suspend fun offsetCandidatePage(delta: Int)

    /** Unsupported engines fail closed; this is separate from phonetic tab indices. */
    suspend fun triggerStrokeActionIfCurrent(target: StrokeActionTarget): Boolean = false

    suspend fun triggerCandidateListTabAction(id: Int)

    suspend fun triggerCandidateListTabActionIfCurrent(target: CandidateTabActionTarget): Boolean {
        if (candidateTabActionContext != target.context) return false
        triggerCandidateListTabAction(target.id)
        return true
    }

}
