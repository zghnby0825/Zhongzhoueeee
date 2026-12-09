/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.font

import android.content.Context
import android.graphics.Typeface
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.fcitx.fcitx5.android.data.theme.ThemeStoragePaths
import org.fcitx.fcitx5.android.utils.FileNames
import org.fcitx.fcitx5.android.utils.compatibleZipInputStream
import org.fcitx.fcitx5.android.utils.withTempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.Charset
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 字体集压缩包（`.zip`）导出与导入器。
 *
 * 包内结构：
 * - `fontset_bundle.json`：`{"type":"fcitx5_android_font_set","version":1,"name":"...","fontset":{...}}`
 * - `fonts/<fileName>`：该字体集引用的全部实际字体文件（TTF / OTF / TTC / OTC）
 *
 * 导入时自动把字体文件落盘至应用字体目录；若与本地已有字体同名但内容不同，自动分配
 * 不冲突的新文件名并重写字体集配置内的对应引用，避免覆盖用户原有字体。
 */
object FontSetArchive {
    const val BUNDLE_FILE_NAME = "fontset_bundle.json"
    const val BUNDLE_TYPE = "fcitx5_android_font_set"
    private val COMPATIBLE_BUNDLE_TYPES = setOf(BUNDLE_TYPE, "tigcitr_font_set")
    const val BUNDLE_VERSION = 1
    const val FONTS_ENTRY_DIR = "fonts"

    private const val MAX_JSON_BYTES = 1024 * 1024
    private const val MAX_FONT_ENTRY_BYTES = 64L * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 192L * 1024 * 1024
    private const val MAX_ENTRIES = 128

    private val prettyJson = Json { prettyPrint = true; ignoreUnknownKeys = true }

    data class ExportResult(
        val setName: String,
        val packedFontCount: Int,
        val missingFonts: List<String>,
    )

    data class ImportResult(
        val setName: String,
        val importedFontCount: Int,
        val reusedFontCount: Int,
        val renamedFonts: Map<String, String>,
    )

    /** 将指定字体集配置及其引用的全部字体文件打包为可转发 `.zip`。 */
    fun exportToZip(
        context: Context,
        setName: String,
        config: FontSet,
        dest: OutputStream,
    ): Result<ExportResult> = runCatching {
        val validated = FontSet.decode(config.encode())
        val exportName = if (setName == FontSets.DEFAULT_SET_NAME) "默认字体集" else setName.trim().ifEmpty { "字体集" }
        val referenced = FontSets.referencedFontFiles(validated).sorted()
        val missing = mutableListOf<String>()
        var packed = 0

        val fontSetObj = Json.parseToJsonElement(validated.encode()).jsonObject
        val bundleObj = buildJsonObject {
            put("type", BUNDLE_TYPE)
            put("version", BUNDLE_VERSION)
            put("name", exportName)
            put("fontset", fontSetObj)
        }
        val bundleBytes = (prettyJson.encodeToString(JsonObject.serializer(), bundleObj) + "\n")
            .toByteArray(Charsets.UTF_8)

        ZipOutputStream(dest.buffered()).use { zip ->
            zip.putNextEntry(ZipEntry(BUNDLE_FILE_NAME))
            zip.write(bundleBytes)
            zip.closeEntry()

            referenced.forEach { fileName ->
                val file = FontSets.fontFile(context, fileName, setName)
                if (file.isFile && file.length() > 0) {
                    zip.putNextEntry(ZipEntry("$FONTS_ENTRY_DIR/$fileName"))
                    FileInputStream(file).use { input -> input.copyTo(zip) }
                    zip.closeEntry()
                    packed++
                } else {
                    missing += fileName
                }
            }
        }
        ExportResult(exportName, packed, missing)
    }

