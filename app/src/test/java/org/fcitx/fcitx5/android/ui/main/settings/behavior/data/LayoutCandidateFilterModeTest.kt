/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.ui.main.settings.behavior.data

import kotlinx.serialization.json.*
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.input.keyboard.AuxBarConfig
import org.fcitx.fcitx5.android.input.keyboard.AuxBarPosition
import org.fcitx.fcitx5.android.input.keyboard.CandidateFilterMode
import org.fcitx.fcitx5.android.input.keyboard.LayoutVariant
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.fcitx.fcitx5.android.ui.main.settings.behavior.utils.LayoutJsonUtils
import org.fcitx.fcitx5.android.utils.appContext
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Source-only regression tests; not executed during the upstream integration review. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class LayoutCandidateFilterModeTest {
    @get:Rule val temp = TemporaryFolder()
    private val stroke = CandidateFilterMode.STROKE
    private val pinyin = CandidateFilterMode.PINYIN
    private fun manager() = LayoutDataManager(appContext)
    private fun rows() = mutableListOf(mutableListOf(mutableMapOf<String, Any?>(
        "type" to "AlphabetKey", "main" to "q", "alt" to "1"
    )))
    private fun owner(json: String, child: String? = null): JsonObject {
        val base = Json.parseToJsonElement(json).jsonObject.getValue("rime").jsonObject
        return if (child == null) base else base.getValue(child).jsonObject
    }

    @Test fun missingInheritsButExplicitInvalidFieldsResetToPinyin() {
        val base = Json.parseToJsonElement("""{
          "__meta__":{"candidate_filter_mode":"stroke"},
          "missing":{"__meta__":{}},
          "reset":{"__meta__":{"candidate_filter_mode":null}},
          "unknown":{"__meta__":{"candidate_filter_mode":"future"}},
          "malformed":{"__meta__":{"candidate_filter_mode":{}}}
        }""")
        assertEquals(stroke, LayoutJsonUtils.resolveCandidateFilterMode(base, listOf("missing")))
        assertEquals(stroke, LayoutJsonUtils.resolveCandidateFilterMode(base, listOf("absent")))
        for (name in listOf("reset", "unknown", "malformed")) {
            assertEquals(pinyin, LayoutJsonUtils.resolveCandidateFilterMode(base, listOf(name)))
        }
        assertEquals(pinyin, LayoutJsonUtils.readCandidateFilterMode(null))
        assertEquals(pinyin, CandidateFilterMode.fromValue("unknown"))
        // Select the first existing schema alias, not the first alias with a mode field.
        assertEquals(stroke, LayoutJsonUtils.resolveCandidateFilterMode(base, listOf("missing", "reset")))
    }

    @Test fun disabledBarModeSurvivesDraftImportExportAndCopy() {
        val writer = manager().apply { entries["rime"] = rows() }
        writer.setLayoutCandidateFilterMode("rime", stroke)
        writer.setLayoutAuxBarConfig("rime", null)
        val draft = writer.exportCurrentJsonCompact()
        assertFalse(owner(draft).getValue("__meta__").jsonObject.containsKey("aux_bar"))
        assertEquals(stroke, LayoutJsonUtils.readCandidateFilterMode(owner(draft)))
        val reader = manager()
        val parsed = reader.parseJsonText(draft, fallbackToDefault = false)
        parsed.forEach { (key, value) -> reader.entries[key] = reader.copyLayout(value) }
        reader.layoutCandidateFilterModes.putAll(reader.latestParsedLayoutCandidateFilterModes())
        reader.layoutAuxBarConfigs.putAll(reader.latestParsedLayoutAuxBarConfigs())
        assertNull(reader.getLayoutAuxBarConfig("rime"))
        assertEquals(stroke, reader.getLayoutCandidateFilterMode("rime"))
        assertTrue(reader.addLayout("copied", "rime"))
        assertEquals(stroke, reader.getLayoutCandidateFilterMode("copied"))
        assertEquals(stroke, LayoutJsonUtils.readCandidateFilterMode(owner(reader.exportCurrentJsonString())))
    }

    @Test fun splitOnlyAndMetadataOnlyOwnersSurviveSaveAndReload() {
        val writer = manager().apply {
            entries["rime"] = rows()
            entries["rime:splitOnly:__variant__:split"] = rows()
        }
        writer.setLayoutCandidateFilterMode("rime:splitOnly:__variant__:split", stroke)
        writer.setLayoutCandidateFilterMode("rime:metaOnly", stroke)
        assertEquals(stroke, writer.getLayoutCandidateFilterMode("rime:splitOnly"))
        assertFalse(writer.layoutCandidateFilterModes.containsKey("rime:splitOnly:__variant__:split"))
        val file = temp.newFile()
        assertTrue(writer.saveToFile(file))
        val reader = manager()
        assertTrue(reader.loadFromFile(file))
        assertEquals(stroke, reader.getLayoutCandidateFilterMode("rime:splitOnly:__variant__:split"))
        assertEquals(stroke, reader.getLayoutCandidateFilterMode("rime:metaOnly"))
        assertFalse(reader.entries.containsKey("rime:metaOnly"))
        assertFalse(owner(file.readText(), "metaOnly").containsKey("default"))
        assertFalse(reader.hasChanges())
    }

    @Test fun togglingModeKeepsCountAndPinAndAsyncSnapshotDoesNotSwallowEdits() {
        val writer = manager().apply { entries["rime"] = rows() }
        writer.setLayoutAuxBarConfig("rime", AuxBarConfig(AuxBarPosition.Left, 15f, 8.5f, true))
        writer.setLayoutCandidateFilterMode("rime", stroke)
        val snapshot = writer.captureSaveSnapshot()
        writer.setLayoutCandidateFilterMode("rime", pinyin)
        val file = temp.newFile()
        assertTrue(snapshot.saveToFile(file))
        writer.acceptSavedSnapshot(snapshot)
        assertTrue(writer.hasChanges())
        val reader = manager()
        reader.loadFromFile(file)
        assertEquals(stroke, reader.getLayoutCandidateFilterMode("rime"))
        reader.setLayoutCandidateFilterMode("rime", pinyin)
        assertEquals(8.5f, reader.getLayoutAuxBarConfig("rime")!!.tabVisibleCount)
        assertTrue(reader.getLayoutAuxBarConfig("rime")!!.pinLastKey)
    }

    @Test fun metadataOnlyDocumentSurvivesDraftSnapshotSaveReloadWithoutRows() {
        val writer = manager()
        val parsed = writer.parseJsonText(
            """{"rime":{"__meta__":{"candidate_filter_mode":"stroke"}}}""",
            fallbackToDefault = false,
        )
        assertTrue(parsed.isEmpty())
        assertTrue(writer.hasParsedLayoutContent(parsed))
        writer.layoutCandidateFilterModes.putAll(writer.latestParsedLayoutCandidateFilterModes())
        assertEquals(listOf("rime"), writer.layoutNames())
        assertTrue(writer.hasChanges())
        assertEquals(setOf("__meta__"), owner(writer.exportCurrentJsonCompact()).keys)
        val snapshot = writer.captureSaveSnapshot()
        val file = temp.newFile()
        assertTrue(snapshot.saveToFile(file))
        writer.acceptSavedSnapshot(snapshot)
        assertFalse(writer.hasChanges())
        assertTrue(writer.entries.isEmpty())
        val reader = manager()
        assertTrue(reader.loadFromFile(file))
        assertTrue(reader.entries.isEmpty())
        assertEquals(stroke, reader.getLayoutCandidateFilterMode("rime"))
        assertFalse(reader.hasChanges())
        val draft = reader.exportCurrentJsonCompact()
        val reparsed = reader.parseJsonText(draft, fallbackToDefault = false)
        assertTrue(reader.hasParsedLayoutContent(reparsed))
        val malformed = reader.parseJsonText("{", fallbackToDefault = false)
        assertFalse(reader.hasParsedLayoutContent(malformed))
        val recovered = reader.parseJsonText(draft, fallbackToDefault = false)
        assertTrue(reader.hasParsedLayoutContent(recovered))
    }

    @Test fun metadataOnlyTopLevelKeepsOtherFallbackRowsAndSurvivesDeletionOfThem() {
        val writer = manager().apply { entries["default"] = rows() }
        writer.setLayoutCandidateFilterMode("rime", stroke)
        val file = temp.newFile()
        assertTrue(writer.saveToFile(file))
        val reader = manager().apply { loadFromFile(file) }
        assertTrue(reader.entries.containsKey("default"))
        assertFalse(reader.entries.containsKey("rime"))
        assertEquals(stroke, reader.getLayoutCandidateFilterMode("rime"))
        reader.deleteLayout("default")
        assertTrue(reader.entries.isEmpty())
        assertEquals(listOf("rime"), reader.layoutNames())
        assertTrue(reader.saveToFile(file))
        assertEquals(setOf("rime"), Json.parseToJsonElement(file.readText()).jsonObject.keys)
    }

    @Test fun deletingChildThroughEitherPublicEntryClearsModeAndSplitWithoutResidue() {
        for (viaLayout in listOf(false, true)) {
            val writer = manager().apply {
                entries["rime"] = rows()
                entries["rime:child"] = rows()
                entries["rime:child:__variant__:split"] = rows()
            }
            writer.setLayoutCandidateFilterMode("rime:child", stroke)
            writer.setLayoutAuxBarConfig("rime:child", AuxBarConfig(AuxBarPosition.Left, 15f))
            if (viaLayout) writer.deleteLayout("rime:child")
            else writer.deleteSubModeLayout("rime", "child")
            assertFalse(writer.entries.keys.any { LayoutJsonUtils.auxBarOwnerKey(it) == "rime:child" })
            assertFalse(writer.layoutCandidateFilterModes.containsKey("rime:child"))
            assertNull(writer.getLayoutAuxBarConfig("rime:child"))
            assertTrue(writer.addSubModeLayout("rime", "child"))
            assertEquals(pinyin, writer.getLayoutCandidateFilterMode("rime:child"))
        }
    }

    @Test fun splitDeletionKeepsSharedModeUntilTheLastArrangementIsRemoved() {
        val writer = manager().apply {
            entries["rime"] = rows()
            entries["rime:child"] = rows()
            entries["rime:child:__variant__:split"] = rows()
        }
        writer.setLayoutCandidateFilterMode("rime:child", stroke)
        assertTrue(writer.deleteVariantLayout("rime", "child", LayoutVariant.Split))
        assertEquals(stroke, writer.getLayoutCandidateFilterMode("rime:child"))
        writer.entries["rime:splitOnly:__variant__:split"] = rows()
        writer.setLayoutCandidateFilterMode("rime:splitOnly", stroke)
        writer.deleteLayout("rime:splitOnly:__variant__:split")
        assertFalse(writer.layoutCandidateFilterModes.containsKey("rime:splitOnly"))
        assertEquals(pinyin, writer.getLayoutCandidateFilterMode("rime:splitOnly"))
    }

    @Test fun promotingChildMovesSplitAndEffectiveModeInsteadOfOldBaseMetadata() {
        for (explicitChildMode in listOf<CandidateFilterMode?>(null, pinyin)) {
            val writer = manager().apply {
                entries["rime"] = rows()
                entries["rime:__variant__:split"] = rows()
                entries["rime:child"] = rows()
                entries["rime:child:__variant__:split"] = rows().also { it[0][0]["main"] = "s" }
            }
            writer.setLayoutCandidateFilterMode("rime", stroke)
            explicitChildMode?.let { writer.setLayoutCandidateFilterMode("rime:child", it) }
            writer.deleteLayout("rime")
            assertEquals(explicitChildMode ?: stroke, writer.getLayoutCandidateFilterMode("rime"))
            assertEquals("s", writer.entries.getValue("rime:__variant__:split")[0][0]["main"])
            assertFalse(writer.entries.keys.any { LayoutJsonUtils.auxBarOwnerKey(it) == "rime:child" })
            assertFalse(writer.layoutCandidateFilterModes.containsKey("rime:child"))
        }
    }

    @Test fun deletingWholeLayoutClearsModeOnlyChildrenAndSameNameRecreation() {
        val writer = manager().apply { entries["other"] = rows(); entries["rime"] = rows() }
        writer.setLayoutCandidateFilterMode("rime", stroke)
        writer.setLayoutCandidateFilterMode("rime:ghost", stroke)
        writer.deleteLayout("rime")
        assertFalse("rime" in writer.layoutNames())
        assertFalse(writer.layoutCandidateFilterModes.keys.any { it == "rime" || it.startsWith("rime:") })
        assertTrue(writer.addLayout("rime", "other"))
        assertEquals(pinyin, writer.getLayoutCandidateFilterMode("rime:ghost"))
    }

    @Test fun renameMovesAllOwnersAndDoesNotInventRowsForModeOnlyLayout() {
        val writer = manager().apply {
            entries["rime"] = rows()
            entries["rime:child:__variant__:split"] = rows()
        }
        writer.setLayoutCandidateFilterMode("rime", stroke)
        writer.setLayoutCandidateFilterMode("rime:child", pinyin)
        assertTrue(writer.renameLayout("rime", "renamed"))
        assertEquals(listOf("renamed"), writer.layoutNames())
        assertTrue(writer.entries.containsKey("renamed:child:__variant__:split"))
        assertEquals(stroke, writer.getLayoutCandidateFilterMode("renamed"))
        assertEquals(pinyin, writer.getLayoutCandidateFilterMode("renamed:child"))
        assertFalse(writer.layoutCandidateFilterModes.keys.any { it.startsWith("rime") })
        val metadata = manager()
        metadata.setLayoutCandidateFilterMode("rime", stroke)
        assertTrue(metadata.renameLayout("rime", "renamed"))
        assertTrue(metadata.entries.isEmpty())
        assertEquals(listOf("renamed"), metadata.layoutNames())
        metadata.setLayoutCandidateFilterMode("taken", pinyin)
        assertFalse(metadata.renameLayout("renamed", "taken"))
    }

    @Test fun legacyRoundTripDoesNotInventModeAndExplicitNullStaysAnOverride() {
        val file = temp.newFile().apply { writeText("""{"rime":{
          "__meta__":{"candidate_filter_mode":"stroke"},
          "default":[[{"type":"AlphabetKey","main":"q"}]],
          "reset":{"__meta__":{"candidate_filter_mode":null}},
          "legacy":[[{"type":"AlphabetKey","main":"a"}]]
        }}""") }
        val reader = manager()
        reader.loadFromFile(file)
        assertEquals(stroke, reader.getLayoutCandidateFilterMode("rime:legacy"))
        assertEquals(pinyin, reader.getLayoutCandidateFilterMode("rime:reset"))
        val exported = owner(reader.exportCurrentJsonCompact())
        assertTrue(exported["legacy"] is JsonArray)
        assertEquals("pinyin", exported["reset"]!!.jsonObject["__meta__"]!!.jsonObject[
            LayoutJsonUtils.CANDIDATE_FILTER_MODE_KEY]!!.jsonPrimitive.content)
    }
}
