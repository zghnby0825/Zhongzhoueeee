/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data

import android.os.Environment
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.File
import java.util.Locale

/**
 * The probe that runs before sync and before a user-data export.
 *
 * Both paths call librime's "back up config files" task, which copies every top-level
 * `.yaml`/`.txt` file of the user directory into `<sync_dir>/<installation_id>/`. When
 * that copy fails librime logs the destination path only, never the errno, so a failing
 * device produced nothing actionable. Reproducing the same copy here surfaces the errno
 * name from the Java exception, and the directory state that decides it.
 */
object RimeSyncDiagnostics {
    private const val TAG = "ZhongzhoueDiag"
    private const val INSTALLATION_INFO = "installation.yaml"
    private val SYNCED_CONFIG_SUFFIXES = listOf(".yaml", ".txt")
    private val BACKUP_CONFIG_FILES_ENABLED =
        Regex("""(?m)^([ \t]*backup_config_files:[ \t]*)true[ \t]*$""")
    private val INSTALLATION_ID =
        Regex("""(?m)^[ \t]*installation_id:[ \t]*["']?([0-9a-fA-F-]{8,})["']?[ \t]*$""")

    fun log(userDataDir: File, syncDir: File?) {
        val lines = try {
            describe(userDataDir, syncDir)
        } catch (t: Throwable) {
            listOf("probe crashed: ${t.javaClass.simpleName}: ${t.message}")
        }
        lines.forEach { Log.e(TAG, it) }
    }

    private fun describe(userDataDir: File, syncDir: File?): List<String> = buildList {
        add("external ${Environment.getExternalStorageState()} userData ${dir(userDataDir)}")
        if (syncDir == null) {
            add("syncDir <engine unavailable>")
            return@buildList
        }
        add("syncDir ${dir(syncDir)}")
        val entries = syncDir.list()
        add("syncDirEntries ${entries?.size ?: -1} " + (entries?.take(8)?.joinToString { name ->
            val child = File(syncDir, name)
            "$name:${if (child.isDirectory) "dir" else if (child.isFile) "file" else "other"}"
        }.orEmpty()))
        val sources = userDataDir.listFiles()
            ?.filter { it.isFile && (it.name.endsWith(".yaml") || it.name.endsWith(".txt")) }
            .orEmpty()
        add("sources ${sources.size}")
        sources.take(3).forEach { src ->
            val dest = File(syncDir, src.name)
            add("source ${src.name} size=${src.length()} readable=${src.canRead()} " +
                    "dest=${if (dest.exists()) (if (dest.isDirectory) "dir" else "file ${dest.length()}") else "absent"}")
        }
        val probeDir = File(syncDir, "zzdiag-probe")
        add("probe mkdir=${probeDir.mkdirs() || probeDir.isDirectory} writable=${probeDir.canWrite()}")
        try {
            sources.take(3).forEach { src ->
                val copy = File(syncDir, src.name)
                runCatching { src.copyTo(copy, overwrite = true) }
                    .onFailure { add("copy ${src.name} failed ${it.javaClass.simpleName}: ${it.message}") }
                    .onSuccess { add("copy ${src.name} ok ${copy.length()}") }
            }
            if (sources.isEmpty()) {
                val scratch = File(syncDir, "zzdiag-scratch.txt")
                runCatching { scratch.writeText("probe") }
                    .onFailure { add("write scratch failed ${it.javaClass.simpleName}: ${it.message}") }
                    .onSuccess { add("write scratch ok ${scratch.length()}") }
                scratch.delete()
            }
        } finally {
            probeDir.deleteRecursively()
        }
    }

    /**
     * Turns off librime's config-file copy when this device cannot copy into the sync directory.
     *
     * Some Android 12+ FUSE mounts reject `sendfile(2)` with EINVAL. libc++'s `copy_file` uses
     * that call unconditionally, so librime fails to back up every top-level `.yaml`/`.txt`
     * file, leaves a zero-length copy behind, and reports the whole sync as failed even though
     * user dictionaries were written. [installation.yaml] carries the documented
     * `backup_config_files` switch; disabling it keeps user dictionaries syncing.
     *
     * Returns true only when the switch was changed, so callers can retry once.
     */
    fun repairConfigBackup(syncDir: File?): Boolean {
        val directory = syncDir ?: return false
        val userDataDir = directory.parentFile ?: return false
        val info = File(userDataDir, INSTALLATION_INFO)
        val text = runCatching { info.readText() }.getOrNull() ?: return false
        if (!BACKUP_CONFIG_FILES_ENABLED.containsMatchIn(text)) return false
        val installationId = INSTALLATION_ID.find(text)?.groupValues?.get(1) ?: return false
        val backupDir = File(directory, installationId)
        val brokenCopies = userDataDir.listFiles()
            ?.filter { it.isFile && it.length() > 0 && SYNCED_CONFIG_SUFFIXES.any { suffix -> it.name.endsWith(suffix, ignoreCase = true) } }
            ?.map { File(backupDir, it.name) }
            ?.filter { it.isFile && it.length() == 0L }
            .orEmpty()
        if (brokenCopies.isEmpty()) return false
        val updated = text.replace(BACKUP_CONFIG_FILES_ENABLED) { match ->
            match.groupValues[1] + "false"
        }
        val temporary = File(info.parentFile, "${info.name}.tmp")
        if (!runCatching { temporary.writeText(updated) }.isSuccess) return false
        if (!temporary.renameTo(info)) {
            temporary.delete()
            return false
        }
        val removed = brokenCopies.count { it.delete() }
        Log.i(
            TAG,
            "disabled config-file backup after ${brokenCopies.size} empty copies " +
                    "(removed $removed) in ${backupDir.path}"
        )
        return true
    }

    private fun dir(path: File): String {
        val st = runCatching { Os.stat(path.path) }.getOrNull()
        val mode = st?.st_mode?.let { Integer.toOctalString(it) } ?: "?"
        val uid = st?.st_uid ?: -1
        val free = runCatching {
            val vfs = Os.statvfs(path.path)
            vfs.f_bavail * vfs.f_frsize
        }.getOrNull()
        return buildString {
            append(path.path)
            append(" exists=").append(path.exists())
            append(" isDir=").append(path.isDirectory)
            append(" r=").append(path.canRead()).append(" w=").append(path.canWrite())
            append(" mode=").append(mode).append(" uid=").append(uid)
            append(" freeMB=").append(free?.let { String.format(Locale.US, "%.1f", it / 1048576.0) } ?: "?")
            if (st != null) {
                append(" type=").append(Integer.toOctalString(st.st_mode and OsConstants.S_IFMT))
            }
        }
    }
}
