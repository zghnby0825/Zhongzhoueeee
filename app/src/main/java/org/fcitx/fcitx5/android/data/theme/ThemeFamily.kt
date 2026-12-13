/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.data.theme

/**
 * 统一的主题家族：将同一个主题的浅色版与深色版合并为一张卡片与一次选择。
 * 单模主题同样以 ThemeFamily 表示（仅 light 或仅 dark 非空），100% 兼容旧版单色皮肤。
 */
data class ThemeFamily(
    val id: String,
    val displayName: String,
    val light: Theme?,
    val dark: Theme?,
) {
    init {
        require(light != null || dark != null) { "ThemeFamily must have at least one variant" }
    }

    val isDualMode: Boolean get() = light != null && dark != null

    val primaryTheme: Theme get() = light ?: dark!!

    val isBuiltin: Boolean get() = primaryTheme is Theme.Builtin || primaryTheme is Theme.Monet

    val isCustom: Boolean get() = light is Theme.Custom || dark is Theme.Custom

    val isRandom: Boolean get() = primaryTheme.name == RANDOM_THEME_NAME

    /** 由「皮肤配对」功能生成的双模对（两块都带 pairedFrom 标记），可解散回到单独皮肤。 */
    val isPairGenerated: Boolean
        get() = isDualMode &&
            (light as? Theme.Custom)?.pairedFrom != null &&
            (dark as? Theme.Custom)?.pairedFrom != null

    val deletableThemes: List<Theme.Custom>
        get() = if (isRandom) emptyList() else listOfNotNull(light as? Theme.Custom, dark as? Theme.Custom)

    fun themeFor(preferDark: Boolean): Theme = if (preferDark) {
        dark ?: light!!
    } else {
        light ?: dark!!
    }

    fun contains(theme: Theme?): Boolean {
        if (theme == null) return false
        return light?.name == theme.name || dark?.name == theme.name
    }

    fun containsName(name: String?): Boolean {
        if (name == null) return false
        return light?.name == name || dark?.name == name
    }

    fun subtitle(): String = when {
        isRandom -> "随机生成"
        isDualMode -> if (isBuiltin) "内置 · 亮/暗双模" else "亮/暗双模"
        light != null -> if (isBuiltin) "内置 · 浅色" else "浅色"
        else -> if (isBuiltin) "内置 · 深色" else "深色"
    }

    companion object {
        private const val RANDOM_THEME_NAME = "随机主题"
        internal const val DEFAULT_PAIR_NAME = "双模皮肤"

        private val LIGHT_SUFFIXES = listOf(
            "·浅色", "・浅色", " 浅色", "-浅色", "_浅色", "浅色",
            "·亮色", " 亮色", "-亮色", "亮色",
            " Light", "-light", "_light", "Light",
        )
        private val DARK_SUFFIXES = listOf(
            "·深色", "・深色", " 深色", "-深色", "_深色", "深色",
            "·暗色", " 暗色", "-暗色", "暗色",
            " Dark", "-dark", "_dark", "Dark",
        )

        /**
         * 提取主题的基础展示名和规范化分组键（大小写不敏感、忽略分隔符差异），
         * 使 `wechat-light` / `WeChat Dark`、`MaterialLight` / `MaterialDark`、
         * `元书·Write2026·浅色` / `元书·Write2026·深色`、`ios` / `ios 深色` 都能自然合并。
         */
        internal fun parseBase(theme: Theme): Pair<String, String> = parseBase(theme.name, theme.isDark)

        private fun parseBase(name: String, isDark: Boolean): Pair<String, String> {
            val raw = name.trim()
            if (raw == RANDOM_THEME_NAME) return raw to raw.lowercase()
            val suffixes = if (isDark) DARK_SUFFIXES else LIGHT_SUFFIXES
            var base = raw
            for (suffix in suffixes) {
                if (raw.length > suffix.length && raw.endsWith(suffix, ignoreCase = true)) {
                    base = raw.dropLast(suffix.length).trimEnd('·', '・', '-', '_', ' ')
                    break
                }
            }
            if (base.isEmpty()) base = raw
            val key = normalizeKey(base)
            return base to key
        }

        private fun normalizeKey(base: String): String =
            base.lowercase().replace(Regex("[\\s\\-_·・]+"), "")

        internal fun validatePairName(name: String): String {
            val base = ThemeStoragePaths.requireName(name.trim().ifEmpty { DEFAULT_PAIR_NAME })
            require(base != RANDOM_THEME_NAME && normalizeKey(base).isNotEmpty()) { "Invalid pair name" }
            pairNames(base)
            return base
        }

        internal fun allocatePairNames(
            name: String,
            themes: List<Theme>,
            installedNames: Set<String>,
        ): Pair<String, String> {
            val base = validatePairName(name)
            val knownNames = themes.mapTo(mutableSetOf()) { it.name }
            val keys = themes.mapTo(mutableSetOf()) { parseBase(it).second }
            (installedNames - knownNames).forEach {
                keys.add(parseBase(it, false).second)
                keys.add(parseBase(it, true).second)
            }
            val names = knownNames + installedNames
            var candidate = base
            var index = 2
            while (true) {
                val (light, dark) = pairNames(candidate)
                if (normalizeKey(candidate) !in keys && light !in names && dark !in names) return light to dark
                candidate = "$base (${index++})"
            }
        }

        private fun pairNames(base: String): Pair<String, String> {
            val light = ThemeStoragePaths.requireName("$base·浅色")
            val dark = ThemeStoragePaths.requireName("$base·深色")
            require(fitsDefinitionFilename(light)) { "Pair name is too long" }
            return light to dark
        }

        internal fun fitsDefinitionFilename(name: String): Boolean =
            name.length <= 200 && "$name.json".toByteArray(Charsets.UTF_8).size <= 255

        internal fun independentName(base: String, label: String, occupied: Set<String>): String {
            val families = occupied.flatMap { listOf(parseBase(it, false).second, parseBase(it, true).second) }.toSet()
            return generateSequence(1) { it + 1 }.map { index ->
                val suffix = if (index == 1) "" else " ($index)"
                "$base $label$suffix".takeIf(::fitsDefinitionFilename) ?: "$label$suffix"
            }.first { normalizeKey(it) !in families }
        }

        /**
         * 将扁平的主题列表按基础名合并为亮/暗统一家族，保持每个家族首次出现的顺序。
         */
        fun group(themes: List<Theme>): List<ThemeFamily> {
            data class Bucket(
                val key: String,
                var displayName: String,
                var light: Theme? = null,
                var dark: Theme? = null,
            )

            val buckets = linkedMapOf<String, Bucket>()
            val extras = mutableListOf<ThemeFamily>()

            for (theme in themes) {
                if (theme.name == RANDOM_THEME_NAME) {
                    val key = "__random__"
                    if (key !in buckets) {
                        buckets[key] = Bucket(
                            key = key,
                            displayName = theme.name,
                            light = if (!theme.isDark) theme else null,
                            dark = if (theme.isDark) theme else null,
                        )
                    }
                    continue
                }
                val (base, key) = parseBase(theme)
                val existing = buckets[key]
                if (existing == null) {
                    buckets[key] = Bucket(
                        key = key,
                        displayName = base,
                        light = if (!theme.isDark) theme else null,
                        dark = if (theme.isDark) theme else null,
                    )
                } else {
                    if (!theme.isDark && existing.light == null) {
                        existing.light = theme
                        // 优先采用更易读的展示名（例如含大写或中文的变体）
                        if (base.any { it.isUpperCase() } && existing.displayName.none { it.isUpperCase() }) {
                            existing.displayName = base
                        }
                    } else if (theme.isDark && existing.dark == null) {
                        existing.dark = theme
                        if (base.any { it.isUpperCase() } && existing.displayName.none { it.isUpperCase() }) {
                            existing.displayName = base
                        }
                    } else {
                        // 罕见情况：同基础名下已有同极性变体，独立成卡避免吞掉用户皮肤
                        extras += ThemeFamily(
                            id = "single:${theme.name}",
                            displayName = theme.name,
                            light = if (!theme.isDark) theme else null,
                            dark = if (theme.isDark) theme else null,
                        )
                    }
                }
            }

            val grouped = buckets.values.map { b ->
                val display = when (b.key) {
                    "monet" -> "莫奈取色"
                    else -> b.displayName
                }
                ThemeFamily(
                    id = b.key,
                    displayName = display,
                    light = b.light,
                    dark = b.dark,
                )
            }
            return grouped + extras
        }

        fun findForTheme(families: List<ThemeFamily>, theme: Theme?): ThemeFamily? {
            if (theme == null) return families.firstOrNull()
            return families.firstOrNull { it.contains(theme) } ?: families.firstOrNull()
        }

        /**
         * 为已有单色主题生成配对变体的默认名称，保证能自动归入同一个 ThemeFamily。
         */
        fun counterpartName(source: Theme, occupied: Set<String> = emptySet()): String {
            val (base, _) = parseBase(source)
            val suffixes = if (source.isDark) LIGHT_SUFFIXES else DARK_SUFFIXES
            val name = suffixes.asSequence().map { base + it }.firstOrNull { candidate ->
                occupied.none { it.equals(candidate, ignoreCase = true) } && fitsDefinitionFilename(candidate)
            }
            return ThemeStoragePaths.requireName(requireNotNull(name) { "无法分配配对主题名称" })
        }
    }
}
