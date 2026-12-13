/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input

/**
 * Classifies candidate-window preference keys by whether their values are captured while
 * constructing [CandidatesView]. Keys with a targeted runtime update path must not recreate
 * the whole view; unknown future keys fail safe to recreation until classified here.
 */
internal object CandidatesViewRecreatePolicy {
    private val constructionSensitiveKeys = setOf(
        "candidates_window_orientation",
        "virtual_keyboard_candidates_position",
        "physical_keyboard_candidates_position",
        "candidates_window_min_width",
        "candidates_window_padding",
        "candidates_window_font_size",
        "candidates_window_radius",
        "candidate_highlight_radius",
        "candidate_jelly_enabled",
        "candidate_jelly_move_enabled",
        "candidate_jelly_strength",
        "candidate_jelly_duration",
        "candidates_item_padding_vertical",
        "candidates_item_padding_horizontal"
    )

    private val dynamicallyHandledKeys = setOf(
        "show_candidates_window",
        "physical_keyboard_horizontal_candidate_bar"
    )

    val coveredKeys: Set<String> = constructionSensitiveKeys + dynamicallyHandledKeys

    fun requiresRecreation(key: String): Boolean = key !in dynamicallyHandledKeys
}
