/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 * Behavior adapted from SandyYuR/fcitx5-android; see ORIGIN.md.
 */
package org.fcitx.fcitx5.android.input.font

import kotlinx.serialization.json.*

/** Inclusive Unicode range used to select a font face. */
data class FontRange(val location: Int, val length: Int) {
    init {
        require(location in 0..MAX_CODE_POINT) { "字符起点无效" }
        require(length > 0 && length <= MAX_CODE_POINT + 1 - location) { "字符范围越界" }
    }

    val endExclusive: Int get() = location + length
    fun contains(codePoint: Int): Boolean = codePoint in location until endExclusive

    companion object {
        private const val MAX_CODE_POINT = 0x10FFFF
    }
}

/** A clean-room ordered font face compatible with user files and Android system families. */
data class FontFace(
    val fileName: String? = null,
    val systemFamily: String? = null,
    val ranges: List<FontRange> = emptyList(),
) {
    init {
        require((fileName == null) xor (systemFamily == null)) { "字体来源必须二选一" }
        require(fileName == null || FontSet.validFileName(fileName)) { "字体文件名无效" }
        require(systemFamily == null || SystemFamilies.valid(systemFamily)) { "系统字体无效" }
    }

    val displayName: String get() = fileName ?: systemFamily!!.removePrefix(SystemFamilies.PREFIX)
    fun matches(codePoint: Int): Boolean = ranges.isEmpty() || ranges.any { it.contains(codePoint) }
}

/** Android font families exposed in the clean-room range editor. */
enum class SystemFamilies(val family: String, val title: String) {
    Sans("sans-serif", "无衬线"),
    SansMedium("sans-serif-medium", "无衬线中等"),
    Serif("serif", "衬线"),
    Monospace("monospace", "等宽"),
    Cursive("cursive", "手写"),
    Condensed("sans-serif-condensed", "紧凑"),
    Light("sans-serif-light", "细体"),
    Black("sans-serif-black", "粗体"),
    ;

    val id: String get() = PREFIX + family

    companion object {
        const val PREFIX = "android:"
        fun valid(id: String): Boolean = id.startsWith(PREFIX) && entries.any { it.id == id }
        fun fromId(id: String): SystemFamilies? = entries.firstOrNull { it.id == id }
    }
}

data class FontRangePreset(val title: String, val ranges: List<FontRange>)

object FontRangePresets {
    private fun range(start: Int, length: Int) = FontRange(start, length)
    val digits = FontRangePreset("数字 0–9", listOf(range(0x30, 10)))
    val uppercase = FontRangePreset("大写字母 A–Z", listOf(range(0x41, 26)))
    val lowercase = FontRangePreset("小写字母 a–z", listOf(range(0x61, 26)))
    val latin = FontRangePreset("基本拉丁字符", listOf(range(0x00, 128)))
    val han = FontRangePreset("常用汉字", listOf(range(0x4E00, 20_992)))
    val emoji = FontRangePreset("Emoji", listOf(
        range(0x1F600, 80),
        range(0x1F300, 768),
        range(0x1F680, 128),
        range(0x1F900, 256),
        range(0x1FA70, 144),
        range(0x2600, 256),
        range(0x2700, 192),
        range(0x1F1E6, 26),
    ))
    val all = listOf(digits, uppercase, lowercase, latin, han, emoji)
}

enum class FontRole(val key: String, val title: String, val sample: String, val defaultSize: Float) {
    Base("font", "基础字体", "QWER 你好", 20f),
    KeyMain("key_main_font", "按键主字体", "a b c QWER", 23f),
    KeyAlt("key_alt_font", "按键副字体", "!@#（）复制", 10.666667f),
    Candidate("cand_font", "候选字体", "虎整句 候选词", 20f),
    Comment("comment_font", "注释字体", "nǐ hǎo · 亻尔", 13f),
    Popup("popup_key_font", "弹出按键字体", "a A ! 你好", 23f),
    Preedit("preedit_font", "预编辑字体", "nihao 你好", 16f),
}

