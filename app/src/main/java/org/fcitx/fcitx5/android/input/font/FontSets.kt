/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 * Ordered fallback behavior adapted from SandyYuR/fcitx5-android; see ORIGIN.md.
 */
package org.fcitx.fcitx5.android.input.font

import android.content.Context
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.AtomicFile
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.data.theme.ThemeStoragePaths
import org.fcitx.fcitx5.android.input.config.ConfigProviders
import org.fcitx.fcitx5.android.input.config.UserConfigFiles
import timber.log.Timber
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

/**
 * 命名字体集与字体文件管理器。
 *
 * - 默认字体集保存在 `fonts/fontset.json`（兼容既有配置），其余命名字体集保存在 `fonts/sets/<name>.json`。
 * - 生效优先级：编辑器局部预览 > 当前激活皮肤绑定的字体集 > 用户全局选中的字体集。
 * - 同时向后兼容旧版主题单字体字段 `boundFont`。
 */
object FontSets {
    const val DEFAULT_SET_NAME = "default"
    private const val SETS_DIR_NAME = "sets"

    data class ResolvedFace(val face: FontFace, val typeface: Typeface)
    data class Snapshot(
        val config: FontSet = FontSet(),
        val typefaces: Map<String, Typeface> = emptyMap(),
        val faces: List<ResolvedFace> = emptyList(),
    )

