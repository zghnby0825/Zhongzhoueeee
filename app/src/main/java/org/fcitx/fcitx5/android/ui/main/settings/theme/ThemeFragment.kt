/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.Keep
import androidx.appcompat.app.AlertDialog
import androidx.core.view.updateLayoutParams
import androidx.core.text.buildSpannedString
import androidx.core.text.color
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentContainerView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeBundleArchive
import org.fcitx.fcitx5.android.data.theme.ThemeFamily
import org.fcitx.fcitx5.android.data.theme.ThemeFilesManager
import org.fcitx.fcitx5.android.data.theme.ThemeKits
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.candidates.candidateSurface
import org.fcitx.fcitx5.android.input.font.FontRole
import org.fcitx.fcitx5.android.input.font.ShellFonts
import org.fcitx.fcitx5.android.ui.common.withLoadingDialog
import org.fcitx.fcitx5.android.ui.main.withSettingsPage
import org.fcitx.fcitx5.android.utils.importErrorDialog
import org.fcitx.fcitx5.android.utils.isDarkMode
import org.fcitx.fcitx5.android.utils.queryFileName
import org.fcitx.fcitx5.android.utils.settingsColor
import org.fcitx.fcitx5.android.utils.toast
import splitties.dimensions.dp
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.wrapContent
import org.fcitx.fcitx5.android.ui.main.settings.theme.CustomThemeActivity.EditorInput

class ThemeFragment : Fragment() {

    private var scrollView: NestedScrollView? = null
    private var previewUi: KeyboardPreviewUi? = null
    private var activeThemeLabel: TextView? = null
    private var sunButton: ImageView? = null
    private var moonButton: ImageView? = null
    private var keyboardStyleHeader: View? = null
    private var horizontalAdapter: ThemeFamilyAdapter? = null
    private var allThemesDialog: AlertDialog? = null
    private var allThemesGridAdapter: ThemeFamilyAdapter? = null

    private var previewDarkMode: Boolean = false
    private var beingExported: Theme.Custom? = null
    private var beingExportedDark: Theme.Custom? = null
    private var exportAsFullBundle: Boolean = false

    private lateinit var customEditorLauncher: ActivityResultLauncher<EditorInput?>
    private lateinit var monetEditorLauncher: ActivityResultLauncher<Theme.Monet>
    private lateinit var importLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var exportLauncher: ActivityResultLauncher<String>
    private lateinit var exportBundleLauncher: ActivityResultLauncher<String>
    private lateinit var shareImportManager: ThemeShareImportManager

    @Keep
    private val onThemeChangeListener = ThemeManager.OnThemeChangeListener {
        viewLifecycleOwner.lifecycleScope.launch {
            refreshPreviewAndSelection()
        }
    }

    @Keep
    private val onThemeListChangeListener = ThemeManager.OnThemeListChangeListener {
        viewLifecycleOwner.lifecycleScope.launch {
            refreshFamilies()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        previewDarkMode = savedInstanceState?.getBoolean(STATE_PREVIEW_DARK)
            ?: if (ThemeManager.prefs.followSystemDayNightTheme.getValue()) {
                resources.configuration.isDarkMode()
            } else {
                ThemeManager.prefs.fixedDarkMode.getValue()
            }

        shareImportManager = ThemeShareImportManager(
            fragment = this,
            previewViewProvider = {
                view?.findViewWithTag("theme_preview_capture")
            }
        ) { _, theme, migrated ->
            onThemeImported(theme, migrated)
        }

        customEditorLauncher = registerForActivityResult(CustomThemeActivity.Contract()) { result ->
            if (result == null) return@registerForActivityResult
            refreshFamilies()
        }

        monetEditorLauncher = registerForActivityResult(MonetThemeEditorActivity.Contract()) { result ->
            if (result == null) return@registerForActivityResult
            lifecycleScope.launch {
                ThemeManager.refreshThemes()
                refreshFamilies()
            }
        }

        importLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) importThemes(uris.distinct())
        }

        exportLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
            if (uri != null) writeExportedThemeToUri(uri, fullBundle = false)
        }
        exportBundleLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
            if (uri != null) writeExportedThemeToUri(uri, fullBundle = true)
        }
    }

    private fun importThemes(uris: List<Uri>) {
        val ctx = requireContext()
        val resolver = ctx.contentResolver
        viewLifecycleOwner.lifecycleScope.withLoadingDialog(ctx) {
            val (successes, failures) = withContext(Dispatchers.IO) {
                val successes = mutableListOf<String>()
                val failures = mutableListOf<String>()
                val reservedNames = mutableSetOf<String>()
                for (uri in uris) {
                    var name = uri.lastPathSegment.orEmpty()
                    try {
                        val displayName = resolver.queryFileName(uri)
                        name = displayName ?: name
                        val ext = displayName.orEmpty().substringAfterLast('.', "").lowercase()
                        require(ext.isEmpty() || ext == "zip" || ext == ThemeBundleArchive.FILE_EXTENSION) {
                            ctx.getString(R.string.exception_theme_filename, name)
                        }
                        val bytes = resolver.openInputStream(uri)?.use(ThemeBundleArchive::readArchive)
                            ?: error(ctx.getString(R.string.theme_import_file_unreadable))
                        val message = if (ThemeBundleArchive.containsBundleManifest(bytes)) {
                            val imported = ThemeBundleArchive.importBundle(bytes, reservedNames).getOrThrow()
                            reservedNames += imported.themes.map { it.name }
                            ctx.getString(R.string.theme_bundle_imported, imported.themes.first().name)
                        } else {
                            val (_, theme, migrated) = ThemeFilesManager.importTheme(bytes, reservedNames = reservedNames).getOrThrow()
                            reservedNames += theme.name
                            ctx.getString(if (migrated) R.string.theme_migrated else R.string.theme_zip_imported, theme.name)
                        }
                        successes += message
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failures += ctx.getString(R.string.theme_file_operation_error, name, e.localizedMessage ?: e.toString())
                    }
                }
                successes to failures
            }
            // A bundle can write resources before a later entry fails validation.
            ThemeManager.refreshThemes()
            refreshFamilies()
            val summary = ctx.getString(R.string.theme_batch_import_summary, successes.size, failures.size)
            when {
                failures.isNotEmpty() -> {
                    val details = failures.joinToString("\n")
                    ctx.importErrorDialog(if (uris.size == 1) details else "$summary\n\n$details")
                }
                uris.size == 1 -> ctx.toast(successes.single())
                else -> ctx.toast(summary)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_PREVIEW_DARK, previewDarkMode)
    }

    private fun fitPreviewWithin(maxWidth: Int, maxHeight: Int) {
        val ui = previewUi ?: return
        ui.setSizeScale(1f)
        val width = ui.intrinsicWidth
        val height = ui.intrinsicHeight
        if (width <= 0 || height <= 0 || maxWidth <= 0 || maxHeight <= 0) return
        ui.setSizeScale(minOf(maxWidth.toFloat() / width, maxHeight.toFloat() / height, 1f))
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = with(requireContext()) {
        val initialFamily = ThemeManager.activeThemeFamily()
        val initialTheme = initialFamily.themeFor(previewDarkMode)

        val previewUi = KeyboardPreviewUi(this, initialTheme)
            .also { this@ThemeFragment.previewUi = it }

        val previewClip = MaterialCardView(this).apply {
            radius = dp(12).toFloat()
            cardElevation = 0f
            strokeWidth = 0
            setCardBackgroundColor(Color.TRANSPARENT)
            addView(previewUi.root, FrameLayout.LayoutParams(matchParent, wrapContent))
        }

        val activeLabel = TextView(this).apply {
            textSize = 13.5f
            setTextColor(settingsColor(com.google.android.material.R.attr.colorOnSurface))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }.also { activeThemeLabel = it }

        val sunBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_baseline_light_mode_24)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(12), dp(6), dp(12), dp(6))
            contentDescription = getString(R.string.light_mode_theme)
            setOnClickListener { setPreviewMode(dark = false, userTapped = true) }
        }.also { sunButton = it }

        val moonBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_baseline_dark_mode_24)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(12), dp(6), dp(12), dp(6))
            contentDescription = getString(R.string.dark_mode_theme)
            setOnClickListener { setPreviewMode(dark = true, userTapped = true) }
        }.also { moonButton = it }

        val togglePill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(3), dp(3), dp(3), dp(3))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(settingsColor(com.google.android.material.R.attr.colorSurfaceContainerHigh))
            }
            addView(sunBtn, LinearLayout.LayoutParams(dp(44), dp(32)))
            addView(moonBtn, LinearLayout.LayoutParams(dp(44), dp(32)))
        }

        val previewFooter = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(10), dp(2), dp(2))
            addView(activeLabel, LinearLayout.LayoutParams(0, wrapContent, 1f).apply {
                marginEnd = dp(8)
            })
            addView(togglePill, LinearLayout.LayoutParams(wrapContent, wrapContent))
        }

        val previewCard = MaterialCardView(this).apply {
            tag = "theme_preview_capture"
            radius = dp(18).toFloat()
            cardElevation = 0f
            strokeWidth = 0
            setCardBackgroundColor(settingsColor(com.google.android.material.R.attr.colorSurfaceContainerHigh))
            val inner = LinearLayout(this@with).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(12), dp(12), dp(12))
                addView(previewClip, LinearLayout.LayoutParams(matchParent, wrapContent))
                addView(previewFooter, LinearLayout.LayoutParams(matchParent, wrapContent))
            }
            addView(inner, FrameLayout.LayoutParams(matchParent, wrapContent))
        }

        // 中部：主题库（横向滑动）
        val libraryHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(18), dp(16), dp(10))
            addView(TextView(this@with).apply {
                setText(R.string.theme_library)
                textSize = 17f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(settingsColor(com.google.android.material.R.attr.colorOnSurface))
            }, LinearLayout.LayoutParams(0, wrapContent, 1f))
            addView(LinearLayout(this@with).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(this@with).apply {
                    text = "配对"
                    textSize = 14f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(settingsColor(android.R.attr.colorAccent))
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                }, LinearLayout.LayoutParams(wrapContent, wrapContent))
                setOnClickListener { showPairDialog() }
            }, LinearLayout.LayoutParams(wrapContent, wrapContent))
            addView(LinearLayout(this@with).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), dp(4), dp(2), dp(4))
                addView(TextView(this@with).apply {
                    text = "全部皮肤"
                    textSize = 14f
                    typeface = Typeface.DEFAULT_BOLD
                setTextColor(settingsColor(android.R.attr.colorAccent))
                })
                addView(ImageView(this@with).apply {
                    setImageResource(R.drawable.ic_settings_chevron)
                    imageTintList = ColorStateList.valueOf(settingsColor(android.R.attr.colorAccent))
                }, LinearLayout.LayoutParams(dp(18), dp(18)))
                setOnClickListener { showAllThemesDialog() }
            }, LinearLayout.LayoutParams(wrapContent, wrapContent))
        }

        val hAdapter = ThemeFamilyAdapter(
            horizontal = true,
            onSelect = { family -> onFamilySelected(family) },
            onMore = { family, _ -> showFamilyMenu(family) }
        ).also { horizontalAdapter = it }

        val horizontalList = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@with, LinearLayoutManager.HORIZONTAL, false)
            adapter = hAdapter
            clipToPadding = false
            setPadding(dp(16), 0, dp(16), 0)
            isNestedScrollingEnabled = false
            addItemDecoration(object : RecyclerView.ItemDecoration() {
                override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
                    val pos = parent.getChildAdapterPosition(view)
                    if (pos > 0) outRect.left = dp(12)
                }
            })
        }

        val swipeHint = TextView(this).apply {
            text = "左右滑动，选择喜欢的皮肤"
            textSize = 12.5f
            gravity = Gravity.CENTER
            setTextColor(settingsColor(android.R.attr.colorAccent))
            setPadding(dp(16), dp(10), dp(16), dp(8))
        }

        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(2), dp(16), dp(8))
            addView(
                themeActionButton(R.string.new_theme, R.drawable.ic_baseline_plus_24) { showAddThemeDialog() },
                LinearLayout.LayoutParams(0, wrapContent, 1f).apply { marginEnd = dp(10) }
            )
            addView(
                themeActionButton(R.string.share, R.drawable.ic_baseline_share_24) {
                    shareImportManager.shareActiveThemeFromMenu()
                },
                LinearLayout.LayoutParams(0, wrapContent, 1f)
            )
        }

        // 下部：键盘样式（内嵌 ThemeSettingsFragment）
        val styleHeader = TextView(this).apply {
            setText(R.string.keyboard_style)
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(settingsColor(com.google.android.material.R.attr.colorOnSurface))
            setPadding(dp(16), dp(14), dp(16), dp(4))
        }.also { keyboardStyleHeader = it }

        val styleContainer = FragmentContainerView(this).apply {
            id = R.id.theme_keyboard_style_container
        }

        val contentColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(previewCard, LinearLayout.LayoutParams(matchParent, wrapContent).apply {
                setMargins(dp(16), dp(8), dp(16), 0)
            })
            addView(libraryHeader, LinearLayout.LayoutParams(matchParent, wrapContent))
            addView(horizontalList, LinearLayout.LayoutParams(matchParent, wrapContent))
            addView(swipeHint, LinearLayout.LayoutParams(matchParent, wrapContent))
            addView(actionsRow, LinearLayout.LayoutParams(matchParent, wrapContent))
            addView(styleHeader, LinearLayout.LayoutParams(matchParent, wrapContent))
            addView(styleContainer, LinearLayout.LayoutParams(matchParent, wrapContent))
            setPadding(0, 0, 0, dp(24))
        }

        val scroll = NestedScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(settingsColor(com.google.android.material.R.attr.colorSurface))
            addView(contentColumn, FrameLayout.LayoutParams(matchParent, wrapContent))
            var fittedWidth = 0
            var fittedHeight = 0
            addOnLayoutChangeListener { view, left, _, right, _, _, _, _, _ ->
                val width = right - left
                // The test sheet's IME resizes the scroll viewport, but the activity's window
                // configuration still tracks real resizes such as rotation and split screen.
                val config = resources.configuration
                val windowHeight = if (config.screenHeightDp > 0) dp(config.screenHeightDp) else resources.displayMetrics.heightPixels
                val fraction = if (config.orientation == Configuration.ORIENTATION_LANDSCAPE) 0.42f else 0.46f
                val maxHeight = (windowHeight * fraction).toInt()
                if (width <= 0 || maxHeight <= 0 || (fittedWidth == width && fittedHeight == maxHeight)) {
                    return@addOnLayoutChangeListener
                }
                fittedWidth = width
                fittedHeight = maxHeight
                view.post {
                    if (view.isAttachedToWindow) fitPreviewWithin((width - dp(56)).coerceAtLeast(1), maxHeight)
                }
            }
        }.also { scrollView = it }

        if (childFragmentManager.findFragmentById(R.id.theme_keyboard_style_container) == null) {
            childFragmentManager.beginTransaction()
                .replace(R.id.theme_keyboard_style_container, ThemeSettingsFragment())
                .commitNowAllowingStateLoss()
        }

        refreshFamilies()
        updateToggleVisuals()

        if (arguments?.getBoolean("showKeyboardStyle") == true) scroll.post { scrollToKeyboardStyle() }

        withSettingsPage(scroll)
    }

    private fun themeActionButton(label: Int, icon: Int, onClick: () -> Unit) =
        MaterialButton(requireContext(), null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            val ctx = requireContext()
            setText(label)
            setIconResource(icon)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = dp(6)
            iconSize = dp(18)
            cornerRadius = dp(12)
            insetTop = 0
            insetBottom = 0
            minimumHeight = dp(40)
            minHeight = dp(40)
            textSize = 13.5f
            backgroundTintList = ColorStateList.valueOf(ctx.settingsColor(com.google.android.material.R.attr.colorSurfaceContainerHigh))
            strokeColor = ColorStateList.valueOf(ctx.settingsColor(com.google.android.material.R.attr.colorOutlineVariant))
            strokeWidth = dp(1)
            setTextColor(ctx.settingsColor(com.google.android.material.R.attr.colorOnSurface))
            iconTint = ColorStateList.valueOf(ctx.settingsColor(android.R.attr.colorAccent))
            setOnClickListener { onClick() }
        }

    private fun setPreviewMode(dark: Boolean, userTapped: Boolean) {
        previewDarkMode = dark
        updateToggleVisuals()
        val family = ThemeManager.activeThemeFamily()
        if (userTapped && !ThemeManager.prefs.followSystemDayNightTheme.getValue()) {
            // 未开启「跟随系统夜间模式」时，点太阳/月亮直接固定为亮色或暗色并立即应用。
            ThemeManager.setFixedAppearanceDark(dark)
        }
        if (userTapped && !family.isDualMode) {
            val onlyLabel = if (family.light != null) "浅色" else "深色"
            val missingLabel = if (family.light != null) "深色" else "浅色"
            requireContext().toast("当前主题仅含${onlyLabel}版本，点卡片右上角 ⋮ 可添加${missingLabel}版")
        }
        previewUi?.setTheme(family.themeFor(previewDarkMode))
    }

    private fun updateToggleVisuals() {
        val ctx = context ?: return
        val accent = ctx.settingsColor(android.R.attr.colorAccent)
        val muted = ctx.settingsColor(com.google.android.material.R.attr.colorOnSurfaceVariant)
        val activeBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = ctx.dp(15).toFloat()
            setColor(ctx.settingsColor(com.google.android.material.R.attr.colorSurfaceContainerHigh))
        }
        sunButton?.apply {
            background = if (!previewDarkMode) activeBg else null
            imageTintList = ColorStateList.valueOf(if (!previewDarkMode) accent else muted)
        }
        moonButton?.apply {
            background = if (previewDarkMode) activeBg else null
            imageTintList = ColorStateList.valueOf(if (previewDarkMode) accent else muted)
        }
    }

    private fun refreshFamilies() {
        val families = ThemeManager.getAllThemeFamilies()
        val active = ThemeManager.activeThemeFamily(families)
        horizontalAdapter?.submit(families, active.id)
        allThemesGridAdapter?.submit(families, active.id)
        refreshPreviewAndSelection(active)
    }

    private fun refreshPreviewAndSelection(familyOverride: ThemeFamily? = null) {
        val family = familyOverride ?: ThemeManager.activeThemeFamily()
        if (!ThemeManager.prefs.followSystemDayNightTheme.getValue()) {
            previewDarkMode = ThemeManager.prefs.fixedDarkMode.getValue()
        }
        activeThemeLabel?.text = "使用中 · ${family.displayName}"
        horizontalAdapter?.updateActive(family.id)
        allThemesGridAdapter?.updateActive(family.id)
        previewUi?.setTheme(family.themeFor(previewDarkMode))
        updateToggleVisuals()
    }

    private fun onFamilySelected(family: ThemeFamily) {
        if (family.isRandom) {
            randomizeTheme()
            return
        }
        ThemeManager.selectThemeFamily(family)
        refreshPreviewAndSelection(family)
    }

    private fun randomizeTheme() {
        val ctx = requireContext()
        lifecycleScope.withLoadingDialog(ctx) {
            val result = ThemeManager.randomizeTheme()
            ThemeManager.selectThemeFamily(
                ThemeFamily("__random__", result.theme.name,
                    light = if (!result.theme.isDark) result.theme else null,
                    dark = if (result.theme.isDark) result.theme else null)
            )
            refreshFamilies()
            ctx.toast("已生成随机主题（评分 ${result.score.total}）")
        }
    }

    private fun showAllThemesDialog() {
        val ctx = requireContext()
        allThemesDialog?.dismiss()
        val families = ThemeManager.getAllThemeFamilies()
        val active = ThemeManager.activeThemeFamily(families)
        var selection: Set<String>? = null
        lateinit var dialog: AlertDialog

        fun updateSelection(ids: Set<String>?) {
            selection = ids
            val current = ThemeManager.getAllThemeFamilies()
            val eligible = current.filter { it.deletableThemes.isNotEmpty() }.mapTo(mutableSetOf()) { it.id }
            allThemesGridAdapter?.updateDeletionSelection(ids)
            dialog.setTitle(
                if (ids == null) getString(R.string.theme_all_skins_count, current.size)
                else getString(R.string.theme_batch_delete_count, ids.size)
            )
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).apply {
                setText(when {
                    ids == null -> R.string.new_theme
                    ids == eligible -> R.string.theme_batch_clear_selection
                    else -> R.string.theme_batch_select_all
                })
            }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).apply {
                setText(if (ids == null) R.string.theme_library_batch_delete else android.R.string.cancel)
                isEnabled = ids != null || eligible.isNotEmpty()
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
                setText(if (ids == null) android.R.string.ok else R.string.delete)
                isEnabled = ids == null || ids.isNotEmpty()
            }
        }

        val gridAdapter = ThemeFamilyAdapter(
            horizontal = false,
            onSelect = { family ->
                val ids = selection
                if (ids == null) {
                    onFamilySelected(family)
                    dialog.dismiss()
                } else if (family.deletableThemes.isNotEmpty()) {
                    updateSelection(if (family.id in ids) ids - family.id else ids + family.id)
                }
            },
            onMore = { family, _ -> showFamilyMenu(family) }
        ).also {
            it.submit(families, active.id)
            allThemesGridAdapter = it
        }

        val recycler = RecyclerView(ctx).apply {
            layoutManager = GridLayoutManager(ctx, 2)
            adapter = gridAdapter
            clipToPadding = false
            setPadding(ctx.dp(14), ctx.dp(10), ctx.dp(14), ctx.dp(14))
            addItemDecoration(object : RecyclerView.ItemDecoration() {
                override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
                    val pos = parent.getChildAdapterPosition(view)
                    val col = pos % 2
                    val half = ctx.dp(6)
                    outRect.left = if (col == 0) 0 else half
                    outRect.right = if (col == 1) 0 else half
                    outRect.bottom = ctx.dp(14)
                }
            })
        }

        dialog = MaterialAlertDialogBuilder(ctx, R.style.ThemeOverlay_FcitxSettings_ThemeLibrary)
            .setBackgroundInsetTop(ctx.dp(16))
            .setBackgroundInsetBottom(ctx.dp(16))
            .setTitle(R.string.theme_all_skins)
            .setView(recycler)
            .setNeutralButton(R.string.new_theme, null)
            .setNegativeButton(R.string.theme_library_batch_delete, null)
            .setPositiveButton(android.R.string.ok, null)
            .setOnDismissListener {
                if (allThemesDialog === dialog) {
                    allThemesDialog = null
                    allThemesGridAdapter = null
                }
            }
            .show()
        allThemesDialog = dialog
        for (action in listOf(AlertDialog.BUTTON_NEUTRAL, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_POSITIVE)) {
            dialog.getButton(action).updateLayoutParams<LinearLayout.LayoutParams> {
                width = 0
                weight = 1f
            }
        }
        updateSelection(null)
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            val ids = selection
            if (ids == null) {
                dialog.dismiss()
                showAddThemeDialog()
            } else {
                val all = ThemeManager.getAllThemeFamilies().filter { it.deletableThemes.isNotEmpty() }
                    .mapTo(mutableSetOf()) { it.id }
                updateSelection(if (ids == all) emptySet() else all)
            }
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            updateSelection(if (selection == null) emptySet() else null)
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val ids = selection
            if (ids == null) dialog.dismiss()
            else {
                val selectedFamilies = ThemeManager.getAllThemeFamilies()
                    .filter { it.id in ids && it.deletableThemes.isNotEmpty() }
                confirmBatchDelete(selectedFamilies) { updateSelection(null) }
            }
        }
    }

    private fun confirmBatchDelete(families: List<ThemeFamily>, onDeleted: () -> Unit) {
        if (families.isEmpty()) return
        val ctx = requireContext()
        val names = families.flatMap { family -> family.deletableThemes }.mapTo(mutableSetOf()) { it.name }
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.theme_batch_delete)
            .setMessage(getString(R.string.theme_batch_delete_confirm_message, names.size))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                viewLifecycleOwner.lifecycleScope.withLoadingDialog(ctx) {
                    val failures = ThemeManager.deleteCustomThemes(names)
                    onDeleted()
                    refreshFamilies()
                    if (failures.isEmpty()) {
                        ctx.toast(getString(R.string.theme_batch_delete_done, families.size))
                    } else {
                        showThemeDeleteFailures(failures)
                    }
                }
            }
            .show()
    }

    private fun showThemeDeleteFailures(failures: Map<String, Throwable>) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.theme_batch_delete_failed)
            .setMessage(failures.entries.joinToString("\n") { (name, error) ->
                getString(R.string.theme_file_operation_error, name, error.localizedMessage ?: error.toString())
            })
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun showFamilyMenu(family: ThemeFamily) {
        val ctx = requireContext()
        val options = mutableListOf<ThemeActionSheetDialog.Option>()

        val lightCustom = family.light as? Theme.Custom
        val darkCustom = family.dark as? Theme.Custom
        val lightMonet = family.light as? Theme.Monet
        val darkMonet = family.dark as? Theme.Monet

        ThemeKits.kitOf(family.primaryTheme)?.let { kit ->
            options += ThemeActionSheetDialog.Option(
                title = "使用配套布局",
                subtitle = "应用「${kit.layoutProfile}」的键盘布局和操作键形状",
                iconRes = R.drawable.ic_baseline_keyboard_24,
            ) {
                ThemeKits.applyLayout(kit)
                onFamilySelected(family)
            }
        }
        when {
            family.isRandom -> {
                options += ThemeActionSheetDialog.Option(
                    title = "随机换一套配色",
                    subtitle = "生成新的随机键盘主题",
                    iconRes = R.drawable.ic_baseline_palette_24,
                ) { randomizeTheme() }
                (family.primaryTheme as? Theme.Custom)?.let { custom ->
                    options += ThemeActionSheetDialog.Option(
                        title = "编辑当前随机主题",
                        subtitle = "微调颜色、背景与外观绑定",
                        iconRes = R.drawable.ic_baseline_edit_24,
                    ) { customEditorLauncher.launch(EditorInput.Existing(custom)) }
                }
            }
            lightMonet != null || darkMonet != null -> {
                lightMonet?.let { m ->
                    options += ThemeActionSheetDialog.Option(
                        title = "编辑莫奈浅色",
                        subtitle = "调整浅色模式动态取色映射",
                        iconRes = R.drawable.ic_baseline_light_mode_24,
                    ) { monetEditorLauncher.launch(m) }
                }
                darkMonet?.let { m ->
                    options += ThemeActionSheetDialog.Option(
                        title = "编辑莫奈深色",
                        subtitle = "调整深色模式动态取色映射",
                        iconRes = R.drawable.ic_baseline_dark_mode_24,
                    ) { monetEditorLauncher.launch(m) }
                }
            }
            lightCustom != null || darkCustom != null -> {
                if (lightCustom != null && darkCustom != null) {
                    options += ThemeActionSheetDialog.Option(
                        title = "编辑浅色版",
                        subtitle = lightCustom.name,
                        iconRes = R.drawable.ic_baseline_light_mode_24,
                    ) { customEditorLauncher.launch(EditorInput.Existing(lightCustom)) }
                    options += ThemeActionSheetDialog.Option(
                        title = "编辑深色版",
                        subtitle = darkCustom.name,
                        iconRes = R.drawable.ic_baseline_dark_mode_24,
                    ) { customEditorLauncher.launch(EditorInput.Existing(darkCustom)) }
                    if (family.isPairGenerated) {
                        options += ThemeActionSheetDialog.Option(
                            title = "解散皮肤对",
                            subtitle = "拆成两个独立皮肤，亮/暗两块都保留",
                            iconRes = R.drawable.ic_baseline_content_copy_24,
                        ) { confirmDissolvePair(family) }
                    }
                } else {
                    val only = lightCustom ?: darkCustom!!
                    options += ThemeActionSheetDialog.Option(
                        title = "编辑主题",
                        subtitle = only.name,
                        iconRes = R.drawable.ic_baseline_edit_24,
                    ) { customEditorLauncher.launch(EditorInput.Existing(only)) }
                    val addTitle = if (only.isDark) "添加浅色版" else "添加深色版"
                    options += ThemeActionSheetDialog.Option(
                        title = addTitle,
                        subtitle = "基于当前主题生成配对模式，合并为亮/暗双模主题",
                        iconRes = if (only.isDark) R.drawable.ic_baseline_light_mode_24 else R.drawable.ic_baseline_dark_mode_24,
                    ) {
                        viewLifecycleOwner.lifecycleScope.launch {
                            try {
                                customEditorLauncher.launch(EditorInput.Draft(ThemeManager.createCounterpartDraft(only)))
                            } catch (error: IllegalArgumentException) {
                                ctx.toast(error)
                            }
                        }
                    }
                }
                if (!family.isDualMode || (lightCustom != null && darkCustom != null)) {
                    options += ThemeActionSheetDialog.Option(
                        title = if (family.isDualMode) "重命名亮/暗两套主题" else "重命名主题",
                        subtitle = "只改名称，配色内容不变",
                        iconRes = R.drawable.ic_baseline_edit_24,
                    ) { askRenameFamily(family) }
                }
                options += ThemeActionSheetDialog.Option(
                    title = "导出主题",
                    subtitle = if (lightCustom != null && darkCustom != null) {
                        "导出亮/暗双模 .tgskin 整合包或单主题 ZIP"
                    } else {
                        "导出为单主题 ZIP 或 .tgskin 整合包"
                    },
                    iconRes = R.drawable.ic_baseline_share_24,
                ) { showExportDialog(family, lightCustom, darkCustom) }
                options += ThemeActionSheetDialog.Option(
                    title = if (lightCustom != null && darkCustom != null) "删除亮/暗两套主题" else "删除主题",
                    subtitle = "移除自定义皮肤文件",
                    iconRes = R.drawable.ic_baseline_delete_24,
                ) { confirmDeleteFamily(family) }
            }
            else -> {
                options += ThemeActionSheetDialog.Option(
                    title = "基于此内置皮肤创建自定义",
                    subtitle = "复制颜色到新主题继续编辑",
                    iconRes = R.drawable.ic_baseline_content_copy_24,
                ) {
                    val base = family.themeFor(previewDarkMode)
                    openCopyDraft(base)
                }
            }
        }

        if (options.isEmpty()) return
        ThemeActionSheetDialog.show(ctx, family.displayName, options)
    }

    private fun confirmDeleteFamily(family: ThemeFamily) {
        val ctx = requireContext()
        val targets = family.deletableThemes
        if (targets.isEmpty()) return
        MaterialAlertDialogBuilder(ctx)
            .setTitle("删除主题")
            .setMessage("确定删除「${family.displayName}」吗？")
            .setPositiveButton(R.string.delete) { _, _ ->
                targets.forEach { ThemeManager.deleteTheme(it.name) }
                refreshFamilies()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 把配对的亮/暗副本拆成两个独立皮肤留在列表里，不再删除。 */
    private fun confirmDissolvePair(family: ThemeFamily) {
        val ctx = requireContext()
        MaterialAlertDialogBuilder(ctx)
            .setTitle("解散皮肤对")
            .setMessage("确定解散「${family.displayName}」吗？亮/暗两块会保留为两个独立皮肤，配色内容不变。")
            .setPositiveButton("解散") { _, _ ->
                viewLifecycleOwner.lifecycleScope.withLoadingDialog(ctx) {
                    ThemeManager.dissolveThemePair(family)
                        .onSuccess { names ->
                            ctx.toast("已解散，生成独立皮肤：${names.joinToString(" / ")}")
                        }
                        .onFailure { error ->
                            ctx.toast("解散皮肤对失败：${error.localizedMessage ?: error}")
                        }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 重命名皮肤：双模皮肤会把亮/暗两块一起改名，仍保持为一个双模皮肤。 */
    private fun askRenameFamily(family: ThemeFamily) {
        val ctx = requireContext()
        val initial = if (family.isDualMode && family.light is Theme.Custom) {
            ThemeFamily.parseBase(family.light).first
        } else {
            family.displayName
        }
        val input = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hint = "输入新的皮肤名称"
            setText(initial)
            setSelection(text.length)
        }
        val dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle("重命名皮肤")
            .setMessage(
                if (family.isDualMode) "亮色和深色两块会一起改名，仍然合并为一个双模皮肤。"
                else "只修改名称，配色内容不变。"
            )
            .setView(input)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok, null)
            .show()
        val saveButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        saveButton.setOnClickListener {
            val name = input.text.toString().trim()
            if (name.isEmpty()) {
                input.error = "名称不能为空"
                return@setOnClickListener
            }
            input.error = null
            saveButton.isEnabled = false
            input.isEnabled = false
            viewLifecycleOwner.lifecycleScope.withLoadingDialog(ctx) {
                try {
                    val names = ThemeManager.renameThemeFamily(family, name).getOrThrow()
                    dialog.dismiss()
                    ctx.toast("已重命名为「${names.joinToString(" / ")}」")
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    val message = "重命名失败：${error.localizedMessage ?: error}"
                    if (dialog.isShowing) input.error = message else ctx.toast(message)
                } finally {
                    input.isEnabled = true
                    saveButton.isEnabled = true
                }
            }
        }
    }

    /**
     * 皮肤配对选择窗：与「全部皮肤」共用同一套双列缩略图网格，
     * 每个已导入皮肤一张卡片，选中即回调。
     */
    private fun showThemeGridPicker(
        title: String,
        themes: List<Theme.Custom>,
        onPick: (Theme.Custom) -> Unit,
    ) {
        val ctx = requireContext()
        lateinit var dialog: AlertDialog
        val adapter = ThemeFamilyAdapter(
            horizontal = false,
            onSelect = { family ->
                val picked = (family.light ?: family.dark) as? Theme.Custom
                    ?: return@ThemeFamilyAdapter
                dialog.dismiss()
                onPick(picked)
            },
            onMore = { _, _ -> },
            showMore = false,
        )
        adapter.submit(
            themes.map { theme ->
                ThemeFamily(
                    id = "pair:${theme.name}",
                    displayName = theme.name,
                    light = if (theme.isDark) null else theme,
                    dark = if (theme.isDark) theme else null,
                )
            },
            null,
        )
        val recycler = ThemeGridRecyclerView(ctx, themeGridMaxHeight(ctx)).apply {
            layoutManager = GridLayoutManager(ctx, 2)
            this.adapter = adapter
            clipToPadding = false
            setPadding(ctx.dp(14), ctx.dp(10), ctx.dp(14), ctx.dp(14))
            addItemDecoration(object : RecyclerView.ItemDecoration() {
                override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
                    val pos = parent.getChildAdapterPosition(view)
                    val col = pos % 2
                    val half = ctx.dp(6)
                    outRect.left = if (col == 0) 0 else half
                    outRect.right = if (col == 1) 0 else half
                    outRect.bottom = ctx.dp(14)
                }
            })
        }
        dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(title)
            .setView(recycler)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showPairDialog() {
        val ctx = requireContext()
        // 只列出已导入的自定义皮肤作为配对素材；排除随机主题
        val sources = ThemeManager.getAllThemes()
            .filterIsInstance<Theme.Custom>()
            .filter { !ThemeManager.isRandomTheme(it) }
            .distinctBy { it.name }
        if (sources.size < 2) {
            ctx.toast("至少需要两个已导入的皮肤才能配对")
            return
        }

        fun chooseDark(light: Theme.Custom) {
            showThemeGridPicker(
                "选择暗色皮肤（与「${light.name}」配对）",
                sources.filter { it.name != light.name },
            ) { dark -> askPairName(light, dark) }
        }

        showThemeGridPicker("选择亮色皮肤（第 1 步 / 共 2 步）", sources) { light ->
            chooseDark(light)
        }
    }

    private fun askPairName(light: Theme.Custom, dark: Theme.Custom) {
        val ctx = requireContext()
        val input = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hint = "给皮肤对起个名字"
            setText(ThemeFamily.DEFAULT_PAIR_NAME)
            setSelection(text.length)
        }
        val dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle("命名皮肤对")
            .setMessage("会按指定名称生成浅色和深色两个独立副本，原来的两个皮肤仍保留。")
            .setView(input)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok, null)
            .show()
        val saveButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        saveButton.setOnClickListener {
            val name = try {
                ThemeFamily.validatePairName(input.text.toString())
            } catch (_: IllegalArgumentException) {
                input.error = getString(R.string.theme_pair_invalid_name)
                return@setOnClickListener
            }
            input.error = null
            saveButton.isEnabled = false
            input.isEnabled = false
            viewLifecycleOwner.lifecycleScope.withLoadingDialog(ctx) {
                try {
                    val family = ThemeManager.createThemePair(light, dark, name)
                    dialog.dismiss()
                    ctx.toast("已生成皮肤对「${family.displayName}」")
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    val message = getString(R.string.theme_pair_save_failed, error.localizedMessage ?: error.toString())
                    if (dialog.isShowing) input.error = message else ctx.toast(message)
                } finally {
                    input.isEnabled = true
                    saveButton.isEnabled = true
                }
            }
        }
    }

    private fun showAddThemeDialog() {
        val ctx = requireContext()
        ThemeActionSheetDialog.show(
            ctx,
            getString(R.string.new_theme),
            listOf(
                ThemeActionSheetDialog.Option(
                    title = getString(R.string.choose_image).removeSuffix("…").removeSuffix("..."),
                    subtitle = "从相册选图制作自定义背景主题",
                    iconRes = R.drawable.ic_baseline_palette_24,
                ) { customEditorLauncher.launch(null) },
                ThemeActionSheetDialog.Option(
                    title = getString(R.string.import_from_file).removeSuffix("…").removeSuffix("..."),
                    subtitle = getString(R.string.theme_batch_import_hint),
                    iconRes = R.drawable.ic_baseline_save_24,
                ) { importLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
                ThemeActionSheetDialog.Option(
                    title = getString(R.string.duplicate_builtin_theme).removeSuffix("…").removeSuffix("..."),
                    subtitle = "基于内置或已有配色复制并微调",
                    iconRes = R.drawable.ic_baseline_content_copy_24,
                ) {
                    val all = ThemeManager.getAllThemes()
                    val names = all.map { it.name }.toTypedArray()
                    MaterialAlertDialogBuilder(ctx)
                        .setTitle(R.string.duplicate_builtin_theme)
                        .setItems(names) { _, which ->
                            val base = all[which]
                            openCopyDraft(base)
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                },
            )
        )
    }

    private fun showExportDialog(family: ThemeFamily, light: Theme.Custom?, dark: Theme.Custom?) {
        val ctx = requireContext()
        val primary = light ?: dark ?: return
        val secondary = if (light != null && dark != null) dark else null
        beingExported = primary
        beingExportedDark = secondary
        ThemeActionSheetDialog.show(
            ctx,
            "选择导出方式",
            listOf(
                ThemeActionSheetDialog.Option(
                    title = "仅主题",
                    subtitle = "导出为 .zip，仅含配色、背景与贴图",
                    iconRes = R.drawable.ic_baseline_palette_24,
                ) {
                    val single = if (previewDarkMode) dark ?: light!! else light ?: dark!!
                    beingExported = single
                    beingExportedDark = null
                    exportAsFullBundle = false
                    exportLauncher.launch("${single.name}.zip")
                },
                ThemeActionSheetDialog.Option(
                    title = if (secondary != null) "亮/暗双模主题集合包" else "主题集合包",
                    subtitle = "导出为 .${ThemeBundleArchive.FILE_EXTENSION}，含主题、布局、图标、字体与音效",
                    iconRes = R.drawable.ic_baseline_extension_24,
                ) {
                    exportAsFullBundle = true
                    exportBundleLauncher.launch("${family.displayName}.${ThemeBundleArchive.FILE_EXTENSION}")
                },
            )
        )
    }

    private fun writeExportedThemeToUri(uri: android.net.Uri, fullBundle: Boolean) {
        val ctx = requireContext()
        val exported = beingExported ?: return
        val exportedDark = beingExportedDark
        beingExported = null
        beingExportedDark = null
        lifecycleScope.withLoadingDialog(ctx) {
            try {
                withContext(Dispatchers.IO) {
                    ctx.contentResolver.openOutputStream(uri)?.use { out ->
                        if (fullBundle) {
                            ThemeBundleArchive.exportBundle(listOfNotNull(exported, exportedDark), out).getOrThrow()
                        } else {
                            ThemeFilesManager.exportTheme(exported, out).getOrThrow()
                        }
                    } ?: error("无法打开输出文件")
                }
                ctx.toast(if (fullBundle) "已导出主题集合包" else "已导出主题")
            } catch (e: Exception) {
                ctx.toast("导出失败：${e.message ?: "未知错误"}")
            }
        }
    }

    private fun openCopyDraft(base: Theme) {
        viewLifecycleOwner.lifecycleScope.launch {
            customEditorLauncher.launch(EditorInput.Draft(deriveCustomFrom(base, ThemeManager.newCopyName(base))))
        }
    }

    private fun deriveCustomFrom(base: Theme, name: String): Theme.Custom = when (base) {
        is Theme.Builtin -> base.deriveCustomNoBackground(name)
        is Theme.Custom -> base.copy(name = name, backgroundImage = null)
        is Theme.Monet -> Theme.Custom(
            name = name,
            backgroundImage = null,
            isDark = base.isDark,
            backgroundColor = base.backgroundColor,
            barColor = base.barColor,
            keyboardColor = base.keyboardColor,
            keyBackgroundColor = base.keyBackgroundColor,
            keyTextColor = base.keyTextColor,
            candidateTextColor = base.candidateTextColor,
            candidateLabelColor = base.candidateLabelColor,
            candidateCommentColor = base.candidateCommentColor,
            altKeyBackgroundColor = base.altKeyBackgroundColor,
            altKeyTextColor = base.altKeyTextColor,
            accentKeyBackgroundColor = base.accentKeyBackgroundColor,
            accentKeyTextColor = base.accentKeyTextColor,
            keyPressHighlightColor = base.keyPressHighlightColor,
            keyShadowColor = base.keyShadowColor,
            popupBackgroundColor = base.popupBackgroundColor,
            popupTextColor = base.popupTextColor,
            spaceBarColor = base.spaceBarColor,
            dividerColor = base.dividerColor,
            clipboardEntryColor = base.clipboardEntryColor,
            genericActiveBackgroundColor = base.genericActiveBackgroundColor,
            genericActiveForegroundColor = base.genericActiveForegroundColor,
        )
    }

    private fun onThemeImported(theme: Theme.Custom, migrated: Boolean) {
        refreshFamilies()
        requireContext().toast(if (migrated) "已导入主题（已迁移旧版格式）" else "已导入主题")
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        ThemeManager.addOnChangedListener(onThemeChangeListener)
        ThemeManager.addOnThemeListChangedListener(onThemeListChangeListener)
    }

    override fun onStop() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            ThemeManager.syncToDeviceEncryptedStorage()
        }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        refreshFamilies()
    }

    private fun scrollToKeyboardStyle() {
        val scroll = scrollView ?: return
        val header = keyboardStyleHeader ?: return
        scroll.smoothScrollTo(0, header.top)
    }

    override fun onDestroyView() {
        ThemeManager.removeOnChangedListener(onThemeChangeListener)
        ThemeManager.removeOnThemeListChangedListener(onThemeListChangeListener)
        allThemesDialog?.dismiss()
        allThemesDialog = null
        allThemesGridAdapter = null
        previewUi?.dispose()
        previewUi = null
        activeThemeLabel = null
        sunButton = null
        moonButton = null
        keyboardStyleHeader = null
        horizontalAdapter = null
        scrollView = null
        super.onDestroyView()
    }

    companion object {
        private const val STATE_PREVIEW_DARK = "preview_dark_mode"
        internal const val REQUEST_THEME_ACTION = "theme_library_action"
        internal const val THEME_ACTION = "action"
        internal const val ACTION_ADD = "add"
        internal const val ACTION_SHARE = "share"
    }
}

