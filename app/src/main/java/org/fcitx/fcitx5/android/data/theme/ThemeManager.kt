/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.theme

import java.io.File

import android.content.res.Configuration
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.Keep
import androidx.annotation.MainThread
import androidx.annotation.RequiresApi
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.fcitx.fcitx5.android.data.BundledPresets
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceProvider
import org.fcitx.fcitx5.android.input.config.ConfigProviders
import org.fcitx.fcitx5.android.input.font.FontSets
import org.fcitx.fcitx5.android.data.theme.ThemeManager.activeTheme
import org.fcitx.fcitx5.android.ui.main.settings.theme.MonetThemePrefs
import org.fcitx.fcitx5.android.utils.WeakHashSet
import org.fcitx.fcitx5.android.utils.appContext
import org.fcitx.fcitx5.android.utils.isDarkMode
import org.fcitx.fcitx5.android.utils.userManager

object ThemeManager {

    fun interface OnThemeChangeListener {
        fun onThemeChange(theme: Theme)
    }

    fun interface OnThemeListChangeListener {
        fun onThemeListChange(themes: List<Theme>)
    }

    val BuiltinThemes = listOf(
        ThemePreset.MaterialLight,
        ThemePreset.MaterialDark,
        ThemePreset.PixelLight,
        ThemePreset.PixelDark,
        ThemePreset.NordLight,
        ThemePreset.NordDark,
        ThemePreset.DeepBlue,
        ThemePreset.Monokai,
        ThemePreset.AMOLEDBlack,
    )

    val DefaultTheme = ThemePreset.PixelDark

    private var monetThemes = defaultMonetThemes()

    private fun defaultMonetThemes(): List<Theme.Monet> {
        return listOf(ThemeMonet.getLight(), ThemeMonet.getDark())
    }

