/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.daemon

import kotlinx.coroutines.*
import org.fcitx.fcitx5.android.core.Action
import org.fcitx.fcitx5.android.core.FcitxEvent
import org.fcitx.fcitx5.android.core.FcitxLifecycleRegistry
import org.fcitx.fcitx5.android.core.FormattedText
import org.fcitx.fcitx5.android.core.FrontendPublicationFrame
import org.fcitx.fcitx5.android.core.FrontendPublicationSnapshotSource
import org.fcitx.fcitx5.android.core.InputEngine
import org.fcitx.fcitx5.android.core.InputEngineApi
import org.fcitx.fcitx5.android.core.InputMethodEntry
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ImmediateConnectionTest {
    @Test(timeout = 5000) fun cachedReadsDoNotWaitBehindAnOccupiedWorker() {
        val worker = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val caller = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + worker)
        try {
            scope.launch { entered.countDown(); release.await() }
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            val value = caller.submit<Boolean> {
                val thread = Thread.currentThread()
                runImmediatelyInContext(scope.coroutineContext) { Thread.currentThread() === thread }
            }
            assertTrue("A cache read must return on its caller while the worker is busy", value.get(1, TimeUnit.SECONDS))
        } finally {
            release.countDown(); scope.cancel(); caller.shutdownNow(); worker.close()
        }
    }

    @Test fun stoppingTheLifecycleStillCancelsImmediateReads() {
        val lifecycle = SupervisorJob().apply { cancel() }
        var entered = false
        try {
            runImmediatelyInContext(lifecycle + Dispatchers.Default) { entered = true }
            fail("Stopped lifecycle must not run an immediate operation")
        } catch (_: CancellationException) {
            assertFalse(entered)
        }
    }

    @Test fun daemonConnectionImmediateReadCapturesOnePublicationFrame() {
        var currentFrame = publicationFrame("first")
        val firstFrame = currentFrame
        var frameReads = 0
        val lifecycle = FcitxLifecycleRegistry()
        val engine = Proxy.newProxyInstance(
            InputEngine::class.java.classLoader,
            arrayOf(InputEngine::class.java, FrontendPublicationSnapshotSource::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "frontendPublicationFrame" -> {
                    frameReads++
                    currentFrame
                }
                "getLifecycle" -> lifecycle
                "getInputMethodEntryCached" -> currentFrame.inputMethodEntry
                "getStatusAreaActionsCached" -> currentFrame.statusAreaActions
                "getClientPreeditCached" -> currentFrame.clientPreedit
                "getInputPanelCached" -> currentFrame.inputPanel
                "getInputSession" -> 42L
                "getAcceptsInput" -> true
                "isReady", "getIsReady" -> true
                else -> error("Unexpected engine read: " + method.name)
            }
        } as InputEngine
        val clients = mutableMapOf<String, FcitxConnection>()
        val connection = DaemonFcitxConnection("immediate", clients, engine, InputEngineApi(engine))
        clients["immediate"] = connection

        val callerThread = Thread.currentThread()
        var receiverThread: Thread? = null
        var receiverWasEngine: Boolean? = null
        val captured = connection.runImmediately {
            receiverThread = Thread.currentThread()
            receiverWasEngine = this is InputEngine
            // A publication may advance after the daemon enters the immediate read. The receiver
            // must still expose the one frame captured at entry rather than tearing cache reads.
            currentFrame = publicationFrame("replacement")
            listOf<Any>(
                inputMethodEntryCached,
                statusAreaActionsCached,
                clientPreeditCached,
                inputPanelCached,
            )
        }

        assertSame(callerThread, receiverThread)
        assertEquals(false, receiverWasEngine)
        assertSame(firstFrame.inputMethodEntry, captured[0])
        assertSame(firstFrame.statusAreaActions, captured[1])
        assertSame(firstFrame.clientPreedit, captured[2])
        assertSame(firstFrame.inputPanel, captured[3])
        assertEquals(1, frameReads)
    }

    private fun publicationFrame(marker: String): FrontendPublicationFrame {
        val text = FormattedText(arrayOf(marker), intArrayOf(0), marker.length)
        return FrontendPublicationFrame(
            InputMethodEntry(marker),
            arrayOf(Action(1, false, false, false, marker, "", marker, marker, null)),
            text,
            FcitxEvent.InputPanelEvent.Data(text, FormattedText.Empty, FormattedText.Empty, emptyArray()),
        )
    }
}
