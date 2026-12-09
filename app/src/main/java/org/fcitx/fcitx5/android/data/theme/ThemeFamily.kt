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
        internal fun parseBase(theme: Theme): Pair<String, String> {
            val raw = theme.name.trim()
            if (raw == RANDOM_THEME_NAME) return raw to raw.lowercase()
            val suffixes = if (theme.isDark) DARK_SUFFIXES else LIGHT_SUFFIXES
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
        fun counterpartName(source: Theme): String {
            val (base, _) = parseBase(source)
            val targetSuffix = if (source.isDark) "·浅色" else "·深色"
            return "$base$targetSuffix"
        }
    }
}