internal fun bindFloatingCandidatePreview(container: LinearLayout, theme: Theme) {
    val ctx = container.context
    val prefs = AppPrefs.getInstance().candidates
    val winPadding = ctx.dp(prefs.windowPadding.getValue())
    val winRadius = ctx.dp(prefs.windowRadius.getValue()).toFloat()
    val hiRadius = ctx.dp(prefs.candidateHighlightRadius.getValue()).toFloat()
    val itemH = ctx.dp(prefs.itemPaddingHorizontal.getValue())
    val itemV = ctx.dp(prefs.itemPaddingVertical.getValue())
    val useNinePatch = (theme as? Theme.Custom)?.floatingCandidatesUseNinePatch != false

    container.removeAllViews()
    org.fcitx.fcitx5.android.input.candidates.applyFloatingCandidateWindowStyle(
        container,
        theme,
        winPadding,
        winRadius,
    )

    val items = listOf(
        ctx.getString(R.string.text_keyboard_layout_preview),
        ctx.getString(R.string.custom_theme_preview_candidate)
    )
    val customTheme = theme as? Theme.Custom
    org.fcitx.fcitx5.android.input.font.FontSets.withPreviewFontSet(
        ctx,
        customTheme?.boundFontSet,
        null,
    ) {
        items.forEachIndexed { index, word ->
            val active = index == 0
            val labelFg = if (active) theme.genericActiveForegroundColor else theme.candidateLabelColor
            val wordFg = if (active) theme.genericActiveForegroundColor else theme.candidateTextColor
            val tv = TextView(ctx).apply {
                ShellFonts.apply(this, 16f, role = FontRole.Candidate)
                isSingleLine = true
                setPadding(itemH, itemV, itemH, itemV)
                text = buildSpannedString {
                    color(labelFg) { append("${index + 1}. ") }
                    color(wordFg) { append(word) }
                }
                val surface = theme.candidateSurface(hiRadius, useNinePatch)
                if (surface != null) {
                    background = surface
                    isSelected = active
                } else {
                    background = GradientDrawable().apply {
                        setColor(if (active) theme.genericActiveBackgroundColor else Color.TRANSPARENT)
                        cornerRadius = hiRadius
                    }
                }
            }
            container.addView(
                tv,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
    }
}