    /** 快速判断字节数组是否为合法的虎鹅字体集 ZIP 包。 */
    fun canDecodeZip(bytes: ByteArray): Boolean = runCatching {
        if (bytes.size < 4 || bytes[0] != 0x50.toByte() || bytes[1] != 0x4B.toByte()) return false
        for (encoding in listOf("UTF-8", "GBK", "Big5")) {
            val matched = runCatching {
                compatibleZipInputStream(bytes.inputStream(), Charset.forName(encoding)).use { zip ->
                    var count = 0
                    var entry = zip.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory) {
                            if (++count > MAX_ENTRIES) return@use false
                            val base = FileNames.basename(entry.name)
                            if (base.equals(BUNDLE_FILE_NAME, ignoreCase = true)) {
                                val raw = readEntryBounded(zip, MAX_JSON_BYTES).toString(Charsets.UTF_8)
                                return@use isValidBundleJson(raw)
                            }
                        }
                        zip.closeEntry()
                        entry = zip.nextEntry
                    }
                    false
                }
            }.getOrDefault(false)
            if (matched) return true
        }
        false
    }.getOrDefault(false)

    private fun isValidBundleJson(raw: String): Boolean = runCatching {
        val obj = Json.parseToJsonElement(raw).jsonObject
        val type = (obj["type"] as? JsonPrimitive)?.contentOrNull
        type in COMPATIBLE_BUNDLE_TYPES && obj["fontset"] is JsonObject
    }.getOrDefault(false)

    /**
     * 从 `.zip` 字体集包（或纯 `.json` 字体集配置）导入为新的命名字体集。
     * ZIP 内的全部字体文件会同步安装到应用字体目录。
     */
    fun importFromFile(
        context: Context,
        src: InputStream,
        preferredName: String? = null,
    ): Result<ImportResult> = runCatching {
        withTempDir { tempDir ->
            val rawFile = File(tempDir, "incoming.bin")
            copyBounded(src, rawFile, MAX_TOTAL_BYTES)
            require(rawFile.length() > 0) { "导入文件为空" }

            val header = ByteArray(4)
            val headerRead = FileInputStream(rawFile).use { it.read(header) }
            val isZip = headerRead >= 4 && header[0] == 0x50.toByte() && header[1] == 0x4B.toByte() &&
                (header[2] == 0x03.toByte() || header[2] == 0x05.toByte() || header[2] == 0x07.toByte())

            if (isZip) {
                importFromZipFile(context, rawFile, tempDir, preferredName)
            } else {
                require(rawFile.length() <= MAX_JSON_BYTES) { "字体集配置文件超过 1MB" }
                val text = rawFile.readText(Charsets.UTF_8)
                val (bundleName, config) = decodeBundleOrPlainFontSet(text)
                val finalName = allocateAvailableSetName(context, preferredName ?: bundleName)
                FontSets.saveFontSetBlocking(context, finalName, config)
                ImportResult(finalName, importedFontCount = 0, reusedFontCount = 0, renamedFonts = emptyMap())
            }
        }
    }

    private fun importFromZipFile(
        context: Context,
        zipFile: File,
        tempDir: File,
        preferredName: String?,
    ): ImportResult {
        var lastError: Throwable? = null
        for (encoding in listOf("UTF-8", "GBK", "Big5")) {
            val extractDir = File(tempDir, "extract-$encoding").apply { mkdirs() }
            try {
                return extractAndInstallZip(context, zipFile, extractDir, Charset.forName(encoding), preferredName)
            } catch (t: Throwable) {
                lastError = t
            } finally {
                extractDir.deleteRecursively()
            }
        }
        throw IllegalArgumentException("无法解析字体集压缩包", lastError)
    }

    private fun extractAndInstallZip(
        context: Context,
        zipFile: File,
        extractDir: File,
        charset: Charset,
        preferredName: String?,
    ): ImportResult {
        var bundleRaw: String? = null
        var fallbackJsonRaw: String? = null
        val extractedFonts = linkedMapOf<String, File>()
        var entryCount = 0
        var totalBytes = 0L

        FileInputStream(zipFile).use { fis ->
            compatibleZipInputStream(fis, charset).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        entryCount++
                        require(entryCount <= MAX_ENTRIES) { "字体集压缩包条目过多" }
                        val normalized = entry.name.replace('\\', '/')
                        require(
                            normalized.isNotEmpty() &&
                                !normalized.startsWith("/") &&
                                normalized.split('/').none { it == ".." }
                        ) { "压缩包包含非法路径：${entry.name}" }
                        val baseName = FileNames.basename(normalized)
                        when {
                            baseName.equals(BUNDLE_FILE_NAME, ignoreCase = true) -> {
                                val bytes = readEntryBounded(zip, MAX_JSON_BYTES)
                                totalBytes += bytes.size
                                require(totalBytes <= MAX_TOTAL_BYTES) { "字体集压缩包解压体积超限" }
                                bundleRaw = bytes.toString(Charsets.UTF_8)
                            }
                            baseName.endsWith(".json", ignoreCase = true) && fallbackJsonRaw == null -> {
                                val bytes = readEntryBounded(zip, MAX_JSON_BYTES)
                                totalBytes += bytes.size
                                require(totalBytes <= MAX_TOTAL_BYTES) { "字体集压缩包解压体积超限" }
                                fallbackJsonRaw = bytes.toString(Charsets.UTF_8)
                            }
                            FontSet.validFileName(baseName) -> {
                                val remaining = MAX_TOTAL_BYTES - totalBytes
                                val limit = minOf(MAX_FONT_ENTRY_BYTES, remaining)
                                require(limit > 0) { "字体集压缩包解压体积超限" }
                                val target = File(extractDir, baseName)
                                val written = copyBounded(zip, target, limit)
                                totalBytes += written
                                require(written > 0) { "字体文件为空：$baseName" }
                                Typeface.createFromFile(target)
                                extractedFonts[baseName] = target
                            }
                        }
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
        }

        val configRaw = bundleRaw ?: fallbackJsonRaw ?: error("压缩包内缺少字体集配置文件")
        val (bundleName, rawConfig) = decodeBundleOrPlainFontSet(configRaw)

        val fontsDir = FontSets.directory(context).also { check(it.isDirectory || it.mkdirs()) { "无法创建字体目录" } }
        var importedCount = 0
        var reusedCount = 0
        val renamedFonts = linkedMapOf<String, String>()

        extractedFonts.forEach { (origName, extracted) ->
            val existing = File(fontsDir, origName)
            when {
                !existing.exists() -> {
                    copyFileAtomic(extracted, existing)
                    importedCount++
                }
                existing.isFile && existing.length() == extracted.length() &&
                    sha256(existing) == sha256(extracted) -> {
                    reusedCount++
                }
                else -> {
                    val uniqueName = allocateUniqueFontFileName(fontsDir, origName)
                    copyFileAtomic(extracted, File(fontsDir, uniqueName))
                    renamedFonts[origName] = uniqueName
                    importedCount++
                }
            }
        }

        val rewrittenConfig = rewriteFontFileReferences(rawConfig, renamedFonts)
        val finalSetName = allocateAvailableSetName(context, preferredName ?: bundleName)
        FontSets.saveFontSetBlocking(context, finalSetName, rewrittenConfig)
        FontSets.invalidateCachesAndRefreshCurrent(context)
        return ImportResult(finalSetName, importedCount, reusedCount, renamedFonts)
    }

    private fun decodeBundleOrPlainFontSet(raw: String): Pair<String, FontSet> {
        val obj = Json.parseToJsonElement(raw).jsonObject
        val type = (obj["type"] as? JsonPrimitive)?.contentOrNull
        if (type in COMPATIBLE_BUNDLE_TYPES && obj["fontset"] is JsonObject) {
            val name = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty().ifEmpty { "导入字体集" }
            val fontSetJson = obj.getValue("fontset").toString()
            return name to FontSet.decode(fontSetJson)
        }
        return "导入字体集" to FontSet.decode(raw)
    }

    private fun rewriteFontFileReferences(config: FontSet, renamed: Map<String, String>): FontSet {
        if (renamed.isEmpty()) return config
        val newFonts = config.fonts.mapValues { (_, list) ->
            list.map { renamed[it] ?: it }.distinct()
        }
        val newFaces = config.faces.map { face ->
            val mapped = face.fileName?.let { renamed[it] ?: it }
            if (mapped != null && mapped != face.fileName) face.copy(fileName = mapped) else face
        }
        return config.copy(fonts = newFonts, faces = newFaces)
    }

    private fun allocateUniqueFontFileName(dir: File, original: String): String {
        val base = original.substringBeforeLast('.')
        val ext = original.substringAfterLast('.')
        var index = 2
        while (true) {
            val candidate = "$base-$index.$ext"
            if (!File(dir, candidate).exists() && FontSet.validFileName(candidate)) return candidate
            index++
        }
    }

    internal fun allocateAvailableSetName(context: Context, rawName: String?): String {
        val sanitized = rawName?.trim()
            ?.let { FileNames.sanitize(it) }
            ?.takeIf {
                it.isNotEmpty() &&
                    !it.equals(FontSets.DEFAULT_SET_NAME, ignoreCase = true) &&
                    it != "默认" &&
                    runCatching { ThemeStoragePaths.requireName(it) }.isSuccess
            }
            ?: "导入字体集"
        if (!FontSets.fontSetExists(context, sanitized)) return sanitized
        var index = 2
        while (true) {
            val candidate = "$sanitized ($index)"
            if (!FontSets.fontSetExists(context, candidate)) return candidate
            index++
        }
    }

    private fun readEntryBounded(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16384)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            total += read
            require(total <= maxBytes) { "字体集配置文件超出大小限制" }
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    private fun copyBounded(input: InputStream, dest: File, maxBytes: Long): Long {
        var total = 0L
        dest.outputStream().use { out ->
            val buf = ByteArray(16384)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                total += read
                require(total <= maxBytes) { "文件体积超出安全上限" }
                out.write(buf, 0, read)
            }
        }
        return total
    }

    private fun copyFileAtomic(source: File, target: File) {
        val tmp = File(target.parentFile, ".${target.name}.tmp")
        try {
            source.inputStream().use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            }
            check(tmp.renameTo(target)) { "写入字体文件失败：${target.name}" }
        } finally {
            tmp.delete()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(16384)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