    private data class PreviewOverride(
        val snapshot: Snapshot?,
        val legacyTypeface: Typeface?,
    )

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "GooseFonts").apply { isDaemon = true } }
    private val dispatcher = worker.asCoroutineDispatcher()
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    @Volatile private var initializedDir: String? = null
    @Volatile private var globalSnapshot = Snapshot()
    @Volatile private var globalSetName: String = DEFAULT_SET_NAME
    @Volatile private var boundFontSetName: String? = null
    @Volatile private var boundFontSetSnapshot: Snapshot? = null

    // 向后兼容旧版单字体绑定字段 boundFont
    @Volatile private var themeBoundFontSpec: String? = null
    @Volatile private var themeBoundTypeface: Typeface? = null

    private val previewOverrideLocal = ThreadLocal<PreviewOverride?>()

    @Volatile var revision = 0L
        private set
    private var signature: String? = null
    private val typefaceCache = linkedMapOf<String, Typeface?>()
    private val resolvedSetCache = linkedMapOf<String, Pair<String, Snapshot>>()

    /** 当前实际生效的字体集快照（优先级：局部预览 > 主题绑定字体集 > 全局字体集）。 */
    val snapshot: Snapshot
        get() {
            val preview = previewOverrideLocal.get()
            if (preview != null) return preview.snapshot ?: globalSnapshot
            return boundFontSetSnapshot ?: globalSnapshot
        }

    /** 仅在未绑定字体集且命中旧单字体字段或单字体预览时非空。 */
    fun activeBoundTypeface(): Typeface? {
        val preview = previewOverrideLocal.get()
        if (preview != null) return preview.legacyTypeface
        if (boundFontSetSnapshot != null) return null
        return themeBoundTypeface
    }

    /** 当前全局选中的字体集名称。 */
    fun activeGlobalSetName(context: Context): String {
        val stored = FontSetPreferences.active(context)?.trim()?.takeIf { it.isNotEmpty() }
            ?: return DEFAULT_SET_NAME
        return existingFontSetName(context, stored) ?: DEFAULT_SET_NAME
    }

    /** 当前实际生效的字体集名称（优先主题绑定且存在的字体集，否则全局字体集）。 */
    fun activeEffectiveSetName(context: Context): String {
        val bound = boundFontSetName
        if (!bound.isNullOrBlank() && boundFontSetSnapshot != null) return bound
        return activeGlobalSetName(context)
    }

    fun boundFontSetNameOrNull(): String? = boundFontSetName

    fun displaySetName(name: String): String =
        if (name == DEFAULT_SET_NAME) "默认" else name

    fun directory(context: Context): File = UserConfigFiles.fontsDir() ?: File(context.filesDir, "fonts")

    fun setsDirectory(context: Context): File = File(directory(context), SETS_DIR_NAME)

    fun configFile(context: Context, setName: String = DEFAULT_SET_NAME): File {
        if (setName == DEFAULT_SET_NAME) return File(directory(context), "fontset.json")
        themeProfileFile(context, setName)?.let { return it }
        val dir = setsDirectory(context)
        return ThemeStoragePaths.json(dir, setName)
    }

    /** Skin bundles own a private font directory; editor imports use the shared directory. */
    fun fontFile(context: Context, name: String, setName: String): File {
        require(FontSet.validFileName(name)) { "字体文件名无效" }
        val bundled = themeProfileFile(context, setName)?.parentFile?.let { File(it, name) }
        return bundled?.takeIf(File::isFile) ?: File(directory(context), name)
    }

    /** File used by the existing font provider for the current global selection. */
    fun globalConfigFile(context: Context): File =
        configFile(context, activeGlobalSetName(context))

    /** Existing skin bundles keep their font profiles beside the theme resources. */
    fun themeProfileFile(context: Context, setName: String): File? =
        UserConfigFiles.themeFontsetJson(setName)?.takeIf { it.isFile }

    fun fontSetExists(context: Context, setName: String): Boolean {
        val trimmed = setName.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed == DEFAULT_SET_NAME) return true
        if (themeProfileFile(context, trimmed) != null) return true
        return runCatching {
            val dir = setsDirectory(context)
            ThemeStoragePaths.json(dir, trimmed).isFile
        }.getOrDefault(false)
    }

    fun existingFontSetName(context: Context, setName: String): String? {
        val name = setName.trim()
        if (fontSetExists(context, name)) return name
        return name.takeIf { fontSetExists(context, it) }
    }

    fun validateCustomSetName(raw: String): String {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "请输入字体集名称" }
        require(!trimmed.equals(DEFAULT_SET_NAME, ignoreCase = true) && trimmed != "默认") {
            "「$trimmed」为系统保留名称"
        }
        ThemeStoragePaths.requireName(trimmed)
        return trimmed
    }

    fun listFontSetsBlocking(context: Context): List<String> {
        val dir = setsDirectory(context)
        val custom = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            .orEmpty()
            .mapNotNull { file ->
                val name = file.nameWithoutExtension
                if (name.equals(DEFAULT_SET_NAME, ignoreCase = true)) return@mapNotNull null
                runCatching {
                    require(ThemeStoragePaths.within(dir, file) == ThemeStoragePaths.json(dir, name))
                    name
                }.getOrNull()
            }
            .sortedWith(String.CASE_INSENSITIVE_ORDER)
        val profiles = File(directory(context), "theme-fontsets").listFiles()
            ?.filter { it.isDirectory && themeProfileFile(context, it.name) != null }
            ?.map { it.name }.orEmpty()
        return listOf(DEFAULT_SET_NAME) + (custom + profiles).distinct()
            .filterNot { it.equals(DEFAULT_SET_NAME, ignoreCase = true) }
            .sortedWith(String.CASE_INSENSITIVE_ORDER)
    }

    suspend fun listFontSets(context: Context): List<String> = withContext(dispatcher) {
        listFontSetsBlocking(context)
    }

    fun referencedFontFiles(config: FontSet): Set<String> =
        (config.fonts.values.flatten() + config.faces.mapNotNull { it.fileName }).toSet()

    fun allReferencedFontFilesBlocking(context: Context): Set<String> {
        val result = linkedSetOf<String>()
        listFontSetsBlocking(context).forEach { name ->
            runCatching { readFontSetBlocking(context, name) }.getOrNull()?.let { cfg ->
                result += referencedFontFiles(cfg)
            }
        }
        return result
    }

    fun resolveBoundFontTypeface(context: Context, spec: String?): Typeface? {
        val target = spec?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (target.startsWith(SystemFamilies.PREFIX)) {
            return SystemFamilies.fromId(target)?.let {
                runCatching { buildSystemTypeface(it.id) }.getOrNull()
            }
        }
        if (!FontSet.validFileName(target)) return null
        val file = File(directory(context), target)
        if (!file.isFile) return null
        return runCatching { buildFaceFileTypeface(context, target) }.getOrNull()
    }

    private fun resolveNamedSetSnapshotBlocking(context: Context, requestedName: String): Snapshot? {
        ensureEnvironmentPrepared(context)
        val setName = existingFontSetName(context, requestedName) ?: return null
        val config = runCatching { readFontSetBlocking(context, setName) }.getOrNull() ?: return null
        val key = computeSignature(context, setName, config)
        synchronized(resolvedSetCache) {
            resolvedSetCache[setName]?.let { (cachedKey, snap) ->
                if (cachedKey == key) return snap
            }
        }
        val resolved = resolve(context, config, setName).copy(config = config)
        synchronized(resolvedSetCache) {
            if (resolvedSetCache.size >= 16 && setName !in resolvedSetCache) {
                resolvedSetCache.remove(resolvedSetCache.keys.first())
            }
            resolvedSetCache[setName] = key to resolved
        }
        return resolved
    }

    /** 兼容旧调用签名（仅传单字体 spec）。 */
    fun syncThemeBinding(context: Context, legacyBoundFont: String?) {
        syncThemeBinding(context, boundFontSet = null, legacyBoundFont = legacyBoundFont)
    }

    /** 根据当前激活的键盘皮肤同步字体集绑定（同时向后兼容遗留 `boundFont`）。 */
    fun syncThemeBinding(context: Context, boundFontSet: String?, legacyBoundFont: String? = null) {
        val normalizedSet = boundFontSet?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedSet != null) {
            val resolved = resolveNamedSetSnapshotBlocking(context, normalizedSet)
            boundFontSetName = existingFontSetName(context, normalizedSet) ?: normalizedSet
            boundFontSetSnapshot = resolved
            themeBoundFontSpec = null
            themeBoundTypeface = null
            return
        }
        boundFontSetName = null
        boundFontSetSnapshot = null
        val normalizedLegacy = legacyBoundFont?.trim()?.takeIf { it.isNotEmpty() }
        themeBoundFontSpec = normalizedLegacy
        themeBoundTypeface = resolveBoundFontTypeface(context, normalizedLegacy)
    }

    fun prewarmBoundFont(context: Context, spec: String?) {
        resolveBoundFontTypeface(context, spec)
    }

    fun prewarmThemeBinding(context: Context, boundFontSet: String?, legacyBoundFont: String? = null) {
        val normalizedSet = boundFontSet?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedSet != null) {
            resolveNamedSetSnapshotBlocking(context, normalizedSet)
        } else if (!legacyBoundFont.isNullOrBlank()) {
            resolveBoundFontTypeface(context, legacyBoundFont)
        }
    }

    /** 在预览块中按指定绑定字体集（或遗留单字体）临时渲染，执行结束自动恢复。 */
    fun <T> withPreviewFontSet(
        context: Context,
        boundFontSet: String?,
        legacyBoundFont: String? = null,
        block: () -> T,
    ): T {
        val previous = previewOverrideLocal.get()
        val normalizedSet = boundFontSet?.trim()?.takeIf { it.isNotEmpty() }
        val override = if (normalizedSet != null) {
            val snap = resolveNamedSetSnapshotBlocking(context, normalizedSet)
            PreviewOverride(snapshot = snap, legacyTypeface = null)
        } else {
            val legacy = resolveBoundFontTypeface(context, legacyBoundFont)
            PreviewOverride(snapshot = null, legacyTypeface = legacy)
        }
        previewOverrideLocal.set(override)
        return try {
            block()
        } finally {
            if (previous == null) previewOverrideLocal.remove() else previewOverrideLocal.set(previous)
        }
    }

    /** 兼容旧单字体预览调用。 */
    fun <T> withPreviewFont(context: Context, spec: String?, block: () -> T): T =
        withPreviewFontSet(context, boundFontSet = null, legacyBoundFont = spec, block = block)

    fun boundFontDisplayName(spec: String?): String? {
        val normalized = spec?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        SystemFamilies.fromId(normalized)?.let { return "系统 · ${it.title}" }
        return normalized
    }

    fun addListener(listener: () -> Unit) { listeners.add(listener) }
    fun removeListener(listener: () -> Unit) { listeners.remove(listener) }

    fun initialize(context: Context) {
        val app = context.applicationContext
        if (org.fcitx.fcitx5.android.FcitxApplication.getInstance().isDirectBootMode) return
        synchronized(this) {
            if (initializedDir == directory(app).absolutePath) return
            initializedDir = directory(app).absolutePath
        }
        worker.execute {
            runCatching {
                ensureEnvironmentPrepared(app)
                val activeName = activeGlobalSetName(app)
                globalSetName = activeName
                publish(app, activeName, readFontSetBlocking(app, activeName))
            }.onFailure { Timber.w(it, "Font configuration could not be loaded") }
        }
    }

    fun refresh(context: Context) {
        worker.execute {
            runCatching { invalidateCachesAndRefreshCurrent(context, notifyConfig = false) }
                .onFailure { Timber.w(it, "Font source reload failed") }
        }
    }

    private fun ensureEnvironmentPrepared(context: Context) {
        directory(context).mkdirs()
        setsDirectory(context).mkdirs()
    }

    fun readFontSetBlocking(context: Context, setName: String = DEFAULT_SET_NAME): FontSet {
        ensureEnvironmentPrepared(context)
        val file = configFile(context, existingFontSetName(context, setName) ?: setName)
        var config = if (file.exists() || File(file.path + ".bak").exists()) {
            FontSet.decode(AtomicFile(file).openRead().bufferedReader().use { it.readText() })
        } else {
            FontSet()
        }
        return config
    }

    private fun readBlocking(context: Context): FontSet =
        readFontSetBlocking(context, activeGlobalSetName(context))

    suspend fun read(context: Context): FontSet = withContext(dispatcher) {
        readFontSetBlocking(context, activeGlobalSetName(context))
    }

    suspend fun readFontSet(context: Context, setName: String): FontSet = withContext(dispatcher) {
        readFontSetBlocking(context, setName)
    }

    suspend fun save(context: Context, config: FontSet) {
        saveFontSet(context, activeGlobalSetName(context), config)
    }

    fun saveFontSetBlocking(context: Context, setName: String, config: FontSet) {
        val targetName = if (setName == DEFAULT_SET_NAME) DEFAULT_SET_NAME else validateCustomSetName(setName)
        val validated = FontSet.decode(config.encode())
        val resolved = resolve(context, validated, targetName).copy(config = validated)
        val file = configFile(context, targetName)
        check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs()) { "无法创建字体集目录" }
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            output.write(validated.encode().toByteArray(Charsets.UTF_8))
            atomic.finishWrite(output)
        } catch (e: Exception) {
            atomic.failWrite(output)
            throw e
        }
        synchronized(resolvedSetCache) { resolvedSetCache.remove(targetName) }

        val currentGlobal = activeGlobalSetName(context)
        val isBound = targetName == boundFontSetName
        val boundChanged = isBound && boundFontSetSnapshot != resolved
        if (isBound) boundFontSetSnapshot = resolved
        if (targetName == currentGlobal) {
            globalSetName = currentGlobal
            publish(context, currentGlobal, validated, resolved, forceNotify = boundChanged)
            ConfigProviders.notifyFontsetChanged()
        } else if (boundChanged) {
            revision++
            main.post { listeners.forEach { it() } }
            ConfigProviders.notifyFontsetChanged()
        }
    }

    suspend fun saveFontSet(context: Context, setName: String, config: FontSet) = withContext(dispatcher) {
        saveFontSetBlocking(context, setName, config)
    }

    suspend fun createFontSet(context: Context, rawName: String, initial: FontSet = FontSet(), sourceName: String? = null): String =
        withContext(dispatcher) {
            val name = validateCustomSetName(rawName)
            require(!fontSetExists(context, name)) { "已存在同名字体集：$name" }
            val validated = FontSet.decode(initial.encode())
            val sourceProfile = sourceName?.let { themeProfileFile(context, it) }
            if (sourceProfile == null) {
                saveFontSetBlocking(context, name, validated)
            } else {
                val target = UserConfigFiles.themeFontsetJson(name) ?: error("字体集名称无效")
                val directory = target.parentFile!!
                check(!directory.exists() && directory.mkdirs()) { "无法创建字体集目录" }
                try {
                    referencedFontFiles(validated).forEach { font ->
                        val local = File(sourceProfile.parentFile, font)
                        if (local.isFile) local.copyTo(File(directory, font))
                    }
                    target.writeText(validated.encode())
                    saveFontSetBlocking(context, name, validated)
                } catch (error: Exception) {
                    directory.deleteRecursively()
                    throw error
                }
            }
            name
        }

    suspend fun duplicateFontSet(context: Context, sourceName: String, targetRawName: String): String =
        withContext(dispatcher) {
            val targetName = validateCustomSetName(targetRawName)
            require(!fontSetExists(context, targetName)) { "已存在同名字体集：$targetName" }
            val sourceConfig = readFontSetBlocking(context, sourceName)
            createFontSet(context, targetName, sourceConfig, sourceName)
            targetName
        }

    suspend fun renameFontSet(context: Context, oldName: String, newRawName: String): String =
        withContext(dispatcher) {
            require(oldName != DEFAULT_SET_NAME) { "默认字体集不支持重命名" }
            val newName = validateCustomSetName(newRawName)
            if (oldName == newName) return@withContext newName
            require(fontSetExists(context, oldName)) { "原字体集不存在" }
            require(!fontSetExists(context, newName)) { "已存在同名字体集：$newName" }
            val oldProfile = themeProfileFile(context, oldName)
            val oldFile = oldProfile ?: configFile(context, oldName)
            val newFile = if (oldProfile != null) {
                UserConfigFiles.themeFontsetJson(newName) ?: error("字体集名称无效")
            } else {
                configFile(context, newName)
            }
            if (oldProfile != null) {
                check(!newFile.parentFile!!.exists() && oldProfile.parentFile!!.renameTo(newFile.parentFile)) {
                    "重命名字体集失败"
                }
            } else {
                check(newFile.parentFile!!.isDirectory || newFile.parentFile!!.mkdirs()) { "无法创建字体集目录" }
                check(oldFile.renameTo(newFile)) { "重命名字体集失败" }
            }
            synchronized(resolvedSetCache) {
                resolvedSetCache.remove(oldName)
                resolvedSetCache.remove(newName)
            }
            if (FontSetPreferences.active(context) == oldName) {
                FontSetPreferences.setActive(context, newName)
                globalSetName = newName
                ConfigProviders.notifyFontsetChanged()
            }
            if (boundFontSetName == oldName) {
                boundFontSetName = newName
            }
            main.post {
                org.fcitx.fcitx5.android.data.theme.ThemeManager.updateBoundFontSetName(oldName, newName)
            }
            newName
        }

    suspend fun deleteFontSet(context: Context, name: String) = withContext(dispatcher) {
        require(name != DEFAULT_SET_NAME) { "默认字体集不可删除" }
        require(org.fcitx.fcitx5.android.data.theme.ThemeManager.themesBindingFontSet(name).isEmpty()) {
            "此字体集仍被主题绑定，请先解除绑定"
        }
        val file = configFile(context, name)
        require(file.isFile && file.delete()) { "无法删除字体集" }
        synchronized(resolvedSetCache) { resolvedSetCache.remove(name) }
        if (FontSetPreferences.active(context) == name) {
            FontSetPreferences.setActive(context, DEFAULT_SET_NAME)
            globalSetName = DEFAULT_SET_NAME
            publish(context, DEFAULT_SET_NAME, readFontSetBlocking(context, DEFAULT_SET_NAME))
            ConfigProviders.notifyFontsetChanged()
        }
    }

    suspend fun selectGlobalFontSet(context: Context, name: String) = withContext(dispatcher) {
        val target = if (name == DEFAULT_SET_NAME) DEFAULT_SET_NAME else name.trim()
        require(fontSetExists(context, target)) { "字体集不存在：$target" }
        FontSetPreferences.setActive(context, target)
        globalSetName = target
        val config = readFontSetBlocking(context, target)
        val resolved = resolve(context, config, target).copy(config = config)
        publish(context, target, config, resolved, forceNotify = true)
        ConfigProviders.notifyFontsetChanged()
    }

    private fun computeSignature(context: Context, setName: String, config: FontSet): String {
        val referenced = referencedFontFiles(config).sorted()
        return "$setName|" + config.encode() + referenced.joinToString { name ->
            fontFile(context, name, setName).let { "${it.absolutePath}:${it.length()}:${it.lastModified()}" }
        }
    }

    private fun clearResolvedCaches() {
        synchronized(typefaceCache) { typefaceCache.clear() }
        synchronized(resolvedSetCache) { resolvedSetCache.clear() }
    }

    private fun publish(
        context: Context,
        setName: String,
        config: FontSet,
        resolved: Snapshot? = null,
        forceNotify: Boolean = false,
    ) {
        val nextSignature = computeSignature(context, setName, config)
        if (!forceNotify && signature == nextSignature) return
        val nextSnapshot = (resolved ?: resolve(context, config, setName)).copy(config = config)
        val unchangedContent = !forceNotify && nextSnapshot == globalSnapshot
        globalSnapshot = nextSnapshot
        signature = nextSignature
        revision++
        if (!unchangedContent) {
            main.post { listeners.forEach { it() } }
        }
    }

    suspend fun available(context: Context): List<String> = withContext(dispatcher) {
        directory(context).listFiles().orEmpty().filter { it.isFile && FontSet.validFileName(it.name) }.map { it.name }.sorted()
    }

    suspend fun preview(context: Context, config: FontSet, setName: String = DEFAULT_SET_NAME): Snapshot =
        withContext(dispatcher) { resolve(context, config, setName) }

    private fun resolve(context: Context, config: FontSet, setName: String): Snapshot {
        val roleTypefaces = buildMap {
            config.fonts.forEach { (key, names) -> buildTypeface(context, names, setName)?.let { put(key, it) } }
        }
        val resolvedFaces = if (!config.facesEnabled) emptyList() else config.faces.mapNotNull { face ->
            runCatching {
                val typeface = if (face.fileName != null) {
                    buildFaceFileTypeface(context, face.fileName, setName)
                } else {
                    buildSystemTypeface(face.systemFamily!!)
                }
                ResolvedFace(face, typeface)
            }.onFailure { Timber.w(it, "Font face could not be loaded: %s", face.displayName) }.getOrNull()
        }
        return Snapshot(config, roleTypefaces, resolvedFaces)
    }

    private fun buildFaceFileTypeface(context: Context, name: String, setName: String = DEFAULT_SET_NAME): Typeface {
        val file = fontFile(context, name, setName)
        require(file.isFile) { "字体文件缺失：$name" }
        val cacheKey = "face:${file.absolutePath}:${file.length()}:${file.lastModified()}"
        synchronized(typefaceCache) {
            typefaceCache[cacheKey]?.let { return it }
        }
        val typeface = Typeface.createFromFile(file)
        cache(cacheKey, typeface)
        return typeface
    }

    private fun buildSystemTypeface(systemFamily: String): Typeface {
        val family = SystemFamilies.fromId(systemFamily) ?: error("未知系统字体：$systemFamily")
        val cacheKey = "system:${family.family}"
        synchronized(typefaceCache) {
            typefaceCache[cacheKey]?.let { return it }
        }
        val typeface = Typeface.create(family.family, Typeface.NORMAL)
        cache(cacheKey, typeface)
        return typeface
    }

    private fun cache(key: String, value: Typeface?) {
        synchronized(typefaceCache) {
            if (typefaceCache.size >= 64) typefaceCache.remove(typefaceCache.keys.first())
            typefaceCache[key] = value
        }
    }

    private fun buildTypeface(context: Context, names: List<String>, setName: String): Typeface? {
        val files = names.filter(FontSet::validFileName).map { fontFile(context, it, setName) }.filter(File::isFile)
        if (files.isEmpty()) return null
        val cacheKey = files.joinToString { "${it.absolutePath}:${it.length()}:${it.lastModified()}" }
        synchronized(typefaceCache) {
            if (typefaceCache.containsKey(cacheKey)) return typefaceCache[cacheKey]
        }
        val result = if (Build.VERSION.SDK_INT >= 29) {
            val families = files.mapNotNull { file ->
                runCatching { FontFamily.Builder(Font.Builder(file).build()).build() }.getOrNull()
            }
            families.firstOrNull()?.let { first ->
                runCatching {
                    val builder = Typeface.CustomFallbackBuilder(first).setSystemFallback("sans-serif")
                    families.drop(1).take(Typeface.CustomFallbackBuilder.getMaxCustomFallbackCount() - 1).forEach(builder::addCustomFallback)
                    builder.build()
                }.getOrNull()
            }
        } else {
            files.firstNotNullOfOrNull { file -> runCatching { Typeface.createFromFile(file) }.getOrNull() }
        }
        cache(cacheKey, result)
        return result
    }

    fun resolveTypeface(role: FontRole, fallback: Typeface, data: Snapshot = snapshot): Typeface {
        val effectiveData = data
        if (data === snapshot) {
            activeBoundTypeface()?.let { return it }
        }
        return effectiveData.typefaces[role.key]
            ?: (if (role == FontRole.Comment) effectiveData.typefaces[FontRole.Candidate.key] else null)
            ?: effectiveData.typefaces[FontRole.Base.key]
            ?: fallback
    }

    suspend fun deleteFont(context: Context, name: String) = withContext(dispatcher) {
        require(FontSet.validFileName(name)) { "字体文件名无效" }
        val referenced = allReferencedFontFilesBlocking(context)
        require(name !in referenced) { "字体仍被字体集引用，请先从对应字体集移除" }
        val file = File(directory(context), name)
        require(file.isFile && file.delete()) { "无法删除字体文件" }
        clearResolvedCaches()
        val activeName = activeGlobalSetName(context)
        publish(context, activeName, readFontSetBlocking(context, activeName))
        ConfigProviders.notifyFontsetChanged()
    }

    /** Import into app-owned storage; the provider URI need not stay available afterward. */
    suspend fun importFont(context: Context, uri: Uri): String = withContext(dispatcher) {
        val resolver = context.contentResolver
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        } ?: uri.lastPathSegment?.substringAfterLast('/') ?: error("无法读取字体文件名")
        require(FontSet.validFileName(name)) { "请选择TTF、OTF、TTC或OTC字体文件" }
        val dir = directory(context)
        check(dir.isDirectory || dir.mkdirs()) { "无法创建字体目录" }
        val staged = File.createTempFile(".import-", ".tmp", dir)
        try {
            resolver.openInputStream(uri)?.use { input ->
                staged.outputStream().use { output ->
                    val buffer = ByteArray(16384)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= 128L * 1024 * 1024) { "字体文件超过128MB" }
                        output.write(buffer, 0, count)
                    }
                }
            } ?: error("无法读取字体文件")
            require(staged.length() > 0) { "字体文件为空" }
            Typeface.createFromFile(staged) // Reject invalid data before it becomes selectable.
            var target = File(dir, name)
            var index = 2
            while (target.exists()) {
                target = File(dir, "${name.substringBeforeLast('.')}-${index++}.${name.substringAfterLast('.')}")
            }
            check(staged.renameTo(target)) { "字体文件保存失败" }
            clearResolvedCaches()
            val activeName = activeGlobalSetName(context)
            publish(context, activeName, readFontSetBlocking(context, activeName))
            ConfigProviders.notifyFontsetChanged()
            target.name
        } finally {
            staged.delete()
        }
    }

    internal fun invalidateCachesAndRefreshCurrent(context: Context, notifyConfig: Boolean = true) {
        clearResolvedCaches()
        val activeName = activeGlobalSetName(context)
        globalSetName = activeName
        val globalConfig = readFontSetBlocking(context, activeName)
        val boundName = boundFontSetName
        val refreshedBound = boundName?.let { resolveNamedSetSnapshotBlocking(context, it) }
        val boundChanged = boundName == boundFontSetName && refreshedBound != boundFontSetSnapshot
        if (boundChanged) {
            boundFontSetSnapshot = refreshedBound
        }
        publish(context, activeName, globalConfig, forceNotify = boundChanged)
        if (notifyConfig) ConfigProviders.notifyFontsetChanged()
    }
}
