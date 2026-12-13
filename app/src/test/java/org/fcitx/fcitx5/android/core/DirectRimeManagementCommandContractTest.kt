/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.daemon.FcitxDaemon
import org.fcitx.fcitx5.android.core.engine.PluginRimeEngineAuthorization
import org.fcitx.fcitx5.android.core.engine.RimeEngineKind
import org.fcitx.fcitx5.android.core.engine.RimeEngineRepository
import org.fcitx.fcitx5.android.core.engine.RimeEngineRuntimeInfo
import org.fcitx.fcitx5.android.core.engine.RimeEngineSelection
import org.fcitx.fcitx5.android.core.engine.RimeEngineStaticInfo
import org.fcitx.fcitx5.android.core.engine.RimeEngineStore
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Exercise the existing dispatcher, maintenance and repository guards with no native engine. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FcitxApplication::class,
    shadows = [EditorApplicationShadow::class, NativeTestShadow::class])
class DirectRimeManagementCommandContractTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var backend: DirectRimeBackend
    private lateinit var owner: ExecutorCoroutineDispatcher
    private lateinit var repository: RimeEngineRepository
    private var previousRepository: RimeEngineRepository? = null
    private var previousDirectBoot = false

    @Before fun prepare() {
        previousDirectBoot = FcitxApplication.getInstance().isDirectBootMode
        previousRepository = ReflectionHelpers.getField(RimeEngineStore, "instance")
        repository = RimeEngineRepository(temporary.newFolder("engines"))
        ReflectionHelpers.setField(RimeEngineStore, "instance", repository)
        NativeTestShadow.delegate = object : NativeTestDelegate {}
    }

    private fun createBackend(directBoot: Boolean = false): DirectRimeConfig {
        ReflectionHelpers.setField(FcitxApplication.getInstance(), "isDirectBootMode", directBoot)
        backend = DirectRimeBackend(RuntimeEnvironment.getApplication())
        owner = ReflectionHelpers.getField(backend, "owner")
        return ReflectionHelpers.getField(backend, "config")
    }

    private fun userDataGuard(blocked: Boolean) {
        FcitxDaemon::class.java.getDeclaredField("userDataIoInProgress").apply {
            isAccessible = true
            setBoolean(FcitxDaemon, blocked)
        }
    }

    private fun shutdownGuard(blocked: Boolean) {
        FcitxDaemon::class.java.getDeclaredField("shutdownRequested").apply {
            isAccessible = true
            setBoolean(FcitxDaemon, blocked)
        }
    }

    private fun zip(file: File, vararg entries: Pair<String, String>) {
        ZipOutputStream(file.outputStream()).use { zip ->
            entries.forEach { (name, contents) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(contents.toByteArray())
                zip.closeEntry()
            }
        }
    }

    private fun prepareImportArchive(): File {
        val backendContext = ReflectionHelpers.getField<android.content.Context>(backend, "context")
        val directory = File(backendContext.cacheDir, "rime-import")
        directory.deleteRecursively()
        check(directory.mkdirs() || directory.isDirectory)
        return File(directory, "profile.zip").also {
            zip(it, "default.yaml" to "schema_list: []\n", "custom.dict.yaml" to "entries")
        }
    }

    private fun importConfig(archive: File, destination: File) = RawConfig(arrayOf(
        RawConfig("Archive", archive.absolutePath), RawConfig("Destination", destination.absolutePath),
    ))

    private fun importArtifacts(parent: File) = parent.listFiles().orEmpty().filter {
        it.name.startsWith("import-") || it.name.startsWith(".import-")
    }

    @After fun close() {
        if (::backend.isInitialized) {
            backend.lifeCycleScope.cancel()
            ReflectionHelpers.getField<CoroutineScope>(backend, "engineScope").cancel()
            val events = ReflectionHelpers.getField<InputEventQueue>(backend, "events")
            ReflectionHelpers.getField<Channel<Unit>>(events, "available").cancel()
            runCatching {
                val backendContext = ReflectionHelpers.getField<android.content.Context>(backend, "context")
                File(backendContext.cacheDir, "rime-import").deleteRecursively()
            }
            owner.close()
        }
        userDataGuard(false)
        shutdownGuard(false)
        ReflectionHelpers.setField(RimeEngineStore, "instance", previousRepository)
        ReflectionHelpers.setField(FcitxApplication.getInstance(), "isDirectBootMode", previousDirectBoot)
    }

    @Test fun anUnknownPathDoesNotEnterMaintenanceOrChangePublicationAndInputGeneration() = runBlocking {
        val config = createBackend().apply { error = "previous error" }
        val context = backend.candidateActionContext
        val client = backend.clientPreeditCached
        val panel = backend.inputPanelCached
        val ime = backend.inputMethodEntryCached
        val actions = backend.statusAreaActionsCached

        backend.setAddonSubConfig("rime", "unknown-management-path", RawConfig())

        assertEquals(context, backend.candidateActionContext)
        assertFalse(ReflectionHelpers.getField<Boolean>(backend, "maintenance"))
        assertSame(client, backend.clientPreeditCached)
        assertSame(panel, backend.inputPanelCached)
        assertSame(ime, backend.inputMethodEntryCached)
        assertSame(actions, backend.statusAreaActionsCached)
        assertEquals("previous error", config.error)
    }

    @Test fun anUnknownProfileActionStillUsesTheMutationLeaseAndRecordsItsError() = runBlocking {
        val config = createBackend().apply { error = "previous error" }
        val generation = backend.inputSession

        val failure = runCatching {
            backend.setAddonSubConfig("rime", "profile-manager", RawConfig(arrayOf(
                RawConfig("Name", "rime"), RawConfig("Action", "unknown"),
            )))
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertEquals("无效目录操作", failure?.message)
        assertEquals("无效目录操作", config.error)
        assertTrue(backend.inputSession > generation)
        assertFalse(ReflectionHelpers.getField<Boolean>(backend, "maintenance"))
        repository.requireProfileMutationIdle()
    }

    @Test fun aBusyProfileLeaseTakesPriorityOverAnUnknownProfileAction() = runBlocking {
        val config = createBackend()
        repository.profileMutationLease().use {
            val failure = runCatching {
                backend.setAddonSubConfig("rime", "profile-manager", RawConfig())
            }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertEquals("引擎或工作目录正在切换，请稍后重试", failure?.message)
            assertEquals(failure?.message, config.error)
        }
        repository.requireProfileMutationIdle()
    }

    @Test fun directBootGuardsTakePriorityOverMissingOrUnknownManagementFields() = runBlocking {
        ReflectionHelpers.setField(RimeEngineStore, "instance", null)
        val config = createBackend(directBoot = true).apply { error = "previous error" }
        assertNull(ReflectionHelpers.getField<RimeEngineRepository?>(RimeEngineStore, "instance"))
        val messages = mapOf(
            "profile-manager" to "首次解锁前不能管理 Rime 工作目录",
            "import-profile" to "首次解锁前不能导入 Rime 工作目录",
        )
        for ((path, message) in messages) {
            val failure = runCatching { backend.setAddonSubConfig("rime", path, RawConfig()) }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertEquals(message, failure?.message)
            assertEquals("previous error", config.error)
            assertFalse(ReflectionHelpers.getField<Boolean>(backend, "maintenance"))
            assertNull(ReflectionHelpers.getField<RimeEngineRepository?>(RimeEngineStore, "instance"))
        }
    }

    @Test fun importChecksTheBusyMutationGuardBeforeReportingAMissingArchive() = runBlocking {
        createBackend()
        repository.profileMutationLease().use {
            val failure = runCatching {
                backend.setAddonSubConfig("rime", "import-profile", RawConfig())
            }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertEquals("引擎或工作目录正在切换，请稍后重试", failure?.message)
        }
    }

    @Test fun importChecksTheActiveEngineBeforeReportingAMissingArchive() = runBlocking {
        createBackend()
        val selection = RimeEngineSelection(RimeEngineKind.PLUGIN, "org.example.engine")
        repository.authorizePlugin(PluginRimeEngineAuthorization(
            packageName = selection.id, displayName = "Example", providerId = "example",
            certificateSha256 = "11".repeat(32), payloadSha256 = "22".repeat(32), soname = "librime.so",
            staticInfo = RimeEngineStaticInfo("22".repeat(32), 1, "arm64-v8a", 64, "librime.so",
                null, "rime_get_api", listOf("libc.so"), 16384, "librime.so"),
            runtimeInfo = RimeEngineRuntimeInfo("1.0", 1024, emptyList()), profile = "rime", authorizedAt = 1,
        ))
        repository.select(selection, "rime")
        repository.beginActivation()
        repository.activationSucceeded(selection)

        val failure = runCatching {
            backend.setAddonSubConfig("rime", "import-profile", RawConfig())
        }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
        assertEquals("外部引擎正在使用；请在“Rime 引擎变体”页面更改它绑定的工作目录", failure?.message)
    }

    @Test fun importPublishesAStagedArchiveAndRestartsNativeAgainstTheImportedProfile() = runBlocking {
        val config = createBackend()
        config.load()
        ReflectionHelpers.setField(backend, "started", true)
        val nativeCalls = CopyOnWriteArrayList<String>()
        NativeTestShadow.delegate = object : NativeTestDelegate {
            override fun stop() { nativeCalls += "stop" }
            override fun start(shared: String, user: String, version: String, fullCheck: Boolean, minLogLevel: Int) {
                nativeCalls += "start:" + File(user).name + ":" + fullCheck
            }
            override fun schemaEntries() = emptyArray<String>()
        }
        val archive = prepareImportArchive()
        val destination = temporary.newFolder("import-parent")

        backend.setAddonSubConfig("rime", "import-profile", importConfig(archive, destination))

        val imported = importArtifacts(destination).single()
        assertEquals(imported.name, config.current)
        assertEquals(imported.canonicalFile, config.user.canonicalFile)
        assertEquals("schema_list: []\n", File(imported, "default.yaml").readText())
        assertEquals("entries", File(imported, "custom.dict.yaml").readText())
        assertEquals(listOf("stop", "start:" + imported.name + ":true"), nativeCalls.toList())
        assertFalse(ReflectionHelpers.getField<Boolean>(backend, "maintenance"))
        repository.requireProfileMutationIdle()
    }

    @Test fun importRevalidatesStartedBeforeCommitAndCleansTheStagedArchive() = runBlocking {
        val config = createBackend()
        config.load()
        val archive = prepareImportArchive()
        val destination = temporary.newFolder("import-parent")
        val generation = backend.inputSession

        val failure = runCatching {
            backend.setAddonSubConfig("rime", "import-profile", importConfig(archive, destination))
        }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
        assertEquals("输入引擎已停止，导入已取消", failure?.message)
        assertEquals("rime", config.current)
        assertTrue(backend.inputSession > generation)
        assertTrue(importArtifacts(destination).isEmpty())
        assertFalse(ReflectionHelpers.getField<Boolean>(backend, "maintenance"))
    }

    @Test fun importControlPlaneLeaseRejectsUserDataIoBeforeTouchingTheDestination() = runBlocking {
        createBackend().load()
        val archive = prepareImportArchive()
        val destination = temporary.newFolder("import-parent")
        val generation = backend.inputSession
        userDataGuard(true)

        val failure = runCatching {
            backend.setAddonSubConfig("rime", "import-profile", importConfig(archive, destination))
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertEquals("用户数据正在备份或恢复，请完成后重试", failure?.message)
        assertEquals(generation, backend.inputSession)
        assertTrue(importArtifacts(destination).isEmpty())
        assertFalse(ReflectionHelpers.getField<Boolean>(backend, "maintenance"))
    }

    @Test fun importControlPlaneLeaseRejectsShutdownBeforeTouchingTheDestination() = runBlocking {
        createBackend().load()
        val archive = prepareImportArchive()
        val destination = temporary.newFolder("import-parent")
        val generation = backend.inputSession
        shutdownGuard(true)

        val failure = runCatching {
            backend.setAddonSubConfig("rime", "import-profile", importConfig(archive, destination))
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertEquals("The input engine is shutting down.", failure?.message)
        assertEquals(generation, backend.inputSession)
        assertTrue(importArtifacts(destination).isEmpty())
        assertFalse(ReflectionHelpers.getField<Boolean>(backend, "maintenance"))
    }

    @Test fun daemonShutdownGuardRejectsLateControlPlaneRevalidation() {
        shutdownGuard(true)

        val failure = runCatching { FcitxDaemon.requireNotShuttingDown() }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertEquals("The input engine is shutting down.", failure?.message)
    }

    @Test fun setImConfigWritesTheSharedOptionWhenUserDataIsAvailable() = runBlocking {
        val config = createBackend()
        val options = File(config.root, "config/conf/rime.conf")
        options.delete()
        config.load()

        backend.setImConfig("rime", RawConfig(arrayOf(RawConfig("PreeditMode", "CommitPreview"))))

        assertEquals("CommitPreview", config.preeditMode)
        assertTrue(options.isFile)
        assertTrue(options.readText().contains("CommitPreview"))
    }

    @Test fun setImConfigRejectsWritesWhileUserDataIoIsInProgress() = runBlocking {
        val config = createBackend()
        val options = File(config.root, "config/conf/rime.conf")
        options.delete()
        config.load()
        userDataGuard(true)

        val failure = runCatching {
            backend.setImConfig("rime", RawConfig(arrayOf(RawConfig("PreeditMode", "CommitPreview"))))
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertEquals("用户数据正在备份或恢复，请完成后重试", failure?.message)
        assertEquals("No", config.preeditMode)
        assertFalse(options.exists())
    }

    @Test fun importReportsTheMissingArchiveAfterTheExistingGuardsPass() = runBlocking {
        createBackend()

        val failure = runCatching {
            backend.setAddonSubConfig("rime", "import-profile", RawConfig())
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertEquals("请选择方案 ZIP", failure?.message)
        assertFalse(ReflectionHelpers.getField<Boolean>(backend, "maintenance"))
    }
}
