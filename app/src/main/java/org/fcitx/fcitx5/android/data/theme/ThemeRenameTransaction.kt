/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.theme

import android.content.SharedPreferences
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.fcitx.fcitx5.android.utils.FileUtil
import timber.log.Timber
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** Runs under the theme file lock. Assets stay at their existing paths throughout the rename. */
internal object ThemeRenameTransaction {
    private const val PENDING = "pending_theme_definition_rename"

    @Serializable
    private data class Entry(val old: String, val new: String, val bytes: Int, val sha256: String)

    @Serializable
    private data class Journal(val id: String, val entries: List<Entry>) {
        fun directory(root: File): File {
            require(UUID.fromString(id).toString() == id && entries.size in 1..2)
            entries.forEach {
                ThemeStoragePaths.requireName(it.old)
                ThemeStoragePaths.requireName(it.new)
                require(it.bytes in 1..ThemeFilesManager.MAX_IMPORT_JSON_BYTES && it.sha256.length == 64)
            }
            return child(root, ".theme-rename-$id")
        }
    }

    private fun child(root: File, name: String): File {
        val file = File(root.canonicalFile, name)
        require(ThemeStoragePaths.within(root, file) == file) { "Unexpected theme storage link" }
        return file
    }

    private fun definition(root: File, name: String) = child(root, "${ThemeStoragePaths.requireName(name)}.json")

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

    private fun rollback(root: File, directory: File, entries: List<Entry>) {
        // Move published targets back to staging first, so rollback can itself be retried.
        entries.forEachIndexed { i, entry ->
            val staged = child(directory, "$i.new")
            val backup = child(directory, "$i.old")
            if (backup.isFile && !staged.exists()) {
                val target = definition(root, entry.new)
                // A different definition restored at this name belongs to its newer writer.
                if (target.isFile && target.length() == entry.bytes.toLong() && digest(target.readBytes()) == entry.sha256) {
                    FileUtil.replaceAtomically(target, staged)
                }
            }
        }
        entries.forEachIndexed { i, entry ->
            val backup = child(directory, "$i.old")
            if (backup.isFile) {
                val original = definition(root, entry.old)
                check(!original.exists()) { "皮肤已被其他写入替换：${entry.old}" }
                FileUtil.replaceAtomically(backup, original)
            }
        }
    }

    private fun discardStaging(directory: File, entries: List<Entry>) {
        for (i in entries.indices) {
            child(directory, "$i.old").delete()
            child(directory, "$i.new").delete()
        }
        child(directory, "plan").delete()
        directory.delete()
    }

    fun recover(root: File, prefs: SharedPreferences) {
        val raw = prefs.getString(PENDING, null) ?: return
        val journal = Json.decodeFromString<Journal>(raw)
        val directory = journal.directory(root)
        if (directory.isDirectory) {
            val plan = child(directory, "plan")
            check(plan.isFile && plan.length() == raw.toByteArray().size.toLong() && plan.readText() == raw) {
                "皮肤改名恢复记录与暂存目录不符"
            }
            rollback(root, directory, journal.entries)
        }
        check(prefs.edit().remove(PENDING).commit()) { "无法完成皮肤改名恢复" }
        if (directory.isDirectory) discardStaging(directory, journal.entries)
    }

    fun apply(
        root: File, prefs: SharedPreferences, selectionKeys: List<String>,
        names: Map<String, String>, encode: (String) -> String,
    ) {
        if (names.isEmpty()) return
        val originals = names.keys.map { definition(root, it) }
        val targets = names.values.map { definition(root, it) }
        require(originals.distinct().size == names.size && targets.distinct().size == names.size)
        originals.forEachIndexed { i, file ->
            check(file.isFile) { "皮肤已变更：${file.nameWithoutExtension}" }
            require(!targets[i].exists() || targets[i] == file) { "已存在同名皮肤：${targets[i].nameWithoutExtension}" }
        }
        val definitions = names.keys.associateWith { encode(it).toByteArray() }
        val entries = names.map { (old, new) ->
            val bytes = definitions.getValue(old)
            require(bytes.size in 1..ThemeFilesManager.MAX_IMPORT_JSON_BYTES) { "皮肤定义过大" }
            Entry(old, new, bytes.size, digest(bytes))
        }
        val journal = Journal(UUID.randomUUID().toString(), entries)
        val directory = journal.directory(root)
        check(directory.mkdir()) { "无法暂存皮肤改名" }
        var journaled = false
        try {
            entries.forEachIndexed { i, entry ->
                FileUtil.writeAtomically(child(directory, "$i.new")) { it.write(definitions.getValue(entry.old)) }
            }
            val raw = Json.encodeToString(journal)
            FileUtil.writeAtomically(child(directory, "plan"), raw)
            check(prefs.edit().putString(PENDING, raw).commit()) { "无法保存皮肤改名恢复记录" }
            journaled = true
            originals.forEachIndexed { i, file -> FileUtil.replaceAtomically(file, child(directory, "$i.old")) }
            targets.forEachIndexed { i, file ->
                check(!file.exists()) { "已存在同名皮肤：${file.nameWithoutExtension}" }
                FileUtil.replaceAtomically(child(directory, "$i.new"), file)
            }

            // The selection names and removal of the recovery record are one preferences commit.
            val editor = prefs.edit().remove(PENDING)
            val previous = mutableMapOf<String, String>()
            for (key in selectionKeys) {
                val old = prefs.getString(key, null) ?: continue
                val new = names[old] ?: continue
                previous[key] = old
                editor.putString(key, new)
            }
            if (!editor.commit()) {
                val undo = prefs.edit().putString(PENDING, raw)
                previous.forEach { (key, old) -> undo.putString(key, old) }
                undo.commit()
                error("无法保存改名后的皮肤选择")
            }
            journaled = false
        } catch (failure: Throwable) {
            if (journaled) {
                try {
                    rollback(root, directory, entries)
                    check(prefs.edit().remove(PENDING).commit())
                    journaled = false
                } catch (undo: Throwable) { failure.addSuppressed(undo) }
            }
            throw failure
        } finally {
            if (!journaled) runCatching { discardStaging(directory, entries) }
                .onFailure { Timber.w(it, "Unable to clean up theme rename staging") }
        }
    }
}
