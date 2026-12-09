/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.behavior

import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.card.MaterialCardView
import com.google.android.material.button.MaterialButton

import android.content.Intent
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import org.fcitx.fcitx5.android.ui.common.SettingsUiActivity
import com.google.android.material.appbar.MaterialToolbar as Toolbar
import androidx.annotation.StringRes
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.input.AutoScaleTextView
import org.fcitx.fcitx5.android.input.font.FontProviders
import org.fcitx.fcitx5.android.input.font.FontSet
import org.fcitx.fcitx5.android.input.font.FontSetArchive
import org.fcitx.fcitx5.android.input.font.FontFace
import org.fcitx.fcitx5.android.input.font.FontFaceSpans
import org.fcitx.fcitx5.android.input.font.FontRange
import org.fcitx.fcitx5.android.input.font.FontRangePresets
import org.fcitx.fcitx5.android.input.font.FontRole
import org.fcitx.fcitx5.android.input.font.FontSets
import org.fcitx.fcitx5.android.input.font.SystemFamilies
import splitties.dimensions.dp
import org.fcitx.fcitx5.android.utils.settingsColor
import splitties.views.backgroundColor
import splitties.views.dsl.core.add
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.wrapContent
import org.fcitx.fcitx5.android.utils.toast
import org.fcitx.fcitx5.android.BuildConfig
import java.io.FileOutputStream
import java.io.File

class FontsetEditorActivity : SettingsUiActivity() {
    @kotlinx.serialization.Serializable
    private data class Draft(val file: String, val baselineFonts: Map<String, List<String>>,
        val baselineSizes: Map<String, Float>, val fonts: Map<String, List<String>>, val sizes: Map<String, Float>,
        val baselineConfig: String? = null, val config: String? = null)
    private val draftState by lazy { org.fcitx.fcitx5.android.ui.main.settings.behavior.data.EditorDraftState(this, "fontset") }

    private data class FontEntry(
        val key: String,
        @StringRes val titleRes: Int,
        val sample: String,
        val defaultFontSize: Float = 20f
    )

    private data class FontRowViews(
        val preview: TextView,
        val value: TextView
    )

    private val toolbar by lazy {
        Toolbar(this).apply {
            backgroundColor = settingsColor(com.google.android.material.R.attr.colorSurfaceContainer)
            elevation = 0f
        }
    }

    private var editingSetName = FontSets.DEFAULT_SET_NAME
    private lateinit var fontsetFile: File
    private val fontsDir: File get() = FontSets.directory(this)
    private lateinit var setNameLabel: TextView
    private lateinit var setSubtitle: TextView
    private lateinit var fontSetChips: LinearLayout
    private lateinit var fontFaceRows: LinearLayout
    private lateinit var fontFaceSwitch: com.google.android.material.materialswitch.MaterialSwitch
    private lateinit var fontFacePreview: TextView
    private var availableFontSets: List<String> = listOf(FontSets.DEFAULT_SET_NAME)
    private var fontSetConfig = FontSet()
    private var initialConfig = FontSet()
    private var selectedFaces = mutableListOf<FontFace>()
    private var initialFaces = emptyList<FontFace>()
    private var facesEnabled = false
    private var initialFacesEnabled = false
    private var pendingExportSetName: String = FontSets.DEFAULT_SET_NAME

