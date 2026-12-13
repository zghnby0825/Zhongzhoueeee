/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.daemon

import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.core.InputEngine
import org.fcitx.fcitx5.android.core.InputEngineApi
import org.fcitx.fcitx5.android.core.CapabilityFlags
import org.fcitx.fcitx5.android.core.InputKeyGate
import org.fcitx.fcitx5.android.core.DirectRimeBackend
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.FcitxAPI
import org.fcitx.fcitx5.android.core.FcitxImmediateState
import org.fcitx.fcitx5.android.core.FcitxLifecycle
import org.fcitx.fcitx5.android.core.lifeCycleScope
import org.fcitx.fcitx5.android.core.whenReady
import org.fcitx.fcitx5.android.daemon.FcitxDaemon.connect
import org.fcitx.fcitx5.android.daemon.FcitxDaemon.disconnect
import org.fcitx.fcitx5.android.utils.appContext
import org.fcitx.fcitx5.android.utils.notificationManager
import timber.log.Timber
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Thrown when an operation is attempted on a connection that has already been disconnected.
 *
 * An ordinary exception on purpose: this used to be a `CancellationException`, which coroutine
 * machinery treats as normal cancellation and swallows, so callers never saw the failure
 * (see C31).
 */
class FcitxDisconnectedException(connectionName: String) :
    IllegalStateException("$connectionName is disconnected")

/**
 * Connection implementation shared by the daemon object. Keeping this internal rather than
 * anonymous lets JVM tests exercise the exact immediate-read wiring without a native engine.
 */
internal class DaemonFcitxConnection(
    private val name: String,
    private val clients: Map<String, FcitxConnection>,
    private val engine: InputEngine,
    private val fcitxImpl: InputEngineApi,
) : FcitxConnection {

    /**
     * Throws [FcitxDisconnectedException] rather than CancellationException.
     *
     * In coroutine semantics a CancellationException means normal cancellation, so structured
     * concurrency swallowed it: callers could not tell a real failure from a cancellation and
     * no catch/onFailure branch ever ran (see C31).
     */
    private inline fun <T> ensureConnected(block: () -> T): T =
        if (name in clients)
            block()
        else throw FcitxDisconnectedException(name)

    override fun <T> runImmediately(block: FcitxImmediateState.() -> T): T {
        return try {
            ensureConnected {
                // runImmediately exposes only thread-safe published state and runs on the caller.
                // The helper only retains lifecycle cancellation; suspending owner operations
                // remain on runOnReady/runIfReady.
                runImmediatelyInContext(engine.lifeCycleScope.coroutineContext) {
                    block(fcitxImpl.immediateSnapshot())
                }
            }
        } catch (e: FcitxDisconnectedException) {
            Timber.d("Connection $name disconnected, cancelling operation")
            throw e
        }
    }

    override suspend fun <T> runOnReady(block: suspend FcitxAPI.() -> T): T {
        return try {
            ensureConnected {
                engine.lifecycle.whenReady { block(fcitxImpl) }
            }
        } catch (e: FcitxDisconnectedException) {
            Timber.d("Connection $name disconnected while waiting for ready")
            throw e
        }
    }

    override fun runIfReady(block: suspend FcitxAPI.() -> Unit) {
        try {
            ensureConnected {
                if (engine.isReady)
                    engine.lifeCycleScope.launch {
                        block(fcitxImpl)
                    }
            }
        } catch (e: FcitxDisconnectedException) {
            // runIfReady is best-effort by contract, so this stays swallowed — but now it
            // only swallows this one specific condition.
            Timber.d("Connection $name disconnected, skipping operation")
        }
    }

    override val lifecycleScope: CoroutineScope
        get() = engine.lifecycle.lifecycleScope

    override val interactiveDispatcher
        get() = engine.interactiveDispatcher
}