    private fun loadMonetThemes(): List<Theme.Monet> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !appContext.userManager.isUserUnlocked) {
            return defaultMonetThemes()
        }
        // 检查是否存在自定义映射配置
        val lightMapping = MonetThemePrefs.getMapping("MonetLight")
        val darkMapping = MonetThemePrefs.getMapping("MonetDark")
        val lightWaterRippleResource = MonetThemePrefs.getWaterRippleResource("MonetLight")
        val darkWaterRippleResource = MonetThemePrefs.getWaterRippleResource("MonetDark")
        
        val lightTheme = if (lightMapping != null) {
            ThemeMonet.createFromMapping(
                isDark = false,
                mapping = lightMapping,
                waterRippleResource = lightWaterRippleResource
            )
        } else {
            ThemeMonet.getLight()
        }
        
        val darkTheme = if (darkMapping != null) {
            ThemeMonet.createFromMapping(
                isDark = true,
                mapping = darkMapping,
                waterRippleResource = darkWaterRippleResource
            )
        } else {
            ThemeMonet.getDark()
        }
        
        return listOf(lightTheme, darkTheme)
    }

    const val RANDOM_THEME_NAME = "随机主题"

    /**
     * 改过名的内置主题：旧名 → 现名。
     *
     * 主题选择保存的是主题名本身，改名后旧名在列表里找不到，
     * [ManagedThemePreference.getValue] 会静默回落到默认主题——用户会以为自己的主题被换掉了。
     * 主题列表刷新后把旧名迁到新名上，选择状态才不会失联。
     */
    private val legacyThemeNames = mapOf("水彩（浅色）" to "水彩", "蓝狐狸" to "普蓝") +
        BundledPresets.renamedCaramelThemes

    private fun migrateLegacyThemeNames() {
        legacyThemeNames.forEach { (oldName, newName) ->
            // 旧文件还在（用户改过，BundledPresets 因此保留）时不迁移：用户特意留下的
            // 自定义主题不该被改名逻辑从选择里踢掉，而且这个函数每次刷新主题列表都会跑。
            // 原版旧文件会被退役删除，那时才会走到下面的迁移。
            if (getTheme(oldName) != null) return@forEach
            val target = getTheme(newName) ?: return@forEach
            arrayOf(prefs.normalModeTheme, prefs.lightModeTheme, prefs.darkModeTheme).forEach { pref ->
                if (pref.storedName() == oldName) pref.setValue(target)
            }
        }
    }

    private val randomThemeJson = Json { ignoreUnknownKeys = true }
    private val customThemes: MutableList<Theme.Custom> = mutableListOf()
    private var themeListRevision = 0L
    private val randomSlotMutex = Mutex()
    private const val RANDOM_THEME_PREF = "theme_random_slot"
    private val randomThemePrefs by lazy {
        PreferenceManager.getDefaultSharedPreferences(FcitxApplication.getInstance().directBootAwareContext)
    }
    private var randomSlot: RandomThemeSlot? = null

    private fun randomThemeOrNull(): Theme.Custom? = randomSlot?.theme?.takeIf {
        it.name == RANDOM_THEME_NAME
    }

    fun isRandomTheme(theme: Theme): Boolean = theme.name == RANDOM_THEME_NAME

    val currentRandomTheme: Theme.Custom?
        get() = randomThemeOrNull()

    val randomThemeCandidate: ThemeCandidate?
        get() = randomSlot?.candidate

    val randomThemeScore: ThemeScore?
        get() = randomSlot?.score ?: randomThemeOrNull()?.let { scoreCustomTheme(it).second }

    val currentRandomResult: RandomThemeResult?
        get() {
            val slot = randomSlot ?: return null
            val candidate = slot.candidate
            if (candidate != null) {
                return RandomThemeResult(
                    theme = slot.theme,
                    candidate = candidate,
                    score = slot.score ?: ThemeAestheticScore.scoreTheme(candidate),
                    attempts = slot.attempts
                )
            }
            val (projected, score) = scoreCustomTheme(slot.theme)
            return RandomThemeResult(slot.theme, projected, score, slot.attempts)
        }

    suspend fun randomizeTheme(): RandomThemeResult = randomSlotMutex.withLock {
        val result = withContext(Dispatchers.Default) { ThemeRandomizer.generateBestRandomTheme(name = RANDOM_THEME_NAME) }
        val slot = RandomThemeSlot(result.theme, result.candidate, result.score, result.attempts)
        withContext(Dispatchers.Main.immediate) { randomSlot = slot; applyRandomTheme(result.theme) }
        withContext(Dispatchers.IO) { persistRandomSlot(slot) }
        result
    }

    fun updateRandomTheme(
        theme: Theme.Custom,
        candidate: ThemeCandidate? = null,
        attempts: Int = randomSlot?.attempts ?: 1
    ): RandomThemeResult {
        val namedTheme = theme.copy(name = RANDOM_THEME_NAME)
        val scheme = candidate?.scheme ?: randomSlot?.candidate?.scheme ?: "mono"
        val (projectedCandidate, projectedScore) = scoreCustomTheme(namedTheme, scheme)
        val storedCandidate = candidate ?: projectedCandidate
        val score = candidate?.let { ThemeAestheticScore.scoreTheme(it) } ?: projectedScore
        val slot = RandomThemeSlot(namedTheme, storedCandidate, score, attempts.coerceAtLeast(1))
        randomSlot = slot
        persistRandomSlot(slot)
        applyRandomTheme(namedTheme)
        return RandomThemeResult(namedTheme, storedCandidate, score, slot.attempts)
    }

    private fun applyRandomTheme(theme: Theme.Custom) {
        if (prefs.followSystemDayNightTheme.getValue()) {
            prefs.followSystemDayNightTheme.setValue(false)
        }
        setNormalModeTheme(theme)
        fireThemeListChange()
    }

    fun scoreTheme(theme: Theme.Custom): ThemeScore =
        scoreCustomTheme(theme, randomSlot?.candidate?.scheme ?: "mono").second

    private fun scoreCustomTheme(
        theme: Theme.Custom,
        scheme: String = "mono"
    ): Pair<ThemeCandidate, ThemeScore> {
        fun color(value: Int): String = "#" + (value and 0x00ffffff).toString(16).padStart(6, '0')
        val colors = linkedMapOf(
            WebsiteThemeColorKeys.KEY_BACKGROUND to color(theme.keyBackgroundColor),
            WebsiteThemeColorKeys.KEY_PRESSED to color(theme.keyPressHighlightColor),
            WebsiteThemeColorKeys.KEY_BORDER_STROKE to color(theme.keyShadowColor),
            WebsiteThemeColorKeys.KEY_TEXT to color(theme.keyTextColor),
            WebsiteThemeColorKeys.SPECIAL_KEY_BACKGROUND to color(theme.altKeyBackgroundColor),
            WebsiteThemeColorKeys.SPECIAL_KEY_PRESSED to color(theme.keyPressHighlightColor),
            WebsiteThemeColorKeys.SPECIAL_KEY_BORDER_STROKE to color(theme.keyShadowColor),
            WebsiteThemeColorKeys.SPECIAL_KEY_TEXT to color(theme.altKeyTextColor),
            WebsiteThemeColorKeys.ACCENT_KEY_BACKGROUND to color(theme.accentKeyBackgroundColor),
            WebsiteThemeColorKeys.ACCENT_KEY_PRESSED to color(theme.waterRippleColor ?: theme.accentKeyBackgroundColor),
            WebsiteThemeColorKeys.ACCENT_KEY_BORDER_STROKE to color(theme.keyShadowColor),
            WebsiteThemeColorKeys.ACCENT_KEY_TEXT to color(theme.accentKeyTextColor),
            WebsiteThemeColorKeys.ALT_TEXT to color(theme.altKeyTextColor),
            WebsiteThemeColorKeys.BACKGROUND to color(theme.keyboardColor),
            WebsiteThemeColorKeys.PANEL_BACKGROUND to color(theme.barColor),
            WebsiteThemeColorKeys.PANEL_TOOLBAR_TEXT to color(theme.candidateTextColor),
            WebsiteThemeColorKeys.PANEL_TOOLBAR_ACTIVED to color(theme.genericActiveBackgroundColor),
            WebsiteThemeColorKeys.PANEL_TOOLBAR_ICON to color(theme.candidateLabelColor),
            WebsiteThemeColorKeys.PANEL_CANDIDATE_BACKGROUND to color(theme.barColor),
            WebsiteThemeColorKeys.PANEL_CANDIDATE_TEXT to color(theme.candidateTextColor),
            WebsiteThemeColorKeys.PANEL_CANDIDATE_INDEX to color(theme.candidateLabelColor),
            WebsiteThemeColorKeys.PANEL_CANDIDATE_DIVIDER to color(theme.dividerColor),
            WebsiteThemeColorKeys.PANEL_TOOLBAR_PRESSED to color(theme.spaceBarColor),
            WebsiteThemeColorKeys.PINNER_BACKGROUND to color(theme.popupBackgroundColor),
            WebsiteThemeColorKeys.PINNER_TEXT_COLOR to color(theme.popupTextColor),
            WebsiteThemeColorKeys.PINNER_SECONDARY_TEXT_COLOR to color(theme.candidateCommentColor),
            WebsiteThemeColorKeys.TOAST_BACKGROUND to color(theme.popupBackgroundColor),
            WebsiteThemeColorKeys.TOAST_TEXT to color(theme.popupTextColor)
        )
        val candidate = ThemeCandidate(
            colors = colors,
            scheme = scheme,
            isDark = theme.isDark
        )
        return candidate to ThemeAestheticScore.scoreTheme(candidate)
    }

    private fun loadRandomSlot(): RandomThemeSlot? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !appContext.userManager.isUserUnlocked) return null
        val raw = randomThemePrefs.getString(RANDOM_THEME_PREF, null) ?: return null
        return runCatching {
            val stored = randomThemeJson.decodeFromString<StoredRandomTheme>(raw)
            val (theme, _) = randomThemeJson.decodeFromString(
                CustomThemeSerializer.WithMigrationStatus,
                stored.themeJson
            )
            if (theme.name != RANDOM_THEME_NAME) return@runCatching null
            val candidate = stored.candidateColors?.let { colors ->
                ThemeCandidate(
                    colors = colors,
                    scheme = stored.scheme ?: "mono",
                    baseHue = stored.baseHue ?: 0.0,
                    accentHue = stored.accentHue ?: 0.0,
                    baseSat = stored.baseSat ?: 0.0,
                    isDark = stored.isDark ?: theme.isDark,
                    surfaceStyle = stored.surfaceStyle ?: "Raised"
                )
            }
            val (projected, projectedScore) = if (candidate == null) scoreCustomTheme(theme) else
                candidate to ThemeAestheticScore.scoreTheme(candidate)
            RandomThemeSlot(
                theme = theme,
                candidate = candidate ?: projected,
                score = projectedScore,
                attempts = stored.attempts.coerceAtLeast(1)
            )
        }.getOrElse {
            randomThemePrefs.edit { remove(RANDOM_THEME_PREF) }
            null
        }
    }

    private fun persistRandomSlot(slot: RandomThemeSlot) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !appContext.userManager.isUserUnlocked) return
        val candidate = slot.candidate
        val stored = StoredRandomTheme(
            themeJson = randomThemeJson.encodeToString(CustomThemeSerializer, slot.theme),
            candidateColors = candidate?.colors,
            scheme = candidate?.scheme,
            baseHue = candidate?.baseHue,
            accentHue = candidate?.accentHue,
            baseSat = candidate?.baseSat,
            isDark = candidate?.isDark,
            surfaceStyle = candidate?.surfaceStyle,
            attempts = slot.attempts
        )
        randomThemePrefs.edit { putString(RANDOM_THEME_PREF, randomThemeJson.encodeToString(stored)) }
    }

    private data class RandomThemeSlot(
        val theme: Theme.Custom,
        val candidate: ThemeCandidate?,
        val score: ThemeScore?,
        val attempts: Int
    )

    @Serializable
    private data class StoredRandomTheme(
        val themeJson: String,
        val candidateColors: Map<String, String>? = null,
        val scheme: String? = null,
        val baseHue: Double? = null,
        val accentHue: Double? = null,
        val baseSat: Double? = null,
        val isDark: Boolean? = null,
        val surfaceStyle: String? = null,
        val attempts: Int = 1
    )

    fun getTheme(name: String) =
        randomThemeOrNull()?.takeIf { it.name == name }
            ?: customThemes.find { it.name == name }
            ?: monetThemes.find { it.name == name }
            ?: BuiltinThemes.find { it.name == name }

    fun getAllThemes(): List<Theme> = buildList {
        randomThemeOrNull()?.let(::add)
        addAll(customThemes)
        addAll(monetThemes)
        addAll(BuiltinThemes)
    }

    fun themesBindingFontSet(name: String): List<Theme.Custom> =
        customThemes.filter { it.boundFontSet == name }

    /** Keep theme references in sync when a user renames an installed font set. */
    fun updateBoundFontSetName(oldName: String, newName: String) {
        val updates = customThemes
            .filter { it.boundFontSet == oldName }
            .map { it.copy(boundFontSet = newName) }
        if (updates.isEmpty()) return
        dispatchOnMain { updates.forEach(::saveTheme) }
    }

    /**
     * Rescan the theme directory and publish the result.
     *
     * Suspend because [ThemeFilesManager.listThemes] walks the directory, reads and parses each
     * theme file, and may write migrated files back — all on the calling thread, which for every
     * caller was the main thread (see D9). The publish half still happens on the main thread.
     */
    suspend fun refreshThemes() {
        val themes = withContext(Dispatchers.IO) { ThemeFilesManager.listThemes() }
        refreshThemes(themes)
    }

    fun refreshThemes(refreshedCustomThemes: List<Theme.Custom>) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { refreshThemes(refreshedCustomThemes) }
            return
        }
        applyRefreshedThemes(refreshedCustomThemes)
    }

    @MainThread
    private fun applyRefreshedThemes(refreshedCustomThemes: List<Theme.Custom>) {
        themeListRevision++
        customThemes.clear()
        customThemes.addAll(refreshedCustomThemes.filter { it.name != RANDOM_THEME_NAME })
        monetThemes = loadMonetThemes()
        migrateLegacyThemeNames()
        activeTheme = evaluateActiveTheme()
        fireThemeListChange()
    }

    /**
     * [backing property](https://kotlinlang.org/docs/properties.html#backing-properties)
     * of [activeTheme]; holds the [Theme] object currently in use
     */
    private lateinit var _activeTheme: Theme

    var activeTheme: Theme
        get() = _activeTheme
        private set(value) {
            if (_activeTheme == value) return
            _activeTheme = value
            syncBoundResources(value)
            fireChange()
        }

    private fun syncBoundResources(theme: Theme) {
        IconThemeManager.syncThemeBinding(theme)
        val boundFontSet = (theme as? Theme.Custom)?.boundFontSet
        ConfigProviders.setThemeFontsetName(boundFontSet)
        FontSets.initialize(appContext)
        if (FcitxApplication.getInstance().isDirectBootMode) {
            FontSets.syncThemeBinding(appContext, boundFontSet = null, legacyBoundFont = null)
        } else {
            FontSets.syncThemeBinding(appContext, boundFontSet = boundFontSet)
        }
    }

    private var isDarkMode = false

    private val onChangeListeners = WeakHashSet<OnThemeChangeListener>()
    private val onThemeListChangeListeners = WeakHashSet<OnThemeListChangeListener>()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun addOnChangedListener(listener: OnThemeChangeListener) {
        onChangeListeners.add(listener)
    }

    fun removeOnChangedListener(listener: OnThemeChangeListener) {
        onChangeListeners.remove(listener)
    }

    fun addOnThemeListChangedListener(listener: OnThemeListChangeListener) {
        onThemeListChangeListeners.add(listener)
    }

    fun removeOnThemeListChangedListener(listener: OnThemeListChangeListener) {
        onThemeListChangeListeners.remove(listener)
    }

    private fun fireChange() {
        val theme = _activeTheme
        dispatchOnMain {
            onChangeListeners.toList().forEach { it.onThemeChange(theme) }
        }
    }

    private fun fireThemeListChange() {
        val themes = getAllThemes().toList()
        dispatchOnMain {
            onThemeListChangeListeners.toList().forEach { it.onThemeListChange(themes) }
        }
    }

    private inline fun dispatchOnMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post { block() }
        }
    }

    val prefs = AppPrefs.getInstance().registerProvider(::ThemePrefs)

    fun saveTheme(theme: Theme.Custom) {
        require(theme.name != RANDOM_THEME_NAME) { "The random theme must be copied before saving" }
        ThemeFilesManager.saveThemeFiles(theme)
        publishSavedTheme(theme)
    }

    private fun publishSavedTheme(theme: Theme.Custom) {
        themeListRevision++
        customThemes.indexOfFirst { it.name == theme.name }.also {
            if (it >= 0) customThemes[it] = theme else customThemes.add(0, theme)
        }
        if (activeTheme.name == theme.name) {
            activeTheme = theme
        }
        fireThemeListChange()
    }

    private val editorSaveMutex = Mutex()

    /** Finish persistence before the editor returns a result. Cancellation cannot split publication. */
    suspend fun saveEditedTheme(theme: Theme.Custom, oldName: String?, cropped: File?, source: File?): Theme.Custom =
        editorSaveMutex.withLock {
            require(theme.name != RANDOM_THEME_NAME) { "The random theme must be copied before saving" }
            withContext(NonCancellable) {
                val previous = withContext(Dispatchers.Main.immediate) {
                    require(oldName == theme.name || getTheme(theme.name) == null) {
                        appContext.getString(R.string.theme_name_in_use, theme.name)
                    }
                    customThemes.firstOrNull { it.name == (oldName ?: theme.name) }
                }
                // 编辑已有皮肤时，深浅极性不能被编辑器改掉；「深色按键」开关会用模板重建主题，
                // 顺带丢掉 isDark/pairedFrom，导致成对皮肤保存后被拆成两张独立皮肤。
                val toSave = if (previous != null && (oldName == null || oldName == theme.name)) {
                    theme.copy(
                        isDark = previous.isDark,
                        pairedFrom = theme.pairedFrom ?: previous.pairedFrom
                    )
                } else {
                    theme
                }
                val saved = withContext(Dispatchers.IO) {
                    ThemeFilesManager.saveEditedTheme(toSave, cropped, source, requireNewName = oldName != theme.name)
                }
                val retained = withContext(Dispatchers.Main.immediate) {
                    publishSavedTheme(saved)
                    if (oldName != null && oldName != saved.name) {
                        if (prefs.lightModeTheme.getValue().name == oldName) prefs.lightModeTheme.setValue(saved)
                        if (prefs.darkModeTheme.getValue().name == oldName) prefs.darkModeTheme.setValue(saved)
                        if (prefs.normalModeTheme.getValue().name == oldName) {
                            if (prefs.followSystemDayNightTheme.getValue()) prefs.normalModeTheme.setValue(saved)
                            else setNormalModeTheme(saved)
                        }
                        customThemes.removeAll { it.name == oldName }
                        fireThemeListChange()
                    } else if (oldName == null && !prefs.followSystemDayNightTheme.getValue()) {
                        setNormalModeTheme(saved)
                    }
                    customThemes.toList()
                }
                if (previous != null) withContext(Dispatchers.IO) {
                    // Once published, a cleanup failure must not turn a successful save into a
                    // retry that could overwrite newer work. Remaining files are harmless.
                    runCatching { ThemeFilesManager.deleteThemeFiles(previous, retained,
                        deleteDefinition = previous.name != saved.name) }
                        .onFailure { android.util.Log.w("ThemeManager", "Theme cleanup failed", it) }
                }
                saved
            }
        }

    suspend fun deleteThemeFromEditor(name: String) = deleteThemeFromEditor(name, expected = null)

    private suspend fun deleteThemeFromEditor(name: String, expected: Theme.Custom?) = editorSaveMutex.withLock {
        withContext(NonCancellable) {
            val theme = withContext(Dispatchers.Main.immediate) { customThemes.firstOrNull { it.name == name } }
            check(expected == null || theme == expected) { "皮肤已变更，请重新打开操作菜单" }
            if (theme == null) return@withContext
            val retained = withContext(Dispatchers.Main.immediate) { customThemes.filter { it.name != name } }
            withContext(Dispatchers.IO) { ThemeFilesManager.deleteThemeFiles(theme, retained) }
            withContext(Dispatchers.Main.immediate) {
                themeListRevision++
                customThemes.removeAll { it.name == name }
                if (activeTheme.name == name) activeTheme = evaluateActiveTheme()
                fireThemeListChange()
            }
        }
    }

    suspend fun deleteCustomThemes(names: Set<String>): Map<String, Throwable> = deleteCustomThemes(names, emptyMap())

    private suspend fun deleteCustomThemes(
        names: Set<String>,
        expected: Map<String, Theme.Custom>,
    ): Map<String, Throwable> {
        val failures = linkedMapOf<String, Throwable>()
        for (name in names) {
            if (name == RANDOM_THEME_NAME) continue
            try {
                deleteThemeFromEditor(name, expected[name])
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failures[name] = error
            }
        }
        return failures
    }

    fun selectThemeFamily(family: ThemeFamily, preferDark: Boolean? = null) {
        if (preferDark != null) {
            prefs.followSystemDayNightTheme.setValue(false)
            prefs.fixedDarkMode.setValue(preferDark)
        }
        val light = family.themeFor(preferDark = false)
        val dark = family.themeFor(preferDark = true)
        prefs.lightModeTheme.setValue(light)
        prefs.darkModeTheme.setValue(dark)
        val useDark = if (prefs.followSystemDayNightTheme.getValue()) isDarkMode
        else prefs.fixedDarkMode.getValue()
        val selected = if (useDark) dark else light
        if (prefs.followSystemDayNightTheme.getValue()) activeTheme = selected
        else setNormalModeTheme(selected)
    }

    fun getAllThemeFamilies(): List<ThemeFamily> = ThemeFamily.group(getAllThemes())

    /**
     * 随机选主题：从主题库的全部主题（不含正在使用中的那个）里随机挑一个，
     * 走 [selectThemeFamily] 设为当前（双模皮肤对会自动带上亮暗跟随逻辑）。
     * 由「随机选主题」开关在每次键盘升起时调用；库中只有一个主题时不切换。
     */
    fun pickRandomThemeFromLibrary(): Boolean {
        val families = getAllThemeFamilies()
        val activeId = activeThemeFamily(families).id
        val candidates = families.filter { it.id != activeId }
        if (candidates.isEmpty()) return false
        selectThemeFamily(candidates.random())
        return true
    }

    @JvmOverloads
    fun activeThemeFamily(families: List<ThemeFamily> = getAllThemeFamilies()): ThemeFamily =
        ThemeFamily.findForTheme(families, activeTheme)
            ?: ThemeFamily("default", DefaultTheme.name, DefaultTheme, null)

    fun setFixedAppearanceDark(dark: Boolean) {
        prefs.fixedDarkMode.setValue(dark)
        if (!prefs.followSystemDayNightTheme.getValue()) {
            setNormalModeTheme(activeThemeFamily().themeFor(preferDark = dark))
        }
    }

    fun applyFollowSystemChange(followSystem: Boolean) {
        val family = activeThemeFamily()
        val light = family.themeFor(preferDark = false)
        val dark = family.themeFor(preferDark = true)
        prefs.lightModeTheme.setValue(light)
        prefs.darkModeTheme.setValue(dark)
        if (followSystem) {
            activeTheme = if (isDarkMode) dark else light
        } else {
            setNormalModeTheme(if (prefs.fixedDarkMode.getValue()) dark else light)
        }
    }

    private suspend fun occupiedDraftNames(): Set<String> {
        val known = withContext(Dispatchers.Main.immediate) { getAllThemes().map { it.name } }
        return withContext(Dispatchers.IO) { ThemeFilesManager.installedThemeNames() } + known
    }

    suspend fun newCopyName(source: Theme): String {
        val occupied = occupiedDraftNames()
        val stem = appContext.getString(R.string.theme_copy_name, source.name)
        return generateSequence(1) { it + 1 }.map { index ->
            val suffix = if (index == 1) "" else " ($index)"
            (stem + suffix).takeIf(ThemeFamily::fitsDefinitionFilename)
                ?: (appContext.getString(R.string.theme_copy_short_name) + suffix)
        }.first { name -> occupied.none { it.equals(name, ignoreCase = true) } }
    }

    suspend fun createCounterpartDraft(source: Theme.Custom): Theme.Custom {
        val occupied = occupiedDraftNames()
        val targetDark = !source.isDark
        val base = if (targetDark) ThemePreset.MaterialDark else ThemePreset.MaterialLight
        return Theme.Custom(
            name = ThemeFamily.counterpartName(source, occupied),
            backgroundImage = null,
            isDark = targetDark,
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
            accentKeyBackgroundColor = source.accentKeyBackgroundColor,
            accentKeyTextColor = source.accentKeyTextColor,
            keyPressHighlightColor = base.keyPressHighlightColor,
            keyShadowColor = base.keyShadowColor,
            popupBackgroundColor = base.popupBackgroundColor,
            popupTextColor = base.popupTextColor,
            spaceBarColor = base.spaceBarColor,
            dividerColor = base.dividerColor,
            clipboardEntryColor = base.clipboardEntryColor,
            genericActiveBackgroundColor = source.genericActiveBackgroundColor,
            genericActiveForegroundColor = source.genericActiveForegroundColor,
            boundIconTheme = source.boundIconTheme,
            boundFontSet = source.boundFontSet,
            boundSoundSet = source.boundSoundSet,
            boundKeyboardLayout = source.boundKeyboardLayout,
        )
    }

    /** Publish both independent copies to the list after both definitions are saved. */
    suspend fun createThemePair(
        lightSource: Theme.Custom,
        darkSource: Theme.Custom,
        name: String,
    ): ThemeFamily = editorSaveMutex.withLock {
        withContext(NonCancellable) {
            val themes = withContext(Dispatchers.Main.immediate) {
                check(lightSource.name != darkSource.name &&
                    lightSource in customThemes && darkSource in customThemes) { "源皮肤已变更，请重新选择" }
                getAllThemes()
            }
            val copies = withContext(Dispatchers.IO) {
                ThemeFilesManager.duplicateThemePair(lightSource, darkSource, name, themes)
            }
            withContext(Dispatchers.Main.immediate) {
                customThemes.addAll(0, copies)
                themeListRevision++
                val family = getAllThemeFamilies().first { family ->
                    family.isPairGenerated && copies.all { family.contains(it) }
                }
                fireThemeListChange()
                family
            }
        }
    }

    suspend fun dissolveThemePair(family: ThemeFamily): Result<List<String>> {
        if (!family.isPairGenerated) return Result.failure(IllegalArgumentException("请选择已配对的自定义皮肤"))
        val sources = family.deletableThemes
        val base = ThemeFamily.parseBase(sources.first()).first
        return renameVariants(sources) { themes, installed ->
            val occupied = (installed + themes.map { it.name }).toMutableSet()
            sources.map { source ->
                val label = if (source.isDark) "深色版" else "浅色版"
                val name = ThemeFamily.independentName(base, label, occupied)
                occupied += name
                source.copy(name = name, pairedFrom = null)
            }
        }.map { variants -> variants.map { it.name } }
    }

    suspend fun renameTheme(theme: Theme.Custom, newName: String): Result<Theme.Custom> =
        renameVariants(listOf(theme)) { themes, installed ->
            val name = ThemeStoragePaths.requireName(newName.trim())
            if (name == theme.name) return@renameVariants listOf(theme)
            require(name != RANDOM_THEME_NAME && themes.none { it.name == name } && name !in installed) {
                appContext.getString(R.string.theme_name_in_use, name)
            }
            listOf(theme.copy(name = name))
        }.map { it.single() }

    suspend fun renameThemeFamily(family: ThemeFamily, newName: String): Result<List<String>> {
        val sources = family.deletableThemes
        if (sources.isEmpty() || (family.isDualMode && sources.size != 2)) {
            return Result.failure(IllegalArgumentException("内置皮肤不能重命名"))
        }
        if (sources.size == 1) return renameTheme(sources.single(), newName).map { listOf(it.name) }
        return renameVariants(sources) { themes, installed ->
            val base = ThemeStoragePaths.requireName(newName.trim())
            if (base == ThemeFamily.parseBase(sources.first()).first) return@renameVariants sources
            val (light, dark) = ThemeFamily.allocatePairNames(base, themes - sources.toSet(), installed - sources.map { it.name }.toSet())
            sources.map { it.copy(name = if (it.isDark) dark else light) }
        }.map { variants -> variants.map { it.name } }
    }

    private var publishingRename = false

    private suspend fun renameVariants(
        sources: List<Theme.Custom>,
        plan: (List<Theme>, Set<String>) -> List<Theme.Custom>,
    ): Result<List<Theme.Custom>> = try {
        Result.success(editorSaveMutex.withLock {
            withContext(Dispatchers.Main.immediate + NonCancellable) {
                check(sources.all { it in customThemes }) { "皮肤已变更，请重新打开菜单" }
                val themes = getAllThemes()
                publishingRename = true
                var listChanged = false
                try {
                    val renamed = withContext(Dispatchers.IO) {
                        ThemeFilesManager.renameDefinitions(sources, prefs) { installed -> plan(themes, installed) }
                    }
                    if (renamed != sources) {
                        // A later import at either name may already have reached the main thread.
                        customThemes.removeAll(sources.toSet())
                        customThemes.addAll(0, renamed.filter { target -> customThemes.none { it.name == target.name } })
                        themeListRevision++
                        listChanged = true
                    }
                    renamed
                } finally {
                    publishingRename = false
                    activeTheme = evaluateActiveTheme()
                    if (listChanged) fireThemeListChange()
                }
            }
        })
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    }

    fun nonActiveImportName(name: String, reservedNames: Set<String> = emptySet()): String {
        val base = if (name == RANDOM_THEME_NAME) "$name (imported)" else name
        val mustPreserveActive = activeTheme.name == base && getTheme(base) is Theme.Custom
        if (!mustPreserveActive && base !in reservedNames) return base
        val imported = "$base (imported)"
        if (getTheme(imported) == null && imported !in reservedNames) return imported
        var index = 2
        while (true) {
            val candidate = "$imported $index"
            if (getTheme(candidate) == null && candidate !in reservedNames) return candidate
            index++
        }
    }

    fun deleteTheme(name: String) {
        themeListRevision++
        if (name == RANDOM_THEME_NAME) return
        customThemes.find { it.name == name }?.also {
            // Pass all themes except the one being deleted, so we can clean up unused directories
            val otherThemes = customThemes.filter { it.name != name }
            ThemeFilesManager.deleteThemeFiles(it, otherThemes)
            customThemes.remove(it)
        }
        if (activeTheme.name == name) {
            activeTheme = evaluateActiveTheme()
        }
        fireThemeListChange()
    }

    fun setNormalModeTheme(theme: Theme) {
        // Apply through the active-theme setter first so visible keyboard/candidate views refresh
        // immediately. The preference write keeps the selection across IME recreation; its change
        // callback sees the same active theme and does not emit a second change.
        activeTheme = theme
        prefs.normalModeTheme.setValue(theme)
    }

    fun isUsingConfiguredDarkTheme(): Boolean {
        if (prefs.followSystemDayNightTheme.getValue()) return isDarkMode
        val current = activeTheme
        val dark = prefs.darkModeTheme.getValue()
        val light = prefs.lightModeTheme.getValue()
        return when {
            current.name == dark.name && current.name != light.name -> true
            current.name == light.name && current.name != dark.name -> false
            else -> prefs.fixedDarkMode.getValue()
        }
    }

    /**
     * Switch to the opposite configured day/night theme and disable system following so the
     * selection is immediately visible and remains active after the IME is recreated.
     */
    fun toggleConfiguredDayNightTheme(): Theme {
        val nextTheme = if (isUsingConfiguredDarkTheme()) {
            prefs.lightModeTheme.getValue()
        } else {
            prefs.darkModeTheme.getValue()
        }
        if (prefs.followSystemDayNightTheme.getValue()) {
            prefs.followSystemDayNightTheme.setValue(false)
        }
        prefs.fixedDarkMode.setValue(nextTheme.isDark)
        setNormalModeTheme(nextTheme)
        return nextTheme
    }

    private fun evaluateActiveTheme(): Theme {
        return if (prefs.followSystemDayNightTheme.getValue()) {
            if (isDarkMode) prefs.darkModeTheme else prefs.lightModeTheme
        } else {
            prefs.normalModeTheme
        }.getValue()
    }

    @Keep
    private val onThemePrefsChange = ManagedPreferenceProvider.OnChangeListener { key ->
        if (publishingRename && (key in prefs.dayNightModePrefNames || key == prefs.normalModeTheme.key)) return@OnChangeListener
        if (key in prefs.typingEffectPrefNames) return@OnChangeListener
        if (prefs.dayNightModePrefNames.contains(key)) {
            activeTheme = evaluateActiveTheme()
        } else {
            fireChange()
        }
    }

    fun init(configuration: Configuration): Job? {
        isDarkMode = configuration.isDarkMode()
        monetThemes = loadMonetThemes()
        // Appearance changes refresh theme consumers. Typing effects listen to their own preferences.
        prefs.registerOnChangeListener(onThemePrefsChange)
        _activeTheme = evaluateActiveTheme()
        syncBoundResources(_activeTheme)
        // 新装/升级用户从未用过随机主题时，主题列表也要直接出现随机主题卡片：
        // 这里仅生成并持久化槽位，不切换用户当前主题。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !appContext.userManager.isUserUnlocked) return null
        val revision = themeListRevision
        return FcitxApplication.getInstance().coroutineScope.launch {
            val themes = withContext(Dispatchers.IO) { ThemeFilesManager.listThemes() }
            if (themeListRevision == revision) applyRefreshedThemes(themes)
            // Publish the saved theme before the first random-slot generation/scoring pass.
            ensureRandomSlotSeeded()
        }
    }

    /**
     * 保证随机主题槽位存在；存在则直接返回，不覆盖已有结果。
     *
     * 仅生成并持久化，不调用 applyRandomTheme()——不能在用户只是打开主题列表时
     * 擅自切换他正在用的主题。
     */
    suspend fun ensureRandomSlotSeeded(): RandomThemeResult = randomSlotMutex.withLock {
        var generated = false
        val cached = withContext(Dispatchers.Main.immediate) { randomSlot }
        val proposed = cached ?: withContext(Dispatchers.IO) { loadRandomSlot() }
            ?: withContext(Dispatchers.Default) {
                generated = true
                val result = ThemeRandomizer.generateBestRandomTheme(name = RANDOM_THEME_NAME)
                RandomThemeSlot(result.theme, result.candidate, result.score, result.attempts)
            }
        val slot = withContext(Dispatchers.Main.immediate) {
            if (randomSlot == null) { randomSlot = proposed; fireThemeListChange() }
            randomSlot!!
        }
        if (generated && slot === proposed) withContext(Dispatchers.IO) { persistRandomSlot(slot) }
        RandomThemeResult(slot.theme, requireNotNull(slot.candidate), requireNotNull(slot.score), slot.attempts)
    }

    fun onSystemPlatteChange(newConfig: Configuration) {
        isDarkMode = newConfig.isDarkMode()
        // 重新加载 Monet 主题（包括自定义映射）
        monetThemes = loadMonetThemes()
        // `ManagedThemePreference` finds a theme with same name in `getAllThemes()`
        // thus `evaluateActiveTheme()` should be called after updating `monetThemes`
        activeTheme = evaluateActiveTheme()
        fireThemeListChange()
    }

    @RequiresApi(Build.VERSION_CODES.N)
    fun syncToDeviceEncryptedStorage() {
        val ctx = appContext.createDeviceProtectedStorageContext()
        val sp = PreferenceManager.getDefaultSharedPreferences(ctx)
        sp.edit {
            prefs.managedPreferences.forEach {
                it.value.putValueTo(this@edit)
            }
        }
    }

}
