/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data

import org.fcitx.directrime.ProfileArchive
import java.io.File

/**
 * Filesystem half of a profile import.
 *
 * Registration and engine restart stay with the Direct Rime owner. The owner marks the
 * transaction registered immediately after publishing the new profile in its directory config;
 * failures before that point remove the otherwise unreachable imported directory.
 */
internal class RimeProfileImportTransaction private constructor(
    private val archive: File,
    private val staging: File,
    val target: File,
    val name: String,
) {
    private var staged = false
    private var installed = false
    private var registered = false

    /** Extract only into private staging; the live profile namespace is not touched. */
    fun stage(): File {
        check(!staged && !installed) { "方案已经暂存或安装" }
        try {
            archive.inputStream().use { ProfileArchive.extract(it, staging) }
            staged = true
            return staging
        } catch (error: Exception) {
            staging.deleteRecursively()
            throw error
        }
    }

    /** Publish a completed staging directory atomically within the parent directory. */
    fun publishStaged(): File {
        check(staged && !installed) { "方案尚未暂存" }
        check(staging.renameTo(target)) { "无法安装方案文件" }
        staged = false
        installed = true
        return target
    }

    fun install(): File {
        stage()
        return try {
            publishStaged()
        } catch (error: Exception) {
            staging.deleteRecursively()
            staged = false
            throw error
        }
    }

    fun markRegistered() {
        check(installed) { "方案尚未安装" }
        registered = true
    }

    fun recoverAfterFailure() {
        staging.deleteRecursively()
        staged = false
        if (installed && !registered) target.deleteRecursively()
    }

    companion object {
        fun prepare(
            archivePath: String,
            archiveDirectory: File,
            parentDirectory: File,
            registeredNames: Set<String>,
            timestamp: Long = System.currentTimeMillis(),
        ): RimeProfileImportTransaction {
            val archive = File(archivePath).canonicalFile
            require(archive.parentFile == archiveDirectory.canonicalFile) { "无效导入路径" }
            val parent = parentDirectory.canonicalFile
            require(parent.isDirectory && parent.canRead() && parent.canWrite()) { "无法写入所选目录" }

            var suffix = timestamp
            var name = "import-$suffix"
            while (name in registeredNames || File(parent, name).exists() ||
                File(parent, ".$name.importing").exists()) {
                name = "import-${++suffix}"
            }
            return RimeProfileImportTransaction(
                archive,
                File(parent, ".$name.importing"),
                File(parent, name),
                name,
            )
        }
    }
}