/**
 * Own the Direct Rime backend and share its lifecycle through named connections.
 * Clients access the retained frontend API through [FcitxConnection]; they must
 * disconnect when destroyed and must not retain the underlying [FcitxAPI].
 *
 * Functions are thread-safe in this class.
 */
object FcitxDaemon {

    private val engineDelegate = lazy<InputEngine> { DirectRimeBackend(appContext) }
    private val engine: InputEngine by engineDelegate

    // don't leak fcitx instance
    private val fcitxImpl by lazy { InputEngineApi(engine) }

    val currentInputSession get() = engine.inputSession
    fun prepareInputSession(generation: Long, program: String, flags: CapabilityFlags, needsRime: Boolean) =
        engine.prepareInputSession(generation, program, flags, needsRime)
    fun requireInputSession(): Boolean = engine.requireInputSession(engine.inputSession)
    fun setKeyboardWindowVisible(visible: Boolean) = engine.setKeyboardWindowVisible(visible)
    fun onKeyboardTouchStarted() = engine.onKeyboardTouchStarted()
    fun captureInputKey() = engine.captureInputKey()
    fun canDeliverInputKey(ticket: InputKeyGate.Ticket) = engine.canDeliverInputKey(ticket)
    fun releaseInputKey(ticket: InputKeyGate.Ticket) = engine.releaseInputKey(ticket)

    fun invalidateInputSession(): Long = engine.invalidateInputSession()

    fun isCurrentInputSession(generation: Long): Boolean = generation == 0L || generation == engine.inputSession

    private fun mkConnection(name: String) = DaemonFcitxConnection(name, clients, engine, fcitxImpl)

    private val lock = ReentrantLock()
    private val controlPlaneIdle = lock.newCondition()

    private val clients = mutableMapOf<String, FcitxConnection>()
    private var controlPlaneLeases = 0
    private var userDataIoInProgress = false
    private var shutdownRequested = false

    /** Call only while holding [lock]. */
    private fun engineMayRun() = !userDataIoInProgress && !shutdownRequested

    /** Check on the engine owner before updating resources; backup waits for that owner to stop. */
    internal fun requireUserDataAvailable() = lock.withLock {
        check(!userDataIoInProgress) { "用户数据正在备份或恢复，请完成后重试" }
    }

    /** Revalidation point for owner-critical management commits during daemon shutdown. */
    internal fun requireNotShuttingDown() = lock.withLock {
        check(!shutdownRequested) { "The input engine is shutting down." }
    }

    /**
     * Excludes backup/restore while a management control plane prepares or publishes files.
     * The lease is process-local and non-reentrant; callers must not expose it to input code.
     */
    internal fun controlPlaneLease(): AutoCloseable {
        lock.withLock {
            check(!userDataIoInProgress) { "用户数据正在备份或恢复，请完成后重试" }
            check(!shutdownRequested) { "The input engine is shutting down." }
            controlPlaneLeases++
        }
        var released = false
        return AutoCloseable {
            lock.withLock {
                if (!released) {
                    released = true
                    controlPlaneLeases--
                    if (controlPlaneLeases == 0) controlPlaneIdle.signal()
                }
            }
        }
    }

    /**
     * Create a connection
     */
    fun connect(name: String): FcitxConnection = lock.withLock {
        if (name in clients)
            return@withLock clients.getValue(name)
        if (engineMayRun()) {
            Timber.d("FcitxDaemon start fcitx")
            engine.start()
        }
        val new = mkConnection(name)
        clients[name] = new
        return@withLock new
    }

    /**
     * Dispose the connection
     */
    fun disconnect(name: String): Unit = lock.withLock {
        if (name !in clients)
            return
        clients -= name
        if (clients.isEmpty() && engineMayRun()) {
            Timber.d("FcitxDaemon stop fcitx")
            engine.requestStop()
        }
    }

