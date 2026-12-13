/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.core

/** Implemented by engines whose presentation caches can be captured as one frame. */
interface FrontendPublicationSnapshotSource {
    fun frontendPublicationFrame(): FrontendPublicationFrame
}

/** Display caches stay on the captured frame; lifecycle freshness signals remain live delegates. */
private class ImmediateStateSnapshot(
    private val delegate: FcitxImmediateState,
    private val frame: FrontendPublicationFrame,
) : FcitxImmediateState {
    override val eventFlow get() = delegate.eventFlow
    override val inputSession get() = delegate.inputSession
    override val candidateActionContext get() = delegate.candidateActionContext
    override val candidateTabActionContext get() = delegate.candidateTabActionContext
    override val acceptsInput get() = delegate.acceptsInput
    override val isReady get() = delegate.isReady
    override val inputMethodEntryCached get() = frame.inputMethodEntry
    override val statusAreaActionsCached get() = frame.statusAreaActions
    override val clientPreeditCached get() = frame.clientPreedit
    override val inputPanelCached get() = frame.inputPanel
}

/** Expose the client API, retaining explicit forwarding for the presentation acknowledgement. */
internal class InputEngineApi(private val engine: InputEngine) : FcitxAPI by engine {
    /** Capture the display frame once so one immediate block cannot tear independent cache writes. */
    fun immediateSnapshot(): FcitxImmediateState {
        val frame = (engine as? FrontendPublicationSnapshotSource)?.frontendPublicationFrame() ?: return this
        return ImmediateStateSnapshot(this, frame)
    }

    override suspend fun statusHintPresented(hintId: Long, frameUptimeMillis: Long) {
        engine.statusHintPresented(hintId, frameUptimeMillis)
    }
}
