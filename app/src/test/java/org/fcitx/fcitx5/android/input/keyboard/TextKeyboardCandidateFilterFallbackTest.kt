/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.keyboard

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.core.InputMethodEntry
import org.fcitx.fcitx5.android.core.InputMethodSubMode
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Calls the real getLayout path, including its early returns and cached row definitions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FcitxApplication::class,
    shadows = [EditorApplicationShadow::class])
class TextKeyboardCandidateFilterFallbackTest {
    private fun obj(raw: String) = Json.parseToJsonElement(raw) as JsonObject
    private fun rows(letter: String) = """[[{"type":"AlphabetKey","main":"$letter","alt":"!"}]]"""
    private val ime = InputMethodEntry("Display").copy(
        uniqueName = "rime", subMode = InputMethodSubMode("schema", "label", "fcitx-rime:schema")
    )

    private fun expectedSource(
        layout: JsonObject,
        mode: CandidateFilterMode,
        base: String = "rime",
        child: String = ""
    ): CandidateFilterSource {
        val container = layout[base]
        val owner = if (child.isEmpty()) container else (container as JsonObject)[child]
        val profile = AppPrefs.getInstance().keyboard.textKeyboardLayoutProfile.getValue()
        return CandidateFilterSource("$profile|$base|$child|${owner.hashCode()}", mode)
    }

    private fun withLayout(layout: JsonObject, block: (TextKeyboardLayoutState) -> Unit) {
        val numeric = TextKeyboard.snapshotNumericLayoutOverride()
        val password = TextKeyboard.isPasswordDefaultLayout()
        TextKeyboard.dismissNumericLayoutOverride()
        TextKeyboard.setPasswordDefaultLayout(false)
        try {
            TextKeyboard.withPreviewLayout(layout) { block(TextKeyboardLayoutState(ime)) }
        } finally {
            TextKeyboard.setPasswordDefaultLayout(password)
            TextKeyboard.restoreNumericLayoutOverride(numeric)
        }
    }

    private fun assertRows(state: TextKeyboardLayoutState, variant: LayoutVariant, first: String) {
        val keys = state.getLayout(variant)
        assertEquals(first, (keys.first().first() as AlphabetKey).character)
    }

    @Test fun baseMetadataKeepsModeAndIdentityAcrossGlobalAndBuiltinRows() {
        val base = obj("""{"__meta__":{"candidate_filter_mode":"stroke",
            "aux_bar":{"position":"top","size_percent":20}}}""")
        val global = obj("""{"default":${rows("g")},
            "__meta__":{"candidate_filter_mode":"pinyin","aux_bar":null}}""")
        var source: CandidateFilterSource? = null
        listOf(global, null).forEach { fallback ->
            val layout = JsonObject(mapOf("rime" to base) +
                if (fallback != null) mapOf("default" to fallback) else emptyMap())
            withLayout(layout) { state ->
                LayoutVariant.entries.forEach { variant ->
                    repeat(2) { // Re-enter the cached global row path as well.
                        assertRows(state, variant, if (fallback == null) "Q" else "g")
                        assertEquals(expectedSource(layout, CandidateFilterMode.STROKE), state.candidateFilterSource)
                        source?.let { assertEquals(it, state.candidateFilterSource) }
                        source = state.candidateFilterSource
                        // A metadata-only IME must not restore its own configured aux bar.
                        assertNull(state.auxBarConfig)
                        assertTrue(state.auxBarKeys.isEmpty())
                    }
                }
            }
        }
    }

    @Test fun childMetadataKeepsIdentityWhileGlobalRowsChangeVariantOrDisappear() {
        val base = obj("""{"__meta__":{"candidate_filter_mode":"pinyin"},
            "schema":{"__meta__":{"candidate_filter_mode":"stroke","aux_bar":null}}}""")
        val global = obj("""{"default":${rows("g")},"__variant__:split":${rows("s")},
            "__meta__":{"candidate_filter_mode":"pinyin","aux_bar":{"position":"none"}}}""")
        var source: CandidateFilterSource? = null
        listOf(global, null).forEach { fallback ->
            val layout = JsonObject(mapOf("rime" to base) +
                if (fallback != null) mapOf("default" to fallback) else emptyMap())
            withLayout(layout) { state ->
                LayoutVariant.entries.forEach { variant ->
                    assertRows(state, variant, if (fallback == null) "Q" else if (variant.isSplit) "s" else "g")
                    assertEquals(expectedSource(layout, CandidateFilterMode.STROKE, child = "schema"),
                        state.candidateFilterSource)
                    source?.let { assertEquals(it, state.candidateFilterSource) }
                    source = state.candidateFilterSource
                    assertNull(state.auxBarConfig)
                    assertTrue(state.auxBarKeys.isEmpty())
                }
            }
        }
    }