    /**
     * Restart fcitx instance while keep the clients connected
     */
    fun restartFcitx() = lock.withLock {
        if (!engineMayRun()) {
            Timber.d("Skip restarting fcitx while user data is unavailable or the process is shutting down")
            return@withLock
        }
        val id = RESTART_ID++
        NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_baseline_sync_24)
            .setContentTitle(appContext.getString(R.string.direct_rime_engine_service))
            .setContentText(appContext.getString(R.string.direct_rime_engine_restarting))
            .setOngoing(true)
            .setProgress(100, 0, true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build().let { appContext.notificationManager.notify(id, it) }
        engine.requestStop()
        engine.start()
        FcitxApplication.getInstance().coroutineScope.launch {
            // cancel notification on ready
            engine.lifecycle.whenReady {
                appContext.notificationManager.cancel(id)
            }
        }
    }

    /**
     * Stop fcitx instance regardless of connected clients.
     * Should only be used before importing user configuration files,
     * then the App must be restarted as soon as possible.
     *
     * This method blocks until fully stopped.
     */
    fun stopFcitx() {
        engine.stop()
    }

    /**
     * Permanently stop the engine before this process is terminated.
     *
     * Unlike [FcitxAPI.save], this only finalizes the live engine and does not
     * start Rime's user-data synchronization or create a restore scratch DB.
     * Once requested, late clients and restore callbacks cannot restart it.
     *
     * Wait for an initialized engine's pending asynchronous stop: the final
     * client may have disconnected just before the shutdown broadcast without
     * native cleanup having completed yet. Do not initialize an unused engine.
     */
    fun shutdownFcitx() {
        val initializedEngine = lock.withLock {
            shutdownRequested = true
            if (engineDelegate.isInitialized()) engineDelegate.value else null
        }
        initializedEngine?.stop()
    }

    /**
     * Start fcitx instance.
     * Should only be used when it has been stopped **AND** user data importing failed.
     */
    fun startFcitx() {
        lock.withLock { if (engineMayRun()) engine.start() }
    }

    /** Caller holds a ready connection. Keep new clients from starting during replacement. */
    fun beginUserDataRestore() = beginUserDataIo()

    fun beginUserDataBackup() = beginUserDataIo()

    private fun beginUserDataIo() {
        lock.withLock {
            check(!userDataIoInProgress) { "A user data backup or restore is already in progress." }
            check(!shutdownRequested) { "The input engine is shutting down." }
            // Mark exclusion first so new control planes fail fast, then drain leases that
            // already started. Only after that point may the engine owner be stopped.
            userDataIoInProgress = true
            var draining = true
            try {
                while (controlPlaneLeases > 0) controlPlaneIdle.await()
                draining = false
            } finally {
                if (draining) userDataIoInProgress = false
            }
        }
        try {
            engine.stop()
            check(engine.lifecycle.currentState == FcitxLifecycle.State.STOPPED) {
                "The input engine could not be stopped for user data backup or restore."
            }
        } catch (e: Exception) {
            finishFailedUserDataRestore()
            throw e
        }
    }

    /** On success the process exits with the guard held; on failure resume connected clients. */
    fun finishFailedUserDataRestore() = lock.withLock {
        userDataIoInProgress = false
        if (clients.isNotEmpty() && engineMayRun() &&
            engine.lifecycle.currentState == FcitxLifecycle.State.STOPPED) {
            engine.start()
        }
    }

    /** Backup resumes the engine on both success and failure, before opening the save picker. */
    fun finishUserDataBackup() = finishFailedUserDataRestore()

    init {
        createNotificationChannel()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                appContext.getText(R.string.direct_rime_engine_service),
                NotificationManager.IMPORTANCE_HIGH
            ).apply { description = CHANNEL_ID }
            appContext.notificationManager.createNotificationChannel(channel)
        }
    }

    /**
     * Reuse a connection for remote service
     */
    fun getFirstConnectionOrNull() = clients.firstNotNullOfOrNull { it.value }


    private const val CHANNEL_ID = "fcitx-daemon"
    private var RESTART_ID = 0

}