/** A missing size leaves the role's existing keyboard or candidate size unchanged. */
data class FontSet(
    val fonts: Map<String, List<String>> = emptyMap(),
    val sizes: Map<String, Float> = emptyMap(),
    val facesEnabled: Boolean = false,
    val faces: List<FontFace> = emptyList(),
    val extra: Map<String, JsonElement> = emptyMap(),
) {
    fun withFonts(role: FontRole, values: List<String>): FontSet = copy(
        fonts = if (values.isEmpty()) fonts - role.key else fonts + (role.key to values.distinct())
    )
    fun withSize(role: FontRole, value: Float?): FontSet =
        copy(sizes = if (value == null) sizes - role.key else sizes + (role.key to value))
    fun withFacesEnabled(enabled: Boolean): FontSet = copy(facesEnabled = enabled)
    fun withFaces(values: List<FontFace>): FontSet = copy(faces = values)
    fun withFace(index: Int, value: FontFace): FontSet {
        require(index in faces.indices) { "字体位置无效" }
        return copy(faces = faces.toMutableList().also { it[index] = value })
    }
    fun withoutFace(index: Int): FontSet {
        require(index in faces.indices) { "字体位置无效" }
        return copy(faces = faces.toMutableList().also { it.removeAt(index) })
    }
    fun moveFace(from: Int, to: Int): FontSet {
        require(from in faces.indices && to in faces.indices) { "字体位置无效" }
        if (from == to) return this
        val moved = faces.toMutableList()
        moved.add(to, moved.removeAt(from))
        return copy(faces = moved)
    }

    fun encode(): String = serializer.encodeToString(JsonObject.serializer(), buildJsonObject {
        extra.forEach { (key, value) -> put(key, value) }
        fonts.filterValues { it.isNotEmpty() }.forEach { (key, value) -> put(key, value.joinToString(",")) }
        sizes.forEach { (key, value) -> put("${key}_size", value.toString()) }
        if (facesEnabled || faces.isNotEmpty()) put(FACES_ENABLED_KEY, facesEnabled)
        if (faces.isNotEmpty()) put(FACES_KEY, buildJsonArray {
            faces.forEach { face -> addJsonObject {
                face.fileName?.let { put(FILE_KEY, it) }
                face.systemFamily?.let { put(SYSTEM_KEY, it) }
                if (face.ranges.isNotEmpty()) put(RANGES_KEY, buildJsonArray {
                    face.ranges.forEach { range -> addJsonObject {
                        put("location", range.location)
                        put("length", range.length)
                    } }
                })
            } }
        })
    }) + "\n"

    companion object {
        const val MIN_SIZE = 8f
        const val MAX_SIZE = 72f
        const val FACES_ENABLED_KEY = "font_faces_enabled"
        const val FACES_KEY = "font_faces"
        const val FILE_KEY = "url"
        const val SYSTEM_KEY = "name"
        const val RANGES_KEY = "ranges"
        private val serializer = Json { prettyPrint = true }
        val keys = FontRole.entries.map { it.key }.toSet()
        private const val MAX_FACES = 32
        val extensions = setOf("ttf", "otf", "ttc", "otc")

        fun validFileName(name: String): Boolean = name.isNotBlank() &&
            name != "." && name != ".." && name.none { it == '/' || it == '\\' || it == ',' || it.code < 32 } &&
            name.substringAfterLast('.', "").lowercase() in extensions

        fun decode(text: String): FontSet {
            require(text.length <= 1024 * 1024) { "字体配置文件过大" }
            val obj = normalizeBundledFontSet(Json.parseToJsonElement(withoutComments(text)).jsonObject)
            val fonts = mutableMapOf<String, List<String>>()
            val sizes = mutableMapOf<String, Float>()
            var facesEnabled = false
            val faces = mutableListOf<FontFace>()
            val extra = mutableMapOf<String, JsonElement>()
            obj.forEach { (key, value) ->
                when {
                    key == FACES_ENABLED_KEY -> facesEnabled = value.jsonPrimitive.booleanOrNull
                        ?: error("字体开关必须为布尔值")
                    key == FACES_KEY -> {
                        require(value.jsonArray.size <= MAX_FACES) { "字符字体最多32项" }
                        value.jsonArray.forEach { element -> faces += decodeFace(element.jsonObject) }
                    }
                    key in keys -> {
                        val names = when (value) {
                            is JsonArray -> value.map { it.jsonPrimitive.content }
                            is JsonPrimitive -> value.content.split(',')
                            else -> error("无效字体列表：$key")
                        }.map(String::trim).filter(String::isNotEmpty).distinct()
                        require(names.all(::validFileName)) { "字体名称无效：$key" }
                        fonts[key] = names
                    }
                    key.endsWith("_size") && key.removeSuffix("_size") in keys -> {
                        val size = value.jsonPrimitive.content.toFloatOrNull()
                        require(size != null && size.isFinite() && size in MIN_SIZE..MAX_SIZE) { "字号须在8–72sp之间：$key" }
                        sizes[key.removeSuffix("_size")] = size
                    }
                    else -> extra[key] = value
                }
            }
            return FontSet(fonts, sizes, facesEnabled, faces, extra)
        }

        private fun normalizeBundledFontSet(obj: JsonObject): JsonObject {
            // Older dual-mode skin bundles wrote the font roles under "fonts".
            val nestedFonts = obj["fonts"] as? JsonObject ?: return obj
            if (obj["sizes"] != JsonObject(emptyMap()) ||
                obj["facesEnabled"] != JsonPrimitive(false) ||
                obj["faces"] != JsonArray(emptyList()) ||
                !keys.containsAll(nestedFonts.keys)
            ) return obj
            return buildJsonObject {
                nestedFonts.forEach { (role, fileNames) -> put(role, fileNames) }
                obj.forEach { (key, value) ->
                    if (key !in setOf("fonts", "sizes", "facesEnabled", "faces")) put(key, value)
                }
            }
        }

        private fun decodeFace(obj: JsonObject): FontFace {
            require(obj.keys.all { it in setOf(FILE_KEY, SYSTEM_KEY, RANGES_KEY) }) { "字符字体包含未知字段" }
            val fileName = obj[FILE_KEY]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val systemFamily = obj[SYSTEM_KEY]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            require((fileName == null) xor (systemFamily == null)) { "字符字体来源必须二选一" }
            require(fileName == null || validFileName(fileName)) { "字符字体文件名无效" }
            require(systemFamily == null || SystemFamilies.valid(systemFamily)) { "字符字体系统名称无效" }
            val ranges = obj[RANGES_KEY]?.jsonArray?.map { item ->
                val range = item.jsonObject
                require(range.keys.all { it == "location" || it == "length" }) { "字符范围字段无效" }
                FontRange(
                    location = range["location"]?.jsonPrimitive?.intOrNull ?: error("缺少字符起点"),
                    length = range["length"]?.jsonPrimitive?.intOrNull ?: error("缺少字符长度"),
                )
            }.orEmpty().distinct()
            return FontFace(fileName, systemFamily, ranges)
        }

        /** JSONC comments are stripped only outside strings, preserving paths and escaped quotes. */
        private fun withoutComments(text: String): String = buildString {
            var i = 0
            var quoted = false
            while (i < text.length) {
                val c = text[i]
                if (quoted) {
                    append(c); i++
                    if (c == '\\' && i < text.length) append(text[i++])
                    else if (c == '"') quoted = false
                } else when {
                    c == '"' -> { quoted = true; append(c); i++ }
                    text.startsWith("//", i) -> { while (i < text.length && text[i] != '\n') i++ }
                    text.startsWith("/*", i) -> {
                        val end = text.indexOf("*/", i + 2)
                        require(end >= 0) { "字体配置注释未结束" }
                        append(' '); i = end + 2
                    }
                    else -> { append(c); i++ }
                }
            }
        }
    }
}
