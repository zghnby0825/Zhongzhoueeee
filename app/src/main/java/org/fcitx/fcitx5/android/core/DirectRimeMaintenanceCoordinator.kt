/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Serializes maintenance and its binding recovery on the existing native owner. */
internal class DirectRimeMaintenanceCoordinator<B>(private val owner: Owner<B>) {
    /** Backend retains the live binding, generation, running flag, gate and event queue. */
    interface Owner<B> {
        val started: Boolean
        val inputSession: Long
        fun enterMaintenance(): Pair<Long, B?>
        fun leaveMaintenance()
        suspend fun <T> onOwner(operation: () -> T): T
        fun clearBinding(generation: Long)
        fun publishMaintenanceStatus(generation: Long)
        fun showUnavailable(message: String)
        fun refreshSchemas()
        fun completeActivation()
        fun failActivation(error: Exception): Boolean
        fun hasUsableBinding(generation: Long): Boolean
        fun currentBinding(generation: Long): B?
        fun prepareBinding(generation: Long, previous: B)
        fun beginBinding(generation: Long)
    }

    private val mutex = Mutex()

    suspend fun run(refreshAfterOperation: Boolean = true, operation: () -> Unit) = mutex.withLock {
        // Keep the original barrier outside try: entering can fail before recovery is active.
        val (token, previousBinding) = owner.enterMaintenance()
        try {
            runOwnerCriticalSection(token, previousBinding, refreshAfterOperation, operation)
        } finally {
            owner.leaveMaintenance()
        }
    }

    /**
     * Runs slow preparation outside the native owner while keeping input alive, then performs
     * publication and activation in the same owner critical section used by ordinary maintenance.
     * The control-plane lease is acquired only after winning the maintenance mutex: a queued
     * operation must not delay backup/restore before it has even started. Revalidation and commit
     * run in one owner dispatch so engine shutdown cannot slip between them. Once [commit] starts
     * it owns domain rollback; [abandon] is only for preparations that never reached that boundary.
     */
    suspend fun <P, S> runStaged(
        refreshAfterOperation: Boolean = true,
        controlPlaneLease: () -> AutoCloseable = { AutoCloseable {} },
        prologue: () -> P,
        stage: (P) -> S,
        revalidate: (P, S) -> Unit = { _, _ -> },
        commit: (P, S) -> Unit,
        abandon: (P) -> Unit = {},
    ) = mutex.withLock {
        val lease = controlPlaneLease()
        var primaryFailure: Throwable? = null
        try {
            var preparation: Box<P>? = null
            suspend fun abandonPreparation(error: Throwable) {
                val prepared = preparation ?: return
                try {
                    withContext(NonCancellable + Dispatchers.IO) { abandon(prepared.value) }
                } catch (cleanup: Exception) {
                    if (cleanup !== error) error.addSuppressed(cleanup)
                }
            }
            val staged = try {
                val prepared = owner.onOwner(prologue)
                preparation = Box(prepared)
                val stagedResult = runInterruptible(Dispatchers.IO) { stage(prepared) }
                currentCoroutineContext().ensureActive()
                prepared to stagedResult
            } catch (error: Throwable) {
                abandonPreparation(error)
                throw error
            }
            // Entering the ordinary barrier can itself fail before recovery is active. A staged
            // preparation that never crosses the commit boundary still belongs to abandon().
            val (token, previousBinding) = try {
                owner.enterMaintenance()
            } catch (error: Throwable) {
                abandonPreparation(error)
                throw error
            }
            var commitStarted = false
            var failure: Throwable? = null
            try {
                try {
                    // Cancellation is allowed during staging, but not once the filesystem/domain
                    // commit barrier begins; otherwise the caller could observe cancellation while
                    // an already-started owner commit is still running underneath it.
                    withContext(NonCancellable) {
                        runOwnerCriticalSection(token, previousBinding, refreshAfterOperation) {
                            revalidate(staged.first, staged.second)
                            commitStarted = true
                            commit(staged.first, staged.second)
                        }
                    }
                } catch (error: Throwable) {
                    failure = error
                }
            } finally {
                owner.leaveMaintenance()
            }
            failure?.let { error ->
                if (!commitStarted) abandonPreparation(error)
                throw error
            }
        } catch (error: Throwable) {
            primaryFailure = error
            throw error
        } finally {
            try {
                lease.close()
            } catch (close: Throwable) {
                val primary = primaryFailure
                if (primary == null) throw close
                if (close !== primary) primary.addSuppressed(close)
            }
        }
    }

    private suspend fun runOwnerCriticalSection(
        token: Long,
        previousBinding: B?,
        refreshAfterOperation: Boolean,
        operation: () -> Unit,
    ) {
        try {
            owner.onOwner {
                owner.clearBinding(token)
                owner.publishMaintenanceStatus(token)
                owner.showUnavailable("正在部署，请稍候…")
                operation()
                if (refreshAfterOperation) owner.refreshSchemas()
                owner.completeActivation()
                restoreBinding(token, previousBinding)
            }
        } catch (error: Exception) {
            try {
                withContext(NonCancellable) {
                    owner.onOwner {
                        val failedExternal = owner.failActivation(error)
                        if (token == owner.inputSession) {
                            if (!failedExternal) restoreBinding(token, previousBinding)
                            if (error !is CancellationException &&
                                error !is DirectRimeEngineOperations.EngineSwitchRecoveredException) {
                                owner.showUnavailable(error.message ?: "操作失败，请检查方案文件")
                            }
                        }
                    }
                }
            } catch (recovery: Exception) {
                if (recovery !== error) error.addSuppressed(recovery)
            }
            throw error
        }
    }

    private class Box<T>(val value: T)

    private fun restoreBinding(token: Long, previous: B?) {
        if (!owner.started || token != owner.inputSession || owner.hasUsableBinding(token)) return
        val current = owner.currentBinding(token)
        if (current == null && previous != null) owner.prepareBinding(token, previous)
        // Re-read after preparing: editor metadata may have changed while maintenance ran.
        if (owner.currentBinding(token) != null) owner.beginBinding(token)
        else owner.clearBinding(token)
    }
}