    private val importFontFilesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> importFonts(uris) }
    private val importFontSetLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let(::importFontSet) }
    private val exportFontSetLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri -> uri?.let(::exportFontSet) }

    private val entries by lazy {
        listOf(
            FontEntry("font", R.string.fontset_entry_font, getString(R.string.fontset_sample_main), 20f),
            FontEntry("key_main_font", R.string.fontset_entry_key_main, getString(R.string.fontset_sample_main), 23f),
            FontEntry("key_alt_font", R.string.fontset_entry_key_alt, getString(R.string.fontset_sample_alt), 10.67f),
            FontEntry("cand_font", R.string.fontset_entry_candidate, getString(R.string.fontset_sample_candidate), 20f),
            FontEntry(FontProviders.KEY_COMMENT_FONT, R.string.fontset_entry_comment, getString(R.string.fontset_sample_comment), FontProviders.DEFAULT_COMMENT_FONT_SIZE),
            FontEntry("popup_key_font", R.string.fontset_entry_popup_key, getString(R.string.fontset_sample_popup), 18f),
            FontEntry("preedit_font", R.string.fontset_entry_preedit, getString(R.string.fontset_sample_preedit), 18f)
        )
    }

    private val selectedFonts: MutableMap<String, MutableList<String>> = mutableMapOf()
    private val selectedFontSizes: MutableMap<String, Float> = mutableMapOf()
    private val rowViews: MutableMap<String, FontRowViews> = mutableMapOf()
    private val fontSizeViews: MutableMap<String, TextView> = mutableMapOf()
    private var availableFonts: List<String> = emptyList()
    private var saveMenuItem: MenuItem? = null

    // Snapshots of initial state for dirty detection
    private lateinit var initialFonts: Map<String, List<String>>
    private lateinit var initialSizes: Map<String, Float>

    private val listContainer by lazy {
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(16)
            setPadding(pad, pad, pad, pad)
        }
    }

    private val scrollView by lazy {
        ScrollView(this).apply {
            isFillViewport = true
            addView(
                listContainer,
                android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
    }

    private val ui by lazy {
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                toolbar,
                LinearLayout.LayoutParams(matchParent, wrapContent)
            )
            addView(
                scrollView,
                LinearLayout.LayoutParams(matchParent, 0).apply {
                    weight = 1f
                }
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(ui)
        setSupportActionBar(toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setTitle(R.string.edit_fontset)
        editingSetName = savedInstanceState?.getString(STATE_SET_NAME)
            ?.takeIf { it.isNotBlank() && FontSets.fontSetExists(this, it) }
            ?: FontSets.activeEffectiveSetName(this)
        loadState()
        draftState.read(savedInstanceState)?.let { payload ->
            runCatching { kotlinx.serialization.json.Json.decodeFromString<Draft>(payload) }.onSuccess { draft ->
                if (draft.file == fontsetFile.canonicalPath) {
                    initialFonts = draft.baselineFonts; initialSizes = draft.baselineSizes
                    selectedFonts.clear(); selectedFonts.putAll(draft.fonts.mapValues { it.value.toMutableList() })
                    selectedFontSizes.clear(); selectedFontSizes.putAll(draft.sizes)
                    draft.baselineConfig?.let { initialConfig = FontSet.decode(it) }
                    draft.config?.let { fontSetConfig = FontSet.decode(it) }
                    initialFaces = initialConfig.faces
                    initialFacesEnabled = initialConfig.facesEnabled
                    selectedFaces = fontSetConfig.faces.toMutableList()
                    facesEnabled = fontSetConfig.facesEnabled
                }
            }.onFailure { android.util.Log.w("FontsetEditor", "Unable to restore editor draft") }
        }
        refreshActionBarSubtitle()
        buildRows()
        refreshRows()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SET_NAME, editingSetName)
        runCatching {
            draftState.save(outState, kotlinx.serialization.json.Json.encodeToString(
                Draft(fontsetFile.canonicalPath, initialFonts, initialSizes, selectedFonts, selectedFontSizes,
                    initialConfig.encode(), buildSelectedConfig().encode())))
        }.onFailure { draftState.retain(outState) }
    }

    override fun onDestroy() {
        if (isFinishing) draftState.delete()
        super.onDestroy()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        val item = menu.add(Menu.NONE, MENU_SAVE_ID, Menu.NONE, "${getString(R.string.save)}")
        item.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS or MenuItem.SHOW_AS_ACTION_WITH_TEXT)
        saveMenuItem = item
        updateSaveButtonState()
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        android.R.id.home -> {
            finish()
            true
        }

        MENU_SAVE_ID -> {
            saveFontset()
            true
        }

        else -> super.onOptionsItemSelected(item)
    }

    private fun buildSelectedConfig(): FontSet {
        var config = fontSetConfig.copy(facesEnabled = facesEnabled, faces = selectedFaces.toList())
        entries.forEach { entry ->
            val role = FontRole.entries.firstOrNull { it.key == entry.key } ?: return@forEach
            config = config.withFonts(role, selectedFonts[entry.key].orEmpty())
            val size = selectedFontSizes[entry.key] ?: entry.defaultFontSize
            val baselineSize = initialConfig.sizes[entry.key]
            config = config.withSize(role, if (baselineSize == null && size == entry.defaultFontSize) null else size)
        }
        return config
    }

    private fun refreshActionBarSubtitle() {
        val bound = FontSets.boundFontSetNameOrNull()
        val global = FontSets.activeGlobalSetName(this)
        supportActionBar?.subtitle = when {
            editingSetName == bound -> getString(R.string.fontset_bound_active_profile)
            editingSetName == global -> getString(R.string.fontset_global_active_profile)
            else -> null
        }
    }

    private fun buildFontSetCard(): View {
        setNameLabel = TextView(this).apply {
            textSize = 16f
            setTextColor(settingsColor(com.google.android.material.R.attr.colorOnSurface))
            typeface = Typeface.DEFAULT_BOLD
        }
        setSubtitle = TextView(this).apply {
            textSize = 12f
            setTextColor(settingsColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
            gravity = android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
        }
        fontSetChips = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        fun action(text: String, onClick: () -> Unit) = TextView(this).apply {
            this.text = text
            textSize = 12f
            gravity = android.view.Gravity.CENTER
            minHeight = dp(40)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setTextColor(settingsColor(com.google.android.material.R.attr.colorOnSurface))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(settingsColor(com.google.android.material.R.attr.colorSurfaceContainerHigh))
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { if (isEnabled) onClick() }
        }
        val cardBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            addView(LinearLayout(this@FontsetEditorActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                addView(setNameLabel, LinearLayout.LayoutParams(0, wrapContent, 1f))
                addView(setSubtitle, LinearLayout.LayoutParams(wrapContent, wrapContent))
            })
            addView(HorizontalScrollView(this@FontsetEditorActivity).apply {
                isHorizontalScrollBarEnabled = false
                addView(fontSetChips, ViewGroup.LayoutParams(wrapContent, wrapContent))
            }, LinearLayout.LayoutParams(matchParent, wrapContent).apply { topMargin = dp(8) })
            addView(LinearLayout(this@FontsetEditorActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                val actions = listOf(
                    action(getString(R.string.fontset_use_global)) { selectAsGlobal() },
                    action(getString(R.string.fontset_create)) { createFontSet() },
                    action(getString(R.string.fontset_manage)) { manageFontSet() },
                )
                actions.forEachIndexed { index, view ->
                    addView(view, LinearLayout.LayoutParams(0, wrapContent, 1f).apply {
                        if (index > 0) marginStart = dp(8)
                        topMargin = dp(10)
                    })
                }
            })
            addView(LinearLayout(this@FontsetEditorActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                val actions = listOf(
                    action(getString(R.string.fontset_import)) { importFontSetLauncher.launch(arrayOf("application/zip", "application/json", "application/octet-stream", "*/*")) },
                    action(getString(R.string.fontset_export)) { launchExportFontSet() },
                    action(getString(R.string.fontset_share)) { shareFontSet() },
                    action(getString(R.string.fontset_files)) { manageFontFiles() },
                )
                actions.forEachIndexed { index, view ->
                    addView(view, LinearLayout.LayoutParams(0, wrapContent, 1f).apply {
                        if (index > 0) marginStart = dp(6)
                        topMargin = dp(8)
                    })
                }
            })
        }
        return MaterialCardView(this).apply {
            radius = dp(20).toFloat()
            cardElevation = 0f
            strokeWidth = 0
            setCardBackgroundColor(settingsColor(com.google.android.material.R.attr.colorSurfaceContainer))
            addView(cardBody)
        }.also { refreshFontSetCard() }
    }

    private fun refreshFontSetCard() {
        if (!::setNameLabel.isInitialized) return
        availableFontSets = FontSets.listFontSetsBlocking(this)
        val globalName = FontSets.activeGlobalSetName(this)
        val boundName = FontSets.boundFontSetNameOrNull()
        setNameLabel.text = getString(R.string.fontset_current_profile, FontSets.displaySetName(editingSetName))
        setSubtitle.text = when {
            editingSetName == boundName && editingSetName == globalName -> getString(R.string.fontset_global_and_bound)
            editingSetName == boundName -> getString(R.string.fontset_bound_profile_badge)
            editingSetName == globalName -> getString(R.string.fontset_global_profile_badge)
            else -> ""
        }
        fontSetChips.removeAllViews()
        availableFontSets.forEachIndexed { index, name ->
            val selected = name == editingSetName
            val chip = TextView(this).apply {
                text = FontSets.displaySetName(name) + if (name == globalName) " ✓" else ""
                textSize = 13f
                gravity = android.view.Gravity.CENTER
                minHeight = dp(38)
                setPadding(dp(14), dp(6), dp(14), dp(6))
                setTextColor(settingsColor(if (selected) com.google.android.material.R.attr.colorOnSecondaryContainer else com.google.android.material.R.attr.colorOnSurfaceVariant))
                background = GradientDrawable().apply {
                    cornerRadius = dp(19).toFloat()
                    setColor(settingsColor(if (selected) com.google.android.material.R.attr.colorSecondaryContainer else com.google.android.material.R.attr.colorSurfaceContainerHigh))
                }
                setOnClickListener { if (!selected) requestSwitchFontSet(name) }
            }
            fontSetChips.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (index > 0) marginStart = dp(8)
            })
        }
    }

    private fun buildFontFaceCard(): View {
        fontFaceRows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fontFaceSwitch = com.google.android.material.materialswitch.MaterialSwitch(this).apply {
            contentDescription = getString(R.string.font_face_enable)
            setOnCheckedChangeListener { _, checked ->
                facesEnabled = checked
                updateSaveButtonState()
                refreshFontFacePreview()
            }
        }
        fontFacePreview = TextView(this).apply {
            text = getString(R.string.font_face_preview_sample)
            textSize = 20f
            gravity = android.view.Gravity.CENTER
            setPadding(dp(10), dp(12), dp(10), dp(12))
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            addView(LinearLayout(this@FontsetEditorActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                addView(TextView(this@FontsetEditorActivity).apply {
                    text = getString(R.string.font_face_title)
                    textSize = 16f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(settingsColor(com.google.android.material.R.attr.colorOnSurface))
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(fontFaceSwitch)
            })
            addView(TextView(this@FontsetEditorActivity).apply {
                text = getString(R.string.font_face_description)
                textSize = 12f
                setTextColor(settingsColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
            addView(fontFaceRows, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
            addView(actionTextButton(getString(R.string.font_face_add)) { chooseFontFaceSource() },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
            addView(fontFacePreview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        }
        return MaterialCardView(this).apply {
            radius = dp(20).toFloat()
            cardElevation = 0f
            strokeWidth = 0
            setCardBackgroundColor(settingsColor(com.google.android.material.R.attr.colorSurfaceContainer))
            addView(body)
        }
    }

    private fun actionTextButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 14f
        gravity = android.view.Gravity.CENTER
        minHeight = dp(44)
        setTextColor(settingsColor(androidx.appcompat.R.attr.colorPrimary))
        background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(settingsColor(com.google.android.material.R.attr.colorSecondaryContainer))
        }
        setOnClickListener { onClick() }
    }

    private fun refreshFontFaceRows() {
        if (!::fontFaceRows.isInitialized) return
        fontFaceRows.removeAllViews()
        selectedFaces.forEachIndexed { index, face ->
            val rangeLabel = if (face.ranges.isEmpty()) getString(R.string.font_face_all_characters)
            else FontRangePresets.all.firstOrNull { it.ranges == face.ranges }?.title
                ?: getString(R.string.font_face_custom_ranges, face.ranges.size)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(8), dp(6), dp(8))
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(settingsColor(com.google.android.material.R.attr.colorSurfaceContainerHigh))
                }
                setOnClickListener { editFontFace(index) }
            }
            row.addView(TextView(this).apply {
                text = (index + 1).toString() + ". " + face.displayName + "\n" + rangeLabel
                textSize = 13f
                setTextColor(settingsColor(com.google.android.material.R.attr.colorOnSurface))
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            fun smallAction(label: String, enabled: Boolean, click: () -> Unit) = TextView(this).apply {
                text = label
                textSize = 16f
                gravity = android.view.Gravity.CENTER
                minWidth = dp(36)
                minHeight = dp(40)
                alpha = if (enabled) 1f else 0.35f
                setOnClickListener { if (enabled) click() }
            }
            row.addView(smallAction("↑", index > 0) {
                selectedFaces.add(index - 1, selectedFaces.removeAt(index))
                refreshFontFaceRows(); updateSaveButtonState(); refreshFontFacePreview()
            })
            row.addView(smallAction("↓", index < selectedFaces.lastIndex) {
                selectedFaces.add(index + 1, selectedFaces.removeAt(index))
                refreshFontFaceRows(); updateSaveButtonState(); refreshFontFacePreview()
            })
            row.addView(smallAction("×", true) {
                selectedFaces.removeAt(index)
                refreshFontFaceRows(); updateSaveButtonState(); refreshFontFacePreview()
            })
            fontFaceRows.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (index > 0) topMargin = dp(6)
            })
        }
        fontFaceSwitch.setOnCheckedChangeListener(null)
        fontFaceSwitch.isChecked = facesEnabled
        fontFaceSwitch.setOnCheckedChangeListener { _, checked ->
            facesEnabled = checked
            updateSaveButtonState()
            refreshFontFacePreview()
        }
    }

    private fun refreshFontFacePreview() {
        if (!::fontFacePreview.isInitialized) return
        val config = buildSelectedConfig()
        lifecycleScope.launch {
            val snapshot = runCatching { FontSets.preview(this@FontsetEditorActivity, config, editingSetName) }.getOrNull() ?: return@launch
            fontFacePreview.text = FontFaceSpans.render(getString(R.string.font_face_preview_sample), Typeface.NORMAL, snapshot)
            fontFacePreview.alpha = if (facesEnabled) 1f else 0.62f
        }
    }

    private fun chooseFontFaceSource() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.font_face_add)
            .setItems(arrayOf(getString(R.string.font_face_imported_file), getString(R.string.font_face_system), getString(R.string.font_face_import_file))) { _, which ->
                when (which) {
                    0 -> {
                        if (availableFonts.isEmpty()) toast(getString(R.string.no_fonts_found))
                        else MaterialAlertDialogBuilder(this).setTitle(R.string.font_face_choose_file)
                            .setItems(availableFonts.toTypedArray()) { _, index -> editFontFace(null, FontFace(fileName = availableFonts[index])) }
                            .setNegativeButton(android.R.string.cancel, null).show()
                    }
                    1 -> {
                        val families = SystemFamilies.entries
                        MaterialAlertDialogBuilder(this).setTitle(R.string.font_face_system)
                            .setItems(families.map { it.title }.toTypedArray()) { _, index ->
                                editFontFace(null, FontFace(systemFamily = families[index].id))
                            }.setNegativeButton(android.R.string.cancel, null).show()
                    }
                    2 -> importFontFilesLauncher.launch(arrayOf("font/ttf", "font/otf", "application/octet-stream", "*/*"))
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun editFontFace(index: Int) = editFontFace(index, selectedFaces[index])

    private fun editFontFace(index: Int?, source: FontFace) {
        val allChars = MaterialCheckBox(this).apply {
            text = getString(R.string.font_face_all_characters)
            isChecked = source.ranges.isEmpty()
        }
        val presetChecks = FontRangePresets.all.map { preset ->
            MaterialCheckBox(this).apply {
                text = preset.title
                isChecked = source.ranges == preset.ranges || source.ranges.containsAll(preset.ranges)
                isEnabled = !allChars.isChecked
            }
        }
        allChars.setOnCheckedChangeListener { _, checked -> presetChecks.forEach { it.isEnabled = !checked } }
        val customRangeInput = EditText(this).apply {
            textSize = 14f
            hint = getString(R.string.font_face_custom_range_hint)
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            setText(source.ranges.filterNot { range -> FontRangePresets.all.any { it.ranges.contains(range) } }
                .joinToString(", ") { "U+" + it.location.toString(16).uppercase() + "-U+" + (it.endExclusive - 1).toString(16).uppercase() })
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            addView(allChars)
            presetChecks.forEach { addView(it) }
            addView(customRangeInput, LinearLayout.LayoutParams(matchParent, wrapContent).apply { topMargin = dp(8) })
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.font_face_ranges_title)
            .setView(content)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                runCatching {
                    val custom = parseCustomFontRanges(customRangeInput.text.toString())
                    val ranges = if (allChars.isChecked) emptyList() else presetChecks.flatMapIndexed { i, check ->
                        if (check.isChecked) FontRangePresets.all[i].ranges else emptyList()
                    } + custom
                    val updated = source.copy(ranges = ranges.distinct())
                    if (index == null) {
                        require(selectedFaces.size < 32) { getString(R.string.font_face_limit) }
                        selectedFaces.add(updated)
                    } else selectedFaces[index] = updated
                }.onSuccess {
                    refreshFontFaceRows(); updateSaveButtonState(); refreshFontFacePreview()
                }.onFailure { toast(it.message ?: getString(R.string.font_face_invalid_ranges)) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun parseCustomFontRanges(value: String): List<FontRange> = value.split(',', ';', '\n')
        .map(String::trim).filter(String::isNotEmpty).map { raw ->
            val parts = raw.removePrefix("U+").removePrefix("u+").split('-', limit = 2)
            val start = parts[0].removePrefix("U+").removePrefix("u+").toInt(16)
            val end = if (parts.size == 1) start else parts[1].removePrefix("U+").removePrefix("u+").toInt(16)
            require(start <= end) { getString(R.string.font_face_invalid_ranges) }
            FontRange(start, end - start + 1)
        }

    private fun loadState() {
        availableFontSets = FontSets.listFontSetsBlocking(this)
        if (editingSetName !in availableFontSets) editingSetName = FontSets.DEFAULT_SET_NAME
        fontsetFile = FontSets.configFile(this, editingSetName)
        if (!fontsDir.exists()) fontsDir.mkdirs()
        refreshAvailableFonts()

        fontSetConfig = runCatching { FontSets.readFontSetBlocking(this, editingSetName) }
            .onFailure { toast(it) }
            .getOrDefault(FontSet())
        initialConfig = fontSetConfig
        entries.forEach { entry ->
            selectedFonts[entry.key] = fontSetConfig.fonts[entry.key]?.toMutableList() ?: mutableListOf()
            selectedFontSizes[entry.key] = fontSetConfig.sizes[entry.key] ?: entry.defaultFontSize
        }
        selectedFaces = fontSetConfig.faces.toMutableList()
        initialFaces = fontSetConfig.faces
        facesEnabled = fontSetConfig.facesEnabled
        initialFacesEnabled = fontSetConfig.facesEnabled
        initialFonts = selectedFonts.mapValues { it.value.toList() }
        initialSizes = selectedFontSizes.toMap()
    }

    private fun updateSaveButtonState() {
        val hasChanges = buildSelectedConfig() != initialConfig
        saveMenuItem?.isEnabled = hasChanges
    }

    private fun buildRows() {
        listContainer.removeAllViews()
        rowViews.clear()
        fontSizeViews.clear()
        listContainer.addView(buildFontSetCard(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        listContainer.addView(buildFontFaceCard(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
        })

        val hint = TextView(this).apply {
            text = getString(R.string.fontset_editor_hint)
            textSize = 12f
            setTextColor(settingsColor(android.R.attr.textColorSecondary))
            setPadding(0, 0, 0, dp(8))
        }
        listContainer.addView(hint)

        entries.forEachIndexed { index, entry ->
            val openPicker = { openFontPicker(entry) }
            val openFontSizeEditor = { openFontSizeEditor(entry) }

            val titleRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, dp(12), 0, dp(4))
                setOnClickListener { openPicker() }
            }

            val title = TextView(this).apply {
                text = getString(entry.titleRes)
                setTextColor(settingsColor(android.R.attr.textColorPrimary))
                textSize = 15f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    weight = 1f
                }
            }
            titleRow.addView(title)

            val fontSizeValue = TextView(this).apply {
                textSize = 13f
                setTextColor(settingsColor(android.R.attr.textColorSecondary))
                setPadding(dp(8), 0, dp(4), 0)
                gravity = android.view.Gravity.END
                setOnClickListener { openFontSizeEditor(entry) }
            }
            titleRow.addView(fontSizeValue)

            val fontSizeGear = TextView(this).apply {
                text = "⚙"
                textSize = 14f
                alpha = 0.6f
                setPadding(0, 0, dp(4), 0)
                setOnClickListener { openFontSizeEditor(entry) }
            }
            titleRow.addView(fontSizeGear)

            listContainer.addView(titleRow)

            val preview = TextView(this).apply {
                text = entry.sample
                textSize = 20f
                setPadding(0, dp(4), 0, 0)
                setOnClickListener { openPicker() }
            }
            listContainer.addView(preview)

            val value = TextView(this).apply {
                textSize = 13f
                setTextColor(settingsColor(android.R.attr.textColorSecondary))
                setPadding(0, dp(4), 0, 0)
                setOnClickListener { openPicker() }
            }
            listContainer.addView(value)

            val divider = View(this).apply {
                setBackgroundColor(
                    runCatching { settingsColor(android.R.attr.colorControlNormal) }
                        .getOrDefault(0x33000000)
                )
                alpha = 0.35f
            }
            listContainer.addView(
                divider,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(1)
                )
            )

            rowViews[entry.key] = FontRowViews(preview, value)
            fontSizeViews[entry.key] = fontSizeValue
        }
    }

    private fun refreshRows() {
        entries.forEach { entry ->
            val selected = selectedFonts[entry.key].orEmpty()
            val row = rowViews[entry.key] ?: return@forEach
            row.value.text = if (selected.isEmpty()) {
                ""
            } else {
                selected.joinToString(", ")
            }
            row.value.visibility = if (selected.isEmpty()) View.GONE else View.VISIBLE
            row.preview.typeface = buildTypeface(selected)
            
            // Update font size display
            val fontSizeView = fontSizeViews[entry.key]
            val fontSize = selectedFontSizes[entry.key] ?: entry.defaultFontSize
            fontSizeView?.text = getString(R.string.font_size_value, formatFontSize(fontSize))
        }
        refreshFontSetCard()
        refreshFontFaceRows()
        refreshFontFacePreview()
    }

    private fun openFontPicker(entry: FontEntry) {
        if (availableFonts.isEmpty()) {
            toast(getString(R.string.no_fonts_found))
            return
        }
        val current = selectedFonts[entry.key].orEmpty().filter { it in availableFonts }
        val selectedOrder = current.toMutableList()
        val allOrdered = mutableListOf<String>().apply {
            addAll(selectedOrder)
            addAll(availableFonts.filter { it !in selectedOrder })
        }

        class FontItemHolder(
            row: LinearLayout,
            val order: TextView,
            val checkbox: CheckBox
        ) : RecyclerView.ViewHolder(row)

        val adapter = object : RecyclerView.Adapter<FontItemHolder>() {
            override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): FontItemHolder {
                val row = LinearLayout(this@FontsetEditorActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    val pv = dp(4)
                    setPadding(0, pv, 0, pv)
                }
                val orderLabel = TextView(this@FontsetEditorActivity).apply {
                    width = dp(24)
                }
                val checkBox = MaterialCheckBox(this@FontsetEditorActivity)
                row.addView(orderLabel)
                row.addView(
                    checkBox,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                )

                return FontItemHolder(row, orderLabel, checkBox)
            }

            override fun getItemCount(): Int = allOrdered.size

            override fun onBindViewHolder(holder: FontItemHolder, position: Int) {
                val fontName = allOrdered[position]
                val selectedIndex = selectedOrder.indexOf(fontName)
                val selected = selectedIndex >= 0

                holder.order.text = if (selected) "${selectedIndex + 1}." else ""

                holder.checkbox.setOnCheckedChangeListener(null)
                holder.checkbox.text = fontName
                holder.checkbox.isChecked = selected
                holder.checkbox.setOnCheckedChangeListener { _, checked ->
                    val adapterPos = holder.bindingAdapterPosition
                    if (adapterPos == RecyclerView.NO_POSITION) return@setOnCheckedChangeListener
                    val name = allOrdered[adapterPos]
                    val currentlySelected = name in selectedOrder
                    if (checked) {
                        if (!currentlySelected) {
                            allOrdered.removeAt(adapterPos)
                            val insertPos = selectedOrder.size
                            selectedOrder.add(name)
                            allOrdered.add(insertPos, name)
                            // 精确刷新受影响的 item
                            notifyItemRemoved(adapterPos)
                            notifyItemInserted(insertPos)
                        }
                    } else {
                        if (currentlySelected) {
                            selectedOrder.remove(name)
                            allOrdered.removeAt(adapterPos)
                            allOrdered.add(name)
                            // 精确刷新受影响的 item
                            notifyItemRemoved(adapterPos)
                            notifyItemInserted(allOrdered.size - 1)
                        }
                    }
                }
            }
        }

        val recycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@FontsetEditorActivity)
            this.adapter = adapter
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }

        val itemTouchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN,
            0
        ) {
            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from < 0 || to < 0) return false

                val selectedCount = selectedOrder.size
                if (from >= selectedCount || to >= selectedCount) return false

                val moving = allOrdered.removeAt(from)
                allOrdered.add(to, moving)

                selectedOrder.clear()
                selectedOrder.addAll(allOrdered.take(selectedCount))

                adapter.notifyItemMoved(from, to)
                // 只刷新受影响的 item 范围
                val minPos = minOf(from, to)
                val maxPos = maxOf(from, to)
                adapter.notifyItemRangeChanged(minPos, maxPos - minPos + 1)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && viewHolder != null) {
                    // 高亮拖拽中的 item
                    viewHolder.itemView.alpha = 0.85f
                    viewHolder.itemView.translationZ = 10f
                    // 添加背景色增强反馈
                    viewHolder.itemView.setBackgroundColor(
                        this@FontsetEditorActivity.settingsColor(android.R.attr.colorControlHighlight)
                    )
                }
            }

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                // 恢复外观
                viewHolder.itemView.alpha = 1.0f
                viewHolder.itemView.translationZ = 0f
                viewHolder.itemView.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            }

            // 启用长按拖拽
            override fun isLongPressDragEnabled(): Boolean = true
        })
        itemTouchHelper.attachToRecyclerView(recycler)

        MaterialAlertDialogBuilder(this)
            .setTitle(entry.titleRes)
            .setView(recycler)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                selectedFonts[entry.key] = selectedOrder.toMutableList()
                updateSaveButtonState()
                refreshRows()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openFontSizeEditor(entry: FontEntry) {
        val currentSize = selectedFontSizes[entry.key] ?: entry.defaultFontSize
        val minSize = 8f
        val maxSize = 72f
        
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(8))
        }
        
        val seekBar = org.fcitx.fcitx5.android.ui.common.SettingsSlider(this).apply {
            max = (maxSize - minSize).toInt()
            progress = (currentSize - minSize).toInt().coerceIn(0, max)
            setPadding(0, dp(16), 0, dp(8))
        }
        
        val sizeDisplay = TextView(this).apply {
            textSize = 24f
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
            text = getString(R.string.font_size_value, formatFontSize(currentSize))
        }
        // The slider moves in whole sp. Keep a fractional size such as the 10.67 sp default
        // until the user actually moves it, instead of truncating it on OK.
        var pendingSize = currentSize
        
        val previewText = TextView(this).apply {
            text = entry.sample
            textSize = currentSize
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(16), 0, dp(8))
            typeface = buildTypeface(selectedFonts[entry.key].orEmpty())
        }
        
        val hint = TextView(this).apply {
            text = getString(R.string.font_size_editor_hint, minSize.toInt(), maxSize.toInt())
            textSize = 12f
            setTextColor(settingsColor(android.R.attr.textColorSecondary))
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(8), 0, 0)
        }
        
        container.addView(seekBar)
        container.addView(sizeDisplay)
        container.addView(previewText)
        container.addView(hint)
        
        seekBar.setOnSeekBarChangeListener(object : org.fcitx.fcitx5.android.ui.common.SettingsSlider.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: org.fcitx.fcitx5.android.ui.common.SettingsSlider, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val newSize = minSize + progress
                pendingSize = newSize
                sizeDisplay.text = getString(R.string.font_size_value, formatFontSize(newSize))
                previewText.textSize = newSize
            }
            override fun onStartTrackingTouch(seekBar: org.fcitx.fcitx5.android.ui.common.SettingsSlider) {}
            override fun onStopTrackingTouch(seekBar: org.fcitx.fcitx5.android.ui.common.SettingsSlider) {}
        })
        
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.font_size_editor_title, getString(entry.titleRes)))
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                selectedFontSizes[entry.key] = pendingSize.coerceIn(minSize, maxSize)
                updateSaveButtonState()
                refreshRows()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.reset) { _, _ ->
                selectedFontSizes[entry.key] = entry.defaultFontSize
                updateSaveButtonState()
                refreshRows()
            }
            .show()
    }

    private fun saveFontset(onSaved: (() -> Unit)? = null) {
        val saving = buildSelectedConfig()
        if (saving == initialConfig) {
            onSaved?.invoke()
            return
        }
        saveMenuItem?.isEnabled = false
        lifecycleScope.launch {
            runCatching { FontSets.saveFontSet(this@FontsetEditorActivity, editingSetName, saving) }
                .onSuccess {
                    fontSetConfig = saving
                    initialConfig = saving
                    initialFonts = selectedFonts.mapValues { it.value.toList() }
                    initialSizes = selectedFontSizes.toMap()
                    initialFaces = selectedFaces.toList()
                    initialFacesEnabled = facesEnabled
                    FontProviders.markNeedsRefresh()
                    toast(getString(R.string.fontset_saved_at))
                    refreshFontSetCard()
                    refreshActionBarSubtitle()
                    updateSaveButtonState()
                    onSaved?.invoke()
                }
                .onFailure { error ->
                    updateSaveButtonState()
                    val message = when (error) {
                        is java.io.IOException -> getString(R.string.fontset_save_failed_io_error)
                        is SecurityException -> getString(R.string.fontset_save_failed_permission_error)
                        else -> getString(R.string.fontset_save_failed_unknown_error, error.message.orEmpty())
                    }
                    toast(message)
                    android.util.Log.e("FontsetEditor", "Failed to save fontset", error)
                }
        }
    }

    private fun requestSwitchFontSet(target: String) {
        if (target == editingSetName) return
        if (buildSelectedConfig() == initialConfig) {
            switchFontSet(target)
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.fontset_unsaved_title)
            .setMessage(getString(R.string.fontset_unsaved_message, FontSets.displaySetName(editingSetName)))
            .setPositiveButton(R.string.fontset_save_and_switch) { _, _ -> saveFontset { switchFontSet(target) } }
            .setNegativeButton(R.string.fontset_discard_and_switch) { _, _ -> switchFontSet(target) }
            .setNeutralButton(android.R.string.cancel, null)
            .show()
    }

    private fun switchFontSet(target: String) {
        if (target !in FontSets.listFontSetsBlocking(this)) return
        editingSetName = target
        loadState()
        refreshActionBarSubtitle()
        buildRows()
        refreshRows()
        updateSaveButtonState()
    }

    private fun selectAsGlobal() {
        val select: () -> Unit = {
            lifecycleScope.launch {
                runCatching { FontSets.selectGlobalFontSet(this@FontsetEditorActivity, editingSetName) }
                    .onSuccess {
                        refreshFontSetCard()
                        refreshActionBarSubtitle()
                        toast(getString(R.string.fontset_global_selected, FontSets.displaySetName(editingSetName)))
                    }
                    .onFailure { toast(it.message ?: getString(R.string.fontset_operation_failed)) }
            }
        }
        if (buildSelectedConfig() != initialConfig) saveFontset(select) else select()
    }

    private fun createFontSet() {
        val input = EditText(this).apply {
            hint = getString(R.string.fontset_name_hint)
            inputType = android.text.InputType.TYPE_CLASS_TEXT
        }
        val copyCurrent = MaterialCheckBox(this).apply {
            text = getString(R.string.fontset_copy_current)
            isChecked = true
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(4))
            addView(input)
            addView(copyCurrent, LinearLayout.LayoutParams(matchParent, wrapContent).apply { topMargin = dp(8) })
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.fontset_create)
            .setView(content)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show().also { dialog ->
                dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val name = input.text.toString().trim()
                    if (name.isEmpty()) {
                        input.error = getString(R.string.fontset_name_required)
                        return@setOnClickListener
                    }
                    lifecycleScope.launch {
                        runCatching {
                            FontSets.createFontSet(this@FontsetEditorActivity, name,
                                if (copyCurrent.isChecked) buildSelectedConfig() else FontSet(),
                                sourceName = editingSetName.takeIf { copyCurrent.isChecked })
                        }.onSuccess { created ->
                            dialog.dismiss()
                            switchFontSet(created)
                            toast(getString(R.string.fontset_created, FontSets.displaySetName(created)))
                        }.onFailure { input.error = it.message ?: getString(R.string.fontset_operation_failed) }
                    }
                }
            }
    }

    private fun manageFontSet() {
        val isDefault = editingSetName == FontSets.DEFAULT_SET_NAME
        val actions = buildList {
            add(getString(R.string.fontset_duplicate))
            if (!isDefault) {
                add(getString(R.string.fontset_rename))
                add(getString(R.string.fontset_delete))
            }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(FontSets.displaySetName(editingSetName))
            .setItems(actions.toTypedArray()) { _, which ->
                when (actions[which]) {
                    getString(R.string.fontset_duplicate) -> createFontSet()
                    getString(R.string.fontset_rename) -> renameFontSet()
                    getString(R.string.fontset_delete) -> confirmDeleteFontSet()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun renameFontSet() {
        val oldName = editingSetName
        val input = EditText(this).apply {
            setText(oldName)
            setSelection(text.length)
            hint = getString(R.string.fontset_name_hint)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.fontset_rename)
            .setView(input)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show().also { dialog ->
                dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val newName = input.text.toString().trim()
                    lifecycleScope.launch {
                        runCatching { FontSets.renameFontSet(this@FontsetEditorActivity, oldName, newName) }
                            .onSuccess { renamed ->
                                dialog.dismiss()
                                editingSetName = renamed
                                switchFontSet(renamed)
                                toast(getString(R.string.fontset_renamed, FontSets.displaySetName(renamed)))
                            }
                            .onFailure { input.error = it.message ?: getString(R.string.fontset_operation_failed) }
                    }
                }
            }
    }

    private fun confirmDeleteFontSet() {
        val deleting = editingSetName
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.fontset_delete_title, FontSets.displaySetName(deleting)))
            .setMessage(R.string.fontset_delete_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.fontset_delete) { _, _ ->
                lifecycleScope.launch {
                    runCatching { FontSets.deleteFontSet(this@FontsetEditorActivity, deleting) }
                        .onSuccess {
                            val target = FontSets.activeGlobalSetName(this@FontsetEditorActivity)
                            switchFontSet(target)
                            toast(R.string.fontset_deleted)
                        }
                        .onFailure { toast(it.message ?: getString(R.string.fontset_operation_failed)) }
                }
            }
            .show()
    }

    private fun importFonts(uris: List<Uri>) {
        if (uris.isEmpty()) return
        lifecycleScope.launch {
            val (imported, failures) = withContext(Dispatchers.IO) {
                val ok = mutableListOf<String>()
                val failed = mutableListOf<String>()
                uris.forEach { uri ->
                    runCatching { FontSets.importFont(this@FontsetEditorActivity, uri) }
                        .onSuccess(ok::add)
                        .onFailure { failed += it.message ?: getString(R.string.fontset_import_failed) }
                }
                ok to failed
            }
            refreshAvailableFonts()
            refreshRows()
            val summary = buildList {
                if (imported.isNotEmpty()) add(getString(R.string.fontset_files_imported, imported.size))
                if (failures.isNotEmpty()) add(failures.joinToString("\n"))
            }.joinToString("\n")
            if (summary.isNotEmpty()) toast(summary)
        }
    }

    private fun refreshAvailableFonts() {
        val profileDir = FontSets.themeProfileFile(this, editingSetName)?.parentFile
        availableFonts = (fontsDir.listFiles().orEmpty().asList() + profileDir?.listFiles().orEmpty().asList())
            .filter { it.isFile && FontSet.validFileName(it.name) }
            .map { it.name }.distinct().sorted()
    }

    private fun manageFontFiles() {
        refreshAvailableFonts()
        if (availableFonts.isEmpty()) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.fontset_files)
                .setMessage(R.string.fontset_no_files)
                .setPositiveButton(R.string.fontset_import_files) { _, _ ->
                    importFontFilesLauncher.launch(arrayOf("font/ttf", "font/otf", "application/octet-stream", "*/*"))
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.fontset_file_manage_hint)
            .setItems(availableFonts.toTypedArray()) { _, index -> confirmDeleteFontFile(availableFonts[index]) }
            .setPositiveButton(R.string.fontset_import_files) { _, _ ->
                importFontFilesLauncher.launch(arrayOf("font/ttf", "font/otf", "application/octet-stream", "*/*"))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmDeleteFontFile(name: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.fontset_delete_file_title, name))
            .setMessage(R.string.fontset_delete_file_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.fontset_delete_file) { _, _ ->
                lifecycleScope.launch {
                    runCatching { FontSets.deleteFont(this@FontsetEditorActivity, name) }
                        .onSuccess {
                            refreshAvailableFonts()
                            refreshRows()
                            toast(R.string.fontset_file_deleted)
                        }
                        .onFailure { toast(it.message ?: getString(R.string.fontset_operation_failed)) }
                }
            }
            .show()
    }

    private fun launchExportFontSet() {
        pendingExportSetName = editingSetName
        exportFontSetLauncher.launch(FontSets.displaySetName(editingSetName) + "-fontset.zip")
    }

    private fun exportFontSet(uri: Uri) {
        val setName = pendingExportSetName
        val config = buildSelectedConfig()
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openOutputStream(uri)?.use { output ->
                        FontSetArchive.exportToZip(this@FontsetEditorActivity, setName, config, output).getOrThrow()
                    } ?: error(getString(R.string.fontset_export_failed))
                }
            }
            result.onSuccess { exported ->
                val missing = if (exported.missingFonts.isEmpty()) "" else "\n" + exported.missingFonts.joinToString()
                toast(getString(R.string.fontset_exported, exported.setName, exported.packedFontCount) + missing)
            }.onFailure { toast(getString(R.string.fontset_export_failed_detail, it.message.orEmpty())) }
        }
    }

    private fun shareFontSet() {
        val setName = editingSetName
        val config = buildSelectedConfig()
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val directory = File(cacheDir, "shared").apply { check(isDirectory || mkdirs()) }
                    val safeName = FontSets.displaySetName(setName).replace(Regex("[^\\p{L}\\p{N}._ -]"), "_")
                    val file = File(directory, safeName + "-fontset.zip")
                    FileOutputStream(file).use { FontSetArchive.exportToZip(this@FontsetEditorActivity, setName, config, it).getOrThrow() }
                    file
                }
            }
            result.onSuccess { file ->
                val uri = FileProvider.getUriForFile(this@FontsetEditorActivity,
                    BuildConfig.APPLICATION_ID + ".share.fileprovider", file)
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "application/zip"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(send, getString(R.string.fontset_share_title)))
            }.onFailure { toast(getString(R.string.fontset_export_failed_detail, it.message.orEmpty())) }
        }
    }

    private fun importFontSet(uri: Uri) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openInputStream(uri)?.use { FontSetArchive.importFromFile(this@FontsetEditorActivity, it).getOrThrow() }
                        ?: error(getString(R.string.fontset_import_failed))
                }
            }
            result.onSuccess { imported ->
                refreshAvailableFonts()
                refreshRows()
                toast(getString(R.string.fontset_imported, FontSets.displaySetName(imported.setName),
                    imported.importedFontCount + imported.reusedFontCount))
            }.onFailure { toast(getString(R.string.fontset_import_failed_detail, it.message.orEmpty())) }
        }
    }


    private fun buildTypeface(fontNames: List<String>): Typeface? {
        val files = fontNames.map { FontSets.fontFile(this, it, editingSetName) }.filter { it.exists() }
        if (files.isEmpty()) return null

        return runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                val firstFont = Font.Builder(files.first()).build()
                var builder = Typeface.CustomFallbackBuilder(
                    FontFamily.Builder(firstFont).build()
                )
                files.drop(1).forEach { file ->
                    val family = FontFamily.Builder(Font.Builder(file).build()).build()
                    builder = builder.addCustomFallback(family)
                }
                builder.build()
            } else {
                Typeface.createFromFile(files.first())
            }
        }.getOrNull()
    }

    companion object {
        private const val MENU_SAVE_ID = 1001
        private const val STATE_SET_NAME = "fontset_editor_name"

        /** Show the stored size (10.67 sp, 20 sp) instead of truncating it to whole sp. */
        internal fun formatFontSize(size: Float): String {
            if (!size.isFinite()) return size.toString()
            return java.math.BigDecimal(size.toString())
                .setScale(2, java.math.RoundingMode.HALF_UP)
                .stripTrailingZeros()
                .toPlainString()
        }
    }
}
