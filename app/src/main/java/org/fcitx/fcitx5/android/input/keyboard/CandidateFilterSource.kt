/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.keyboard

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.fcitx.fcitx5.android.core.StrokeFilterState

/** Layout ownership is UI state, not engine state. A disabled aux bar still has a mode. */
data class CandidateFilterSource(
    val owner: String = "builtin",
    val mode: CandidateFilterMode = CandidateFilterMode.PINYIN
)

internal fun candidateFilterModeOf(vararg elements: JsonElement?): CandidateFilterMode {
    for (element in elements) {
        val meta = (element as? JsonObject)?.get("__meta__") as? JsonObject ?: continue
        if (!meta.containsKey("candidate_filter_mode")) continue
        // Missing inherits; an explicit unknown/null value is a safe pinyin override.
        return CandidateFilterMode.fromValue((meta["candidate_filter_mode"] as? JsonPrimitive)?.content)
    }
    return CandidateFilterMode.PINYIN
}

/** A mode-only sublayout must not be skipped just because it inherits its keyboard rows. */
internal fun candidateFilterOwnerOf(
    container: JsonElement?,
    subModes: List<String>
): JsonElement? {
    val obj = container as? JsonObject ?: return container
    return subModes.firstNotNullOfOrNull { name -> obj[name] } ?: container
}

/** Keep ownership stable when this container supplies only metadata, not keyboard rows. */
internal fun candidateFilterSourceOf(
    profile: String,
    base: String,
    container: JsonElement?,
    modeOwner: JsonElement? = container,
    parent: JsonElement? = null
): CandidateFilterSource {
    val child = (container as? JsonObject)?.entries
        ?.firstOrNull { it.value === modeOwner && !it.key.startsWith("__") }?.key
    return CandidateFilterSource(
        "$profile|$base|${child.orEmpty()}|${modeOwner.hashCode()}",
        candidateFilterModeOf(modeOwner, container, parent)
    )
}

/** Like syllable filters, stroke items require real preedit (local or in the editor).
 * Candidate count is deliberately excluded: zero matches must still allow further filtering.
 */
internal fun shouldShowStrokeFilter(
    mode: CandidateFilterMode,
    state: StrokeFilterState,
    hasPreedit: Boolean
): Boolean = hasPreedit && (mode == CandidateFilterMode.STROKE || state.sequence.isNotEmpty())
