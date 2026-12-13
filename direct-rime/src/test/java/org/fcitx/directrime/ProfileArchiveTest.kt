package org.fcitx.directrime

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ProfileArchiveTest {
    private companion object {
        /** Same table as the tool's own backup import: both sides must answer identically. */
        val expectedWrapper = mapOf(
            setOf("default.yaml") to true,
            setOf("rime-user") to true,
            setOf("extra", "default.yaml") to false,
            setOf("one", "two") to false,
            setOf("") to false,
            setOf(".") to false,
            emptySet<String>() to false,
        )
    }

    @Test fun wrapperRuleMatchesTheToolImportTable() {
        expectedWrapper.forEach { (topLevel, wrapped) ->
            assertEquals(topLevel.toString(), wrapped, ProfileArchive.singleTopLevelDirectory(topLevel, false) != null)
            assertNull(
                "$topLevel with a root file",
                ProfileArchive.singleTopLevelDirectory(topLevel, true)
            )
        }
    }

    private fun zip(vararg files: Pair<String, String>): ByteArrayInputStream {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip -> files.forEach { (name, text) ->
            zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray()); zip.closeEntry()
        } }
        return ByteArrayInputStream(output.toByteArray())
    }

    @Test fun interruptedExtractionDoesNotPublishOrLeaveArtifacts() {
        val root = Files.createTempDirectory("rime-import-test").toFile()
        try {
            Thread.currentThread().interrupt()
            try {
                ProfileArchive.extract(zip("default.yaml" to "new"), File(root, "incoming"))
                fail("interrupted extraction must not publish the profile")
            } catch (_: InterruptedException) {
                assertTrue(root.list()!!.isEmpty())
            }
        } finally {
            Thread.interrupted()
            root.deleteRecursively()
        }
    }

    @Test fun directoryDataSharesTheFileBudgetAndIsOnlyDiscarded() {
        val root = Files.createTempDirectory("rime-import-test").toFile()
        try {
            val staging = File(root, "incoming")
            fun archive() = zip("assets/" to "xy", "default.yaml" to "a")
            assertThrows(IllegalArgumentException::class.java) { ProfileArchive.extract(archive(), staging, 2) }
            assertTrue(root.list()!!.isEmpty())
            ProfileArchive.extract(archive(), staging, 3)
            assertTrue(File(staging, "assets").list()!!.isEmpty())
            assertEquals("a", File(staging, "default.yaml").readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun interruptionDuringDirectoryReadStopsBeforeAnotherRead() {
        val bytes = ByteArrayOutputStream()
        val data = "test".toByteArray()
        val directoryDataStart: Int
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry("assets/").apply {
                method = ZipEntry.STORED
                size = data.size.toLong()
                crc = CRC32().apply { update(data) }.value
            })
            directoryDataStart = bytes.size()
            zip.write(data)
        }
        val input = object : ByteArrayInputStream(bytes.toByteArray()) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                check(!Thread.currentThread().isInterrupted) { "Read again after cancellation" }
                if (pos != directoryDataStart) return super.read(buffer, offset, length)
                return super.read(buffer, offset, 1).also { Thread.currentThread().interrupt() }
            }
        }
        val root = Files.createTempDirectory("rime-import-test").toFile()
        try {
            assertThrows(InterruptedException::class.java) { ProfileArchive.extract(input, File(root, "incoming")) }
            assertTrue(root.list()!!.isEmpty())
        } finally {
            Thread.interrupted()
            root.deleteRecursively()
        }
    }
    @Test fun rejectsTraversalAbsolutePathsAndOversizedProfilesWithoutChangingOldData() {
        val root = Files.createTempDirectory("rime-import-test").toFile()
        try {
            val user = File(root, "user").apply { mkdir() }
            File(user, "default.yaml").writeText("original")
            listOf("../escape", "/escape", "dir/../../escape", "dir\\escape").forEach { path ->
                val staging = File(root, "incoming")
                try { ProfileArchive.extract(zip("default.yaml" to "new", path to "bad"), staging); fail(path) }
                catch (_: IllegalArgumentException) { assertFalse(staging.exists()) }
            }
            try { ProfileArchive.extract(zip("default.yaml" to "12345"), File(root, "incoming"), 4); fail() }
            catch (_: IllegalArgumentException) { assertFalse(File(root, "incoming").exists()) }
            assertEquals("original", File(user, "default.yaml").readText())
            assertFalse(File(root, "escape").exists())
            assertEquals(setOf("user"), root.list()!!.toSet())
        } finally { root.deleteRecursively() }
    }
    @Test fun acceptsOneWrapperDirectoryAroundTheProfile() {
        val root = Files.createTempDirectory("rime-import-test").toFile()
        try {
            val staging = File(root, "incoming")
            ProfileArchive.extract(zip("rime-user/default.yaml" to "new", "rime-user/build/test.bin" to "data"), staging)
            ProfileArchive.install(staging, File(root, "user"))
            assertEquals("new", File(root, "user/default.yaml").readText())
            assertEquals("data", File(root, "user/build/test.bin").readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun keepsFlatProfilesEvenWhenTheyContainExtraDirectories() {
        val root = Files.createTempDirectory("rime-import-test").toFile()
        try {
            val staging = File(root, "incoming")
            ProfileArchive.extract(zip("default.yaml" to "new", "extra/readme.txt" to "note"), staging)
            assertEquals("new", File(staging, "default.yaml").readText())
            assertEquals("note", File(staging, "extra/readme.txt").readText())
            assertEquals(setOf("default.yaml", "extra"), staging.list()!!.toSet())
            assertEquals(setOf("incoming"), root.list()!!.toSet())
        } finally { root.deleteRecursively() }
    }

    @Test fun rejectsSiblingTopLevelDirectoriesWithAReadableMessage() {
        val root = Files.createTempDirectory("rime-import-test").toFile()
        try {
            val staging = File(root, "incoming")
            try { ProfileArchive.extract(zip("one/default.yaml" to "x", "two/default.yaml" to "y"), staging); fail() }
            catch (e: IllegalArgumentException) {
                assertTrue(e.message!!.contains("default.yaml"))
                assertFalse(staging.exists())
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun emptySiblingOrRootFilePreventsChoosingAWrapper() {
        val root = Files.createTempDirectory("rime-import-test").toFile()
        try {
            for ((name, contents) in listOf("extra/" to "", "readme.txt" to "note")) {
                val staging = File(root, "incoming")
                try {
                    ProfileArchive.extract(zip("wrapped/default.yaml" to "new", name to contents), staging)
                    fail("mixed archive must not choose the wrapper")
                } catch (_: IllegalArgumentException) {
                    assertTrue(root.list()!!.isEmpty())
                }
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun dotPrefixedWrappedPathsAreNormalizedBeforeChoosingTheRoot() {
        val root = Files.createTempDirectory("rime-import-test").toFile()
        try {
            val staging = File(root, "incoming")
            ProfileArchive.extract(zip("./wrapped/./default.custom.yaml" to "new"), staging)
            assertEquals("new", File(staging, "default.custom.yaml").readText())
            assertEquals(setOf("incoming"), root.list()!!.toSet())
        } finally { root.deleteRecursively() }
    }

    @Test fun payloadNamesCannotCollideWithExtractionScratch() {
        val root = Files.createTempDirectory("rime-import-test").toFile()
        try {
            for ((index, wrapper) in listOf("", "wrapped/").withIndex()) {
                val staging = File(root, "incoming-$index")
                ProfileArchive.extract(zip(wrapper + "default.yaml" to "new",
                    wrapper + "_extract" to "user file"), staging)
                assertEquals("user file", File(staging, "_extract").readText())
                assertEquals(setOf("default.yaml", "_extract"), staging.list()!!.toSet())
            }
            assertEquals(setOf("incoming-0", "incoming-1"), root.list()!!.toSet())
        } finally { root.deleteRecursively() }
    }

    @Test fun failedPayloadPublishCleansBothQuarantinesAndKeepsOldData() {
        val root = Files.createTempDirectory("rime-import-test").toFile()
        try {
            val user = File(root, "user").apply { mkdir() }
            File(user, "default.yaml").writeText("original")
            val staging = object : File(root, "incoming") {
                var blocked = false
                override fun delete(): Boolean {
                    val deleted = super.delete()
                    // Inject a destination collision immediately before the real payload rename.
                    if (deleted && !blocked) {
                        blocked = true
                        writeText("block directory rename")
                    }
                    return deleted
                }
            }
            try {
                ProfileArchive.extract(zip("wrapped/default.yaml" to "new"), staging)
                fail("publishing a directory over a file must fail")
            } catch (e: IllegalStateException) {
                assertEquals("无法整理解压结果", e.message)
            }
            assertTrue(staging.blocked)
            assertEquals(setOf("user"), root.list()!!.toSet())
            assertEquals("original", File(user, "default.yaml").readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun installsCompleteCopyAndRetainsPreviousExperimentProfile() {
        val root = Files.createTempDirectory("rime-import-test").toFile()
        try {
            val user = File(root, "user").apply { mkdir() }
            File(user, "default.yaml").writeText("old")
            val staging = File(root, "incoming")
            ProfileArchive.extract(zip("default.yaml" to "new", "build/test.bin" to "data"), staging)
            ProfileArchive.install(staging, user)
            assertEquals("new", File(user, "default.yaml").readText())
            assertEquals("data", File(user, "build/test.bin").readText())
            assertEquals("old", File(root, "previous/default.yaml").readText())
            ProfileArchive.restorePrevious(user)
            assertEquals("old", File(user, "default.yaml").readText())
            assertEquals("new", File(root, "previous/default.yaml").readText())
        } finally { root.deleteRecursively() }
    }
}
