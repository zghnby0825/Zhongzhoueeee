/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.clipboard

import android.database.sqlite.SQLiteDatabase
import android.os.Looper
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardDao
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardDatabase
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardEntry
import org.fcitx.fcitx5.android.testing.hostDatabaseContext
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.fcitx.fcitx5.android.utils.appContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.SQLiteMode
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 28, 35], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ClipboardNotificationTest {
    private val entries = CopyOnWriteArrayList<String>()
    private val callbackOnMain = CopyOnWriteArrayList<Boolean>()
    private var previousLastEntry: ClipboardEntry? = null
    private val listener = ClipboardManager.OnClipboardUpdateListener { entry ->
        entries += entry.text
        callbackOnMain += (Looper.myLooper() == Looper.getMainLooper())
    }

    @Before fun setUp() {
        previousLastEntry = ClipboardManager.lastEntry
        ClipboardManager.lastEntry = null
        drainMain()
        ClipboardManager.addOnUpdateListener(listener)
    }

    @After fun tearDown() {
        ClipboardManager.removeOnUpdateListener(listener)
        ClipboardManager.lastEntry = previousLastEntry
        drainMain()
    }

    private fun update(entry: ClipboardEntry) {
        ReflectionHelpers.callInstanceMethod<Unit>(
            ClipboardManager, "updateLastEntry",
            ReflectionHelpers.ClassParameter.from(ClipboardEntry::class.java, entry)
        )
    }

    private fun clear() {
        ReflectionHelpers.callInstanceMethod<Unit>(ClipboardManager, "clearLastEntry")
    }

    private fun drainMain() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun assertNotifications(vararg text: String) {
        assertEquals(text.toList(), entries.toList())
        assertEquals(List(text.size) { true }, callbackOnMain.toList())
    }

    @Test fun workerUpdatesAndClearsOnMain() {
        val entry = ClipboardEntry(id = 7, text = "copied")
        runBlocking(Dispatchers.Default) { update(entry) }
        assertSame(entry, ClipboardManager.lastEntry)
        assertNotifications()
        drainMain()
        assertNotifications("copied")

        // Drain each publication: intermediate display updates may otherwise be coalesced.
        runBlocking(Dispatchers.Default) { clear() }
        assertNull(ClipboardManager.lastEntry)
        assertNotifications("copied")
        drainMain()
        assertNotifications("copied", "")
    }

    @Test fun mainClearSupersedesQueuedUpdate() {
        runBlocking(Dispatchers.Default) {
            update(ClipboardEntry(id = 7, text = "deleted text"))
        }
        assertNotifications()
        clear()
        assertNull(ClipboardManager.lastEntry)
        assertNotifications("")
        drainMain()
        assertNull(ClipboardManager.lastEntry)
        assertNotifications("")
    }

    @Test fun mainUpdateSupersedesQueuedClear() {
        ClipboardManager.lastEntry = ClipboardEntry(id = 7, text = "old text")
        runBlocking(Dispatchers.Default) { clear() }
        assertNotifications()
        val entry = ClipboardEntry(id = 8, text = "new text")
        update(entry)
        assertSame(entry, ClipboardManager.lastEntry)
        assertNotifications("new text")
        drainMain()
        assertSame(entry, ClipboardManager.lastEntry)
        assertNotifications("new text")
    }

    @Test fun mainUpdateSupersedesQueuedUpdate() {
        runBlocking(Dispatchers.Default) {
            update(ClipboardEntry(id = 7, text = "old text"))
        }
        assertNotifications()
        val entry = ClipboardEntry(id = 8, text = "new text")
        update(entry)
        assertSame(entry, ClipboardManager.lastEntry)
        assertNotifications("new text")
        drainMain()
        assertSame(entry, ClipboardManager.lastEntry)
        assertNotifications("new text")
    }

    @Test fun sameEntryAfterClearIsNotRepeated() {
        val entry = ClipboardEntry(id = 7, text = "same reference")
        runBlocking(Dispatchers.Default) { update(entry) }
        assertNotifications()
        clear()
        update(entry)
        assertSame(entry, ClipboardManager.lastEntry)
        assertNotifications("", "same reference")
        drainMain()
        // Checking only the entry reference would accept the first queued publication again.
        assertSame(entry, ClipboardManager.lastEntry)
        assertNotifications("", "same reference")
    }

    @Test fun removedListenerGetsNoCallbacks() {
        runBlocking(Dispatchers.Default) {
            update(ClipboardEntry(id = 7, text = "queued text"))
        }
        assertNotifications()
        ClipboardManager.removeOnUpdateListener(listener)
        drainMain()
        assertNotifications()
        update(ClipboardEntry(id = 8, text = "later text"))
        clear()
        drainMain()
        assertNotifications()
    }

    @Test fun deleteCopyRace() {
        // Keep the method and filename short for native SQLite fixture paths on Windows.
        val file = File(appContext.cacheDir, "cb-${UUID.randomUUID().toString().take(8)}.db")
        val direct = Executor { it.run() }
        val database = Room.databaseBuilder(
            hostDatabaseContext(appContext), ClipboardDatabase::class.java, file.path
        ).setQueryExecutor(direct)
            .setTransactionExecutor(direct)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .allowMainThreadQueries()
            .build()
        val copyJob = SupervisorJob()
        val copyScope = CoroutineScope(copyJob + Dispatchers.Default)
        val releaseRead = CompletableDeferred<Unit>()
        val previousDao = ReflectionHelpers.getStaticField<ClipboardDao?>(
            ClipboardManager::class.java, "clbDao"
        )
        val previousItemCount = ClipboardManager.itemCount
        try {
            val sourceDao = database.clipboardDao()
            val saved = ClipboardEntry(id = 7, text = "deleted text", timestamp = 100L)
            runBlocking { sourceDao.insert(saved) }
            val readReady = CompletableDeferred<ClipboardEntry?>()
            lateinit var copy: Deferred<ClipboardEntry?>
            val gatedDao = object : ClipboardDao by sourceDao {
                override suspend fun find(
                    text: String, sensitive: Boolean, source: String
                ): ClipboardEntry? {
                    val result = sourceDao.find(text, sensitive, source)
                    readReady.complete(result)
                    releaseRead.await()
                    return result
                }

                override suspend fun markAsDeleted(vararg ids: Int) {
                    sourceDao.markAsDeleted(*ids)
                    // The SQL write really succeeded. Let the older completed read publish
                    // on Default before delivering this delete continuation back to Main.
                    releaseRead.complete(Unit)
                    copy.await()
                }
            }
            ReflectionHelpers.setStaticField(ClipboardManager::class.java, "clbDao", gatedDao)
            ClipboardManager.lastEntry = saved
            copy = copyScope.async {
                ClipboardManager.importLocalEntry(saved.text, timestamp = 200L)
            }
            runBlocking {
                withTimeout(15_000) {
                    assertEquals(saved, readReady.await())
                    ClipboardManager.delete(saved.id)
                    val copied = requireNotNull(copy.await())
                    assertEquals(saved.id, copied.id)
                    assertEquals(200L, copied.timestamp)
                }
            }
            assertNull(runBlocking { sourceDao.get(saved.id) })
            assertEquals(0, runBlocking { sourceDao.itemCount() })
            assertNull(ClipboardManager.lastEntry)
            assertNotifications("")
            drainMain()
            assertNull(ClipboardManager.lastEntry)
            assertNotifications("")
        } finally {
            releaseRead.complete(Unit)
            runBlocking { copyJob.cancelAndJoin() }
            ReflectionHelpers.setStaticField(ClipboardManager::class.java, "clbDao", previousDao)
            ReflectionHelpers.setStaticField(ClipboardManager::class.java, "itemCount", previousItemCount)
            database.close()
            SQLiteDatabase.deleteDatabase(file)
        }
    }
}
