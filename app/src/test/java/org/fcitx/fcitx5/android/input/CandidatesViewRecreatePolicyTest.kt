/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input

import android.content.Context
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class CandidatesViewRecreatePolicyTest {
    @Test
    fun constructionSensitiveKeysRequireRecreation() {
        val keys = listOf(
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

        keys.forEach { key ->
            assertTrue(key, CandidatesViewRecreatePolicy.requiresRecreation(key))
        }
    }

    @Test
    fun dynamicallyHandledKeysDoNotRequireRecreation() {
        listOf(
            "show_candidates_window",
            "physical_keyboard_horizontal_candidate_bar"
        ).forEach { key ->
            assertFalse(key, CandidatesViewRecreatePolicy.requiresRecreation(key))
        }
    }

    @Test
    fun unknownFutureKeysFailSafeToRecreation() {
        assertTrue(CandidatesViewRecreatePolicy.requiresRecreation("unknown_future_candidates_key"))
    }

    @Test
    fun policyCoversEveryRegisteredCandidatesPreferenceKey() {
        val storage = RuntimeEnvironment.getApplication()
            .getSharedPreferences("candidates-recreate-policy", Context.MODE_PRIVATE)
        val registered = AppPrefs(storage).candidates.managedPreferences.keys

        assertEquals(CandidatesViewRecreatePolicy.coveredKeys, registered)
    }
}
