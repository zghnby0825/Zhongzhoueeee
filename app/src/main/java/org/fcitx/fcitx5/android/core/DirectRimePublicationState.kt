/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.core

import org.fcitx.directrime.Snapshot

/**
 * One coherent carrier for display caches published together. Arrays are shared with their events
 * by contract and must never be mutated after publication.
 */
data class FrontendPublicationFrame(
    val inputMethodEntry: InputMethodEntry,
    val statusAreaActions: Array<Action>,
    val clientPreedit: FormattedText,
    val inputPanel: FcitxEvent.InputPanelEvent.Data,
)

/**
 * Presentation state whose complete batches and candidate changes stay on the native owner. The
 * backend validates native results and delivers returned batches through its existing event queue.
 * Startup hints retain the lifecycle caller's volatile panel update; this class never calls native
 * or starts work. Frontend readers observe the volatile frame and candidate version; rare writers
 * serialize frame replacement without making hot immediate reads take a lock.
 */
internal class DirectRimePublicationState(
    initialEntry: InputMethodEntry,
    private val buildStatusActions: (Snapshot) -> Array<Action>,
    private val commitClock: CommitClock,
) {
    fun interface CommitClock {
        fun now(): Long
    }

    private var publishedGeneration = Long.MIN_VALUE
    private var candidateEventCached: FcitxEvent<*>? = null
    private val frameLock = Any()
    @Volatile var candidateVersion = 0L
        private set
    @Volatile private var frontendFrame = FrontendPublicationFrame(
        initialEntry, emptyArray(), FormattedText.Empty, FcitxEvent.InputPanelEvent.Data(),
    )
    val inputMethodEntryCached get() = frontendFrame.inputMethodEntry
    val statusAreaActionsCached get() = frontendFrame.statusAreaActions
    val clientPreeditCached get() = frontendFrame.clientPreedit
    val inputPanelCached get() = frontendFrame.inputPanel

    fun publicationFrame() = frontendFrame

    fun isNewSession(generation: Long): Boolean = publishedGeneration != generation

    fun buildBatch(
        value: Snapshot,
        previous: Snapshot?,
        client: FormattedText,
        panel: FcitxEvent.InputPanelEvent.Data,
        ime: InputMethodEntry,
        pagingMode: Int,
        optionsChanged: Boolean,
        forceCandidates: Boolean = false,
        statistics: InputOperationStatistics? = null,
        statisticsKey: Int? = null,
    ): List<FcitxEvent<*>> {
        val newSession = isNewSession(value.generation)
        val imeChanged: Boolean
        val statusChanged: Boolean
        val clientChanged: Boolean
        val panelChanged: Boolean
        val actions: Array<Action>
        synchronized(frameLock) {
            val currentFrame = frontendFrame
            imeChanged = ime != currentFrame.inputMethodEntry
            statusChanged = newSession || optionsChanged || imeChanged || currentFrame.statusAreaActions.isEmpty()
            actions = if (statusChanged) buildStatusActions(value) else currentFrame.statusAreaActions
            clientChanged = newSession || client != currentFrame.clientPreedit
            panelChanged = newSession || panel != currentFrame.inputPanel
            frontendFrame = FrontendPublicationFrame(ime, actions, client, panel)
        }

        val batch = mutableListOf<FcitxEvent<*>>()
        if (statistics != null && statisticsKey != null && value.ready)
            batch += FcitxEvent.StatisticsKeyEvent(statistics, statisticsKey)
        if (value.commit.isNotEmpty()) {
            batch += FcitxEvent.CommitStringEvent(FcitxEvent.CommitStringEvent.Data(value.commit, -1)).apply {
                commitProducedNanos = commitClock.now()
                this.statistics = statistics
            }
        }
        if (clientChanged) batch += FcitxEvent.ClientPreeditEvent(client)
        if (panelChanged) batch += FcitxEvent.InputPanelEvent(panel)

        val candidates = DirectRimePresentation.candidates(value)
        val candidateEvent = DirectRimePresentation.candidateEvent(value, pagingMode, candidates)
        // The unchanged first page can still hide a changed lazy tail. Preserve invalidation for
        // handled operations and composition changes independently of visible candidate equality.
        val invalidateCandidates = newSession || value.handled || optionsChanged ||
            previous?.strokeSequence != value.strokeSequence || previous?.strokeEpoch != value.strokeEpoch ||
            previous?.strokeAvailable != value.strokeAvailable || previous?.strokeTruncated != value.strokeTruncated ||
            previous?.preedit != value.preedit || previous?.cursorBytes != value.cursorBytes ||
            candidateEvent != candidateEventCached
        if (invalidateCandidates) candidateVersion++
        val candidateContext = CandidateActionContext(value.generation, candidateVersion)
        candidates.forEachIndexed { index, candidate ->
            // Native snapshots always contain a local Rime page, regardless of frontend layout.
            candidate.selectionTarget = CandidateSelectionTarget(candidateContext, index, global = false)
        }
        candidateEvent.candidateActionContext = candidateContext
        if (invalidateCandidates || forceCandidates) batch += candidateEvent
        candidateEventCached = candidateEvent
        if (imeChanged) batch += FcitxEvent.IMChangeEvent(ime)
        if (statusChanged) batch += FcitxEvent.StatusAreaEvent(FcitxEvent.StatusAreaEvent.Data(actions, ime))
        batch.forEach { it.inputSession = value.generation }
        publishedGeneration = value.generation
        return batch
    }

    fun clearBinding(generation: Long): List<FcitxEvent<*>> {
        val clearedFrame = synchronized(frameLock) {
            frontendFrame = frontendFrame.copy(
                clientPreedit = FormattedText.Empty,
                inputPanel = FcitxEvent.InputPanelEvent.Data(),
            )
            frontendFrame
        }
        candidateEventCached = null
        candidateVersion++
        publishedGeneration = Long.MIN_VALUE
        // Keep the menu and input-method entry until a new binding publishes their replacements.
        return listOf(
            FcitxEvent.ClientPreeditEvent(clearedFrame.clientPreedit),
            FcitxEvent.InputPanelEvent(clearedFrame.inputPanel),
            FcitxEvent.PagedCandidateEvent(FcitxEvent.PagedCandidateEvent.Data.Empty),
        ).onEach { it.inputSession = generation }
    }

    fun clearStatusActions() {
        synchronized(frameLock) {
            frontendFrame = frontendFrame.copy(statusAreaActions = emptyArray())
        }
    }

    fun expireStatusHint(generation: Long): List<FcitxEvent<*>> {
        val panel = synchronized(frameLock) {
            val currentPanel = frontendFrame.inputPanel
            val updated = currentPanel.copy(auxUp = FormattedText.Empty, statusHintId = 0)
            if (updated == currentPanel) null else {
                frontendFrame = frontendFrame.copy(inputPanel = updated)
                updated
            }
        } ?: return emptyList()
        return listOf(FcitxEvent.InputPanelEvent(panel).apply { inputSession = generation })
    }

    fun showUnavailable(message: String): List<FcitxEvent<*>> {
        val hint = if (message.isEmpty()) FormattedText.Empty else {
            FormattedText(arrayOf(message), intArrayOf(0), message.length)
        }
        val panel = FcitxEvent.InputPanelEvent.Data(
            FormattedText.Empty, hint, FormattedText.Empty, emptyArray(),
        )
        synchronized(frameLock) {
            frontendFrame = frontendFrame.copy(inputPanel = panel)
        }
        // Startup/lifecycle panels retain their existing unbound event semantics.
        return listOf(FcitxEvent.InputPanelEvent(panel))
    }
}
