package org.fcitx.directrime

import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipInputStream

/** Extract only into a new, private staging directory; never follow an archive path outside it. */
internal object ProfileArchive {
    /**
     * Single top-level directory rule shared with the tool's own imports: unwrap only when every
     * member lives under one directory and no file sits at the root. Kept in step with
     * `org.fcitx.fcitx5.android.utils.ZipStream.singleTopLevelDirectory`; this module cannot depend
     * on the app module, so the rule is mirrored here and pinned by tests on both sides.
     */
    internal fun singleTopLevelDirectory(topLevel: Set<String>, hasRootFile: Boolean): String? {
        if (hasRootFile || topLevel.size != 1) return null
        return topLevel.single().takeIf { it.isNotEmpty() && it != "." && it != ".." }
    }

    private fun throwIfInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("解压已取消")
    }

    fun extract(input: InputStream, staging: File, maxBytes: Long = 512L * 1024 * 1024) {
        check(!staging.exists() && staging.mkdirs())
        val scratch = File(staging.parentFile, ".${staging.name}-extract-${UUID.randomUUID()}")
        if (!scratch.mkdir()) {
            staging.delete()
            error("无法创建解压临时目录")
        }
        try {
            val stagingRoot = scratch.canonicalPath + File.separator
            var bytes = 0L
            var entries = 0
            val seen = HashSet<String>()
            val buffer = ByteArray(32 * 1024)
            ZipInputStream(input).use { zip ->
                while (true) {
                    throwIfInterrupted()
                    val entry = zip.nextEntry ?: break
                    require(++entries <= 20_000) { "压缩包文件数量过多" }
                    val path = entry.name
                    require(path.isNotBlank() && !path.startsWith('/') && '\\' !in path &&
                        path.split('/').none { it == ".." || ':' in it }) { "无效压缩包路径" }
                    val target = File(scratch, path)
                    require(target.canonicalPath.startsWith(stagingRoot)) { "压缩包路径越界" }
                    require(seen.add(target.canonicalPath)) { "压缩包含有重复路径" }
                    val output = if (entry.isDirectory) {
                        check(target.mkdirs() || target.isDirectory)
                        null
                    } else {
                        check(target.parentFile!!.mkdirs() || target.parentFile!!.isDirectory)
                        target.outputStream()
                    }
                    // Consume every entry here so closeEntry() cannot silently drain directory data.
                    output.use { sink ->
                        while (true) {
                            throwIfInterrupted()
                            val count = zip.read(buffer)
                            if (count < 0) break
                            bytes += count
                            require(bytes <= maxBytes) { "解压数据超过上限" }
                            sink?.write(buffer, 0, count)
                        }
                    }
                    zip.closeEntry()
                }
            }
            // The payload root is decided only after the complete entry list is known, so entry
            // order never matters. A single wrapper directory (a packer that stores the whole
            // folder) is unwrapped; anything else must already be laid out as the profile root.
            val children = checkNotNull(scratch.listFiles())
            val wrapper = singleTopLevelDirectory(children.mapTo(mutableSetOf()) { it.name }, children.any { it.isFile })
            val root = wrapper?.let { File(scratch, it) } ?: scratch
            require(File(root, "default.yaml").isFile || File(root, "default.custom.yaml").isFile) {
                "压缩包根目录需含 default.yaml 或 default.custom.yaml"
            }
            // Publish the complete payload on the same file system. Keeping scratch beside staging
            // avoids reserved names inside the user's profile and partially promoted child lists.
            check(staging.delete() && root.renameTo(staging)) { "无法整理解压结果" }
            if (scratch.exists()) check(scratch.deleteRecursively()) { "无法清理解压临时目录" }
        } catch (e: Exception) {
            staging.deleteRecursively()
            throw e
        } finally {
            scratch.deleteRecursively()
        }
    }

    fun install(staging: File, user: File) {
        val previous = File(user.parentFile, "previous")
        check(!previous.exists() || previous.deleteRecursively())
        val existed = user.exists()
        if (existed) check(user.renameTo(previous)) { "无法备份实验目录" }
        if (!staging.renameTo(user)) {
            if (existed) check(previous.renameTo(user)) { "恢复实验目录失败，旧数据保留在 previous" }
            error("无法安装实验目录")
        }
        // Retain the previous profile for manual recovery and fair A/B resets.
    }

    fun restorePrevious(user: File) {
        val previous = File(user.parentFile, "previous")
        val swap = File(user.parentFile, "rollback-swap")
        require(previous.isDirectory) { "没有上一份实验数据" }
        check(!swap.exists()) { "发现未完成的恢复，请保留 rollback-swap 并检查目录" }
        val existed = user.exists()
        if (existed) check(user.renameTo(swap))
        if (!previous.renameTo(user)) {
            if (existed) check(swap.renameTo(user))
            error("恢复实验数据失败，上一份仍保留在 previous")
        }
        if (existed) check(swap.renameTo(previous)) { "已恢复旧数据，刚才的数据保留在 rollback-swap" }
    }
}
