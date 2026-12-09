/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.core

import org.fcitx.directrime.Snapshot
import org.junit.Assert.*
import org.junit.Test

class StrokeFilterStateTest {
    private val context = StrokeActionContext(7, 9)
    private val state = StrokeFilterState("h", true, false, context)
    private fun target(op: StrokeOperation = StrokeOperation.VERTICAL) = StrokeActionTarget(context, op)
    private fun accepts(target: StrokeActionTarget = target(), current: StrokeFilterState = state,
                        session: Long = 7, ready: Boolean = true, input: Boolean = true) =
        StrokeActionGuard.accepts(target, current, session, ready, input)

    private fun snapshot(sequence: String = "h", epoch: Long = 9, available: Boolean = true,
                         truncated: Boolean = false, ascii: Boolean = false) = Snapshot(
        7, 11, 2, false, 0, "", "ni", "fixture", ascii,
        0, true, 2, arrayOf("你"), arrayOf(""), emptyArray(),
        "Fixture", 0, "你", arrayOf("1"),
        strokeSequence = sequence, strokeAvailable = available,
        strokeTruncated = truncated, strokeEpoch = epoch,
    )

    @Test fun sameRootAllowsRapidAppendsWithoutWaitingForUiPublication() {
        assertTrue(accepts())
        assertTrue(accepts(current = state.copy(sequence = "hs")))
        assertTrue(accepts(current = state.copy(sequence = "hsp")))
    }

    @Test fun changedEditorOrRootRejectsOldButtonsAndGestures() {
        assertFalse(accepts(session = 8))
        assertFalse(accepts(current = state.copy(context = StrokeActionContext(7, 10))))
        assertFalse(accepts(current = state.copy(context = StrokeActionContext(8, 9))))
        assertFalse(accepts(ready = false))
        assertFalse(accepts(input = false))
    }

    @Test fun editorGenerationRejectsTargetsEvenWhenAReusedNativeEpochMatches() {
        val rebound = state.copy(context = context.copy(inputSession = 8))
        for (operation in StrokeOperation.values()) {
            assertFalse(accepts(target(operation), rebound, session = 8))
        }
        assertTrue(accepts(StrokeActionTarget(rebound.context, StrokeOperation.VERTICAL), rebound, session = 8))
    }

    @Test fun noCompositionCannotStartFilterButCanClearForLayoutChange() {
        val empty = state.copy(sequence = "", available = false)
        assertFalse(accepts(current = empty))
        assertFalse(accepts(target(StrokeOperation.UNDO), empty))
        assertTrue(accepts(target(StrokeOperation.CLEAR), empty))
    }

    @Test fun undoRemainsAvailableForEmptyCandidateResult() {
        assertTrue(accepts(target(StrokeOperation.UNDO), state.copy(available = false)))
    }

    @Test fun presentationKeepsStrokeTargetsSeparateFromPhoneticTabs() {
        val panel = DirectRimePresentation.inputPanel(snapshot(), "No", false, true, "", "", 0)
        assertEquals(state, panel.stroke)
        assertTrue(panel.tabs.isEmpty())
        assertEquals("ni", panel.preedit.toString())
    }

    @Test fun directOrAsciiInputCannotAdmitStrokeAppend() {
        assertFalse(DirectRimePresentation.strokeState(snapshot(ascii = true)).available)
        assertFalse(DirectRimePresentation.strokeState(snapshot(), bindingUsable = false).available)
        assertFalse(DirectRimePresentation.inputPanel(snapshot(), "No", true, true, "", "", 0).stroke.available)
    }

    @Test fun panelEqualityAndHashIncludeStrokeState() {
        val panel = FcitxEvent.InputPanelEvent.Data()
        val changed = panel.copy(stroke = state)
        assertNotEquals(panel, changed)
        assertEquals(changed, changed.copy())
        assertEquals(changed.hashCode(), changed.copy().hashCode())
        assertNotEquals(changed, changed.copy(stroke = state.copy(truncated = true)))
    }

    @Test fun releaseReuseRetainsStrokeIdentityAndDoesNotReplayCommit() {
        val value = snapshot(truncated = true)
        val reused = Snapshot.reusePresentation(value, 12)
        assertEquals("h", reused.strokeSequence)
        assertTrue(reused.strokeAvailable)
        assertTrue(reused.strokeTruncated)
        assertEquals(9L, reused.strokeEpoch)
        assertEquals("", reused.commit)
        assertTrue(reused.isUnchangedRelease(value))
        assertFalse(snapshot(sequence = "hs").isUnchangedRelease(value))
        assertFalse(snapshot(epoch = 10).isUnchangedRelease(value))
    }

    @Test fun unchangedVisibleCandidatesStillInvalidateWhenFilterChanges() {
        val publication = DirectRimePublicationState(InputMethodEntry("Rime"), { emptyArray() }, { 0L })
        fun publish(value: Snapshot, previous: Snapshot?) = publication.buildBatch(
            value, previous, FormattedText.Empty,
            DirectRimePresentation.inputPanel(value, "No", false, true, "", "", 0),
            InputMethodEntry("Rime"), 1, false,
        )
        val first = snapshot()
        publish(first, null)
        val oldVersion = publication.candidateVersion
        val second = snapshot(sequence = "hs")
        val events = publish(second, first)
        assertEquals(oldVersion + 1, publication.candidateVersion)
        val candidates = events.filterIsInstance<FcitxEvent.PagedCandidateEvent>().single()
        assertEquals("你", candidates.data.candidates.single().text)
        assertEquals(publication.candidateVersion, candidates.candidateActionContext!!.version)
        val contextAfterAppend = publication.inputPanelCached.stroke.context
        assertEquals(context, contextAfterAppend)
    }
}
