package org.fcitx.fcitx5.android.core

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.fcitx.directrime.Native
import org.fcitx.directrime.Snapshot
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.daemon.FcitxDaemon
import org.junit.Assert.assertEquals
import org.junit.Test

class SnapshotAllocationPerfTest {
    @Test fun measure(): Unit = runBlocking {
        val fixture = DirectRimeFrontendTest()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val connection = FcitxDaemon.connect(javaClass.name)
        try {
            fixture.prepare()
            connection.runOnReady { reset(); setRimeOption("ascii_mode", false) }
            val inputs = listOf("ni" to "你", "hao" to "好", "xiao" to "😀")
            val durations = mutableListOf<Long>()
            val shared = IntArray(4)
            val equal = IntArray(4)
            val committed = StringBuilder()
            var previous: Snapshot? = null
            var measuring = false
            fun runtimeStat(name: String) = android.os.Debug.getRuntimeStat(name)?.toLongOrNull()
            withContext(checkNotNull(connection.interactiveDispatcher)) {
                val generation = connection.runImmediately { inputSession }
                fun key(symbol: Int, release: Boolean) {
                    val began = System.nanoTime()
                    val current = Native.key(generation, symbol, 0, release, false)
                    val elapsed = System.nanoTime() - began
                    check(current.ready)
                    if (measuring) {
                        durations += elapsed
                        committed.append(current.commit)
                        val old = previous
                        if (old != null && current.handled) {
                            val oldArrays = arrayOf(old.candidates, old.comments, old.tabs, old.labels)
                            val newArrays = arrayOf(current.candidates, current.comments, current.tabs, current.labels)
                            for (index in oldArrays.indices) {
                                if (oldArrays[index].contentEquals(newArrays[index])) {
                                    equal[index]++
                                    if (oldArrays[index] === newArrays[index]) shared[index]++
                                }
                            }
                        }
                    }
                    previous = current
                }
                fun word(index: Int) {
                    for (character in inputs[index % inputs.size].first + " ") {
                        key(character.code, false)
                        key(character.code, true)
                    }
                }
                repeat(12, ::word)
                val objectsBefore = runtimeStat("art.gc.objects-allocated")
                val bytesBefore = runtimeStat("art.gc.bytes-allocated")
                measuring = true
                repeat(90, ::word)
                val objectsAfter = runtimeStat("art.gc.objects-allocated")
                val bytesAfter = runtimeStat("art.gc.bytes-allocated")
                assertEquals((0 until 90).joinToString("") { inputs[it % inputs.size].second }, committed.toString())
                val sorted = durations.sorted()
                fun percentile(percent: Int) = sorted[((sorted.size * percent + 99) / 100 - 1).coerceAtLeast(0)] / 1e6
                val report = org.json.JSONObject().put("metric", "Native.key including JNI and snapshot; no UI delivery")
                    .put("keys", durations.size).put("commits", 90).put("diagnostics", BuildConfig.INPUT_DIAGNOSTICS)
                    .put("p50_ms", percentile(50)).put("p95_ms", percentile(95))
                    .put("total_ms", durations.sum() / 1e6)
                    .put("array_fields", org.json.JSONArray(listOf("candidates", "comments", "tabs", "labels")))
                    .put("equal_handled_arrays", org.json.JSONArray(equal.toList()))
                    .put("shared_handled_arrays", org.json.JSONArray(shared.toList()))
                    .put("art_objects_allocated", if (objectsBefore != null && objectsAfter != null) objectsAfter - objectsBefore else org.json.JSONObject.NULL)
                    .put("art_bytes_allocated", if (bytesBefore != null && bytesAfter != null) bytesAfter - bytesBefore else org.json.JSONObject.NULL)
                File(context.filesDir, "direct-rime-snapshot-perf.json").writeText(report.toString(2))
            }
        } finally {
            try { fixture.cleanup() } finally { FcitxDaemon.disconnect(javaClass.name) }
        }
    }
}