    @Test fun absentFieldsUseActualFallbackNotAnUnselectedSiblingOrRowlessDefault() {
        val base = obj("""{"schema":{},"label":{"__meta__":{"candidate_filter_mode":"pinyin"}},
            "__meta__":{"aux_bar":null}}""")
        val global = obj("""{"default":${rows("g")},"__meta__":{"candidate_filter_mode":"stroke",
            "aux_bar":{"position":"top","size_percent":20}}}""")
        val layout = JsonObject(mapOf("rime" to base, "default" to global))
        withLayout(layout) { state ->
            assertRows(state, LayoutVariant.Docked, "g")
            assertEquals(expectedSource(layout, CandidateFilterMode.STROKE, base = "default"),
                state.candidateFilterSource)
            assertEquals(CandidateFilterMode.STROKE, state.auxBarConfig?.filterMode)
        }
        val rowlessDefault = obj("""{"__meta__":{"candidate_filter_mode":"stroke"}}""")
        withLayout(JsonObject(mapOf("rime" to base, "default" to rowlessDefault))) { state ->
            assertRows(state, LayoutVariant.Docked, "Q")
            assertEquals(CandidateFilterSource(), state.candidateFilterSource)
            assertNull(state.auxBarConfig)
            assertTrue(state.auxBarKeys.isEmpty())
        }
    }

    @Test fun explicitNullUnknownAndPinyinOverrideBaseAndFallbackModes() {
        listOf("null", "\"unknown\"", "\"pinyin\"", "{}").forEach { value ->
            listOf(false, true).forEach { child ->
                val base = if (child) obj("""{"__meta__":{"candidate_filter_mode":"stroke"},
                    "schema":{"__meta__":{"candidate_filter_mode":$value}}}""")
                else obj("""{"__meta__":{"candidate_filter_mode":$value}}""")
                val global = obj("""{"default":${rows("g")},"__meta__":{"candidate_filter_mode":"stroke",
                    "aux_bar":{"position":"top","size_percent":20}}}""")
                listOf(global, null).forEach { fallback ->
                    val layout = JsonObject(mapOf("rime" to base) +
                        if (fallback != null) mapOf("default" to fallback) else emptyMap())
                    withLayout(layout) { state ->
                        assertRows(state, LayoutVariant.Docked, if (fallback == null) "Q" else "g")
                        assertEquals(expectedSource(layout, CandidateFilterMode.PINYIN,
                            child = if (child) "schema" else ""), state.candidateFilterSource)
                        if (fallback != null) {
                            // Retain the existing fallback bar, but give it the effective mode.
                            assertEquals(AuxBarPosition.Top, state.auxBarConfig?.position)
                            assertEquals(CandidateFilterMode.PINYIN, state.auxBarConfig?.filterMode)
                        } else {
                            assertNull(state.auxBarConfig)
                            assertTrue(state.auxBarKeys.isEmpty())
                        }
                    }
                }
            }
        }
    }

    @Test fun missingChildFieldInheritsBaseAndDisplayNameOwnershipSurvivesBuiltinFallback() {
        val layout = obj("""{"Display":{"schema":{},
            "__meta__":{"candidate_filter_mode":"stroke"}}}""")
        withLayout(layout) { state ->
            assertRows(state, LayoutVariant.Docked, "Q")
            assertEquals(expectedSource(layout, CandidateFilterMode.STROKE, base = "Display", child = "schema"),
                state.candidateFilterSource)
        }
    }

    @Test fun existingRowsKeepModeIdentityAcrossDockedAndSplit() {
        val layout = obj("""{"rime":{"default":${rows("r")},
            "__variant__:split":{"default":${rows("s")},"__meta__":{"candidate_filter_mode":"pinyin"}},
            "schema":{"__meta__":{"candidate_filter_mode":"stroke","aux_bar":null}},
            "__meta__":{"candidate_filter_mode":"pinyin","aux_bar":{"position":"top","size_percent":20}}}}""")
        withLayout(layout) { state ->
            LayoutVariant.entries.forEach { variant ->
                assertRows(state, variant, if (variant.isSplit) "s" else "r")
                assertEquals(expectedSource(layout, CandidateFilterMode.STROKE, child = "schema"),
                    state.candidateFilterSource)
                assertNull(state.auxBarConfig)
                assertTrue(state.auxBarKeys.isEmpty())
            }
        }
    }

    @Test fun passwordIgnoresRowlessImeModeAndForcedLayerStillWins() {
        val layout = obj("""{"rime":{"__meta__":{"candidate_filter_mode":"stroke"}},
            "default":{"default":${rows("g")},"__meta__":{"candidate_filter_mode":"pinyin"}},
            "layer":{"default":${rows("f")},"__meta__":{"candidate_filter_mode":"stroke"}}}""")
        withLayout(layout) { state ->
            TextKeyboard.setPasswordDefaultLayout(true)
            assertRows(state, LayoutVariant.Docked, "g")
            val profile = AppPrefs.getInstance().keyboard.textKeyboardLayoutProfile.getValue()
            assertEquals(CandidateFilterSource("$profile|password:default||${layout["default"].hashCode()}",
                CandidateFilterMode.PINYIN), state.candidateFilterSource)
            TextKeyboard.setForcedLayoutKey("layer")
            assertRows(state, LayoutVariant.Docked, "f")
            assertEquals(expectedSource(layout, CandidateFilterMode.STROKE, base = "layer"),
                state.candidateFilterSource)
        }
        withLayout(obj("""{"rime":{"__meta__":{"candidate_filter_mode":"stroke"}}}""")) { state ->
            TextKeyboard.setPasswordDefaultLayout(true)
            assertRows(state, LayoutVariant.Docked, "Q")
            assertEquals(CandidateFilterSource(), state.candidateFilterSource)
            assertNull(state.auxBarConfig)
            assertTrue(state.auxBarKeys.isEmpty())
        }
    }
}
