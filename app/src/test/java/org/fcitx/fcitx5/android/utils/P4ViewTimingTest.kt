/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.utils

import android.app.Application
import org.json.JSONObject
import org.fcitx.fcitx5.android.BuildConfig
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, manifest = Config.NONE)
class P4ViewTimingTest {
    private class Clock {
        var wall = 100L
        var cpu = 10L
        var tid = 7L
        fun recorder(records: Int = 100, phases: Int = 100) =
            P4TimingRecorder("test", 123, { wall }, { cpu }, { tid }, recordLimit = records, phaseLimit = phases)
    }

    private fun JSONObject.record(index: Int = 0) = getJSONArray("records").getJSONObject(index)

    @Test fun lazyMetadataRequiresAnActiveRunAndWorkAlwaysRunsOnce() {
        var subjects = 0
        var identities = 0
        var calls = 0
        fun measure() = P4ViewTiming.spanLazy("metadata-contract", {
            subjects++; "subject"
        }, {
            identities++; 7L
        }) {
            calls++; "result"
        }
        assertEquals("result", measure())
        assertEquals(1, calls)
        assertEquals(0, subjects)
        assertEquals(0, identities)

        val started = P4ViewTiming.begin("metadata-sampling")
        val report: JSONObject
        try {
            assertEquals(BuildConfig.INPUT_DIAGNOSTICS, started)
            assertEquals("result", measure())
        } finally {
            report = P4ViewTiming.finishJson()
        }
        val expected = if (BuildConfig.INPUT_DIAGNOSTICS) 1 else 0
        assertEquals(expected, subjects)
        assertEquals(expected, identities)
        assertEquals(expected, report.getJSONArray("records").length())
        if (started) {
            assertEquals("subject", report.record().getString("subject"))
            assertEquals(7L, report.record().getLong("viewId"))
        }
        assertEquals("result", measure())
        assertEquals(3, calls)
        assertEquals(expected, subjects)
        assertEquals(expected, identities)
    }

    @Test fun recorderReplacementDuringMetadataDoesNotCaptureOldWork() {
        val started = P4ViewTiming.begin("first")
        var previous: JSONObject? = null
        var calls = 0
        val current: JSONObject
        try {
            P4ViewTiming.spanLazy("old-work", {
                previous = P4ViewTiming.finishJson()
                assertTrue(P4ViewTiming.begin("next"))
                "old-subject"
            }) { calls++ }
        } finally {
            current = P4ViewTiming.finishJson()
        }
        assertEquals(BuildConfig.INPUT_DIAGNOSTICS, started)
        assertEquals(1, calls)
        assertEquals(0, current.getJSONArray("records").length())
        if (started) {
            val closed = checkNotNull(previous)
            assertEquals("first", closed.getString("runId"))
            assertEquals(0, closed.getJSONArray("records").length())
            assertEquals("next", current.getString("runId"))
        } else {
            assertNull(previous)
        }
    }

    @Test fun lazySpanPreservesExceptionIdentityAndNonLocalReturn() {
        val expected = IllegalStateException("work failure")
        var calls = 0
        val started = P4ViewTiming.begin("control-flow")
        val report: JSONObject
        try {
            val actual = assertThrows(IllegalStateException::class.java) {
                P4ViewTiming.spanLazy("throw-contract") { calls++; throw expected }
            }
            assertSame(expected, actual)
            fun returnsThroughSpan(): Int {
                P4ViewTiming.spanLazy("return-contract") { calls++; return 42 }
            }
            assertEquals(42, returnsThroughSpan())
        } finally {
            report = P4ViewTiming.finishJson()
        }
        assertEquals(2, calls)
        assertEquals(if (started) 2 else 0, report.getJSONArray("records").length())
        if (started) {
            assertEquals("threw", report.record(0).getString("status"))
            assertEquals("returned", report.record(1).getString("status"))
        }
    }

    @Test fun nestedSpansRemainInclusiveAndRetainParents() {
        val clock = Clock()
        val recorder = clock.recorder()
        val outer = recorder.start("root", "InputView", 1)!!
        clock.wall = 120; clock.cpu = 14
        val inner = recorder.start("child", "TextKeyboard", 2)!!
        clock.wall = 150; clock.cpu = 22
        recorder.end(inner)
        clock.wall = 200; clock.cpu = 40
        recorder.end(outer)
        val result = recorder.finishJson()
        assertEquals("recorded", result.getString("coverage"))
        assertEquals(100L, result.record(0).getLong("wallNs"))
        assertEquals(30L, result.record(0).getLong("cpuNs"))
        assertEquals(30L, result.record(1).getLong("wallNs"))
        assertEquals(8L, result.record(1).getLong("cpuNs"))
        assertEquals(outer.id, result.record(1).getLong("parentId"))
        assertTrue(result.record(0).isNull("parentId"))
        assertTrue(result.getBoolean("inclusive"))
    }

    @Test fun phaseChangeKeepsOneUnslicedSpanWithBothPhaseIds() {
        val clock = Clock()
        val recorder = clock.recorder()
        recorder.phase("first_appearance")
        val span = recorder.start("construct", null, null)!!
        clock.wall = 130; clock.cpu = 17
        recorder.phase("hide")
        clock.wall = 160; clock.cpu = 23
        recorder.end(span)
        val result = recorder.finishJson()
        assertEquals(1, result.getJSONArray("records").length())
        assertEquals("first_appearance", result.record().getString("phase"))
        assertEquals(1L, result.record().getLong("phaseId"))
        assertEquals(2L, result.record().getLong("endPhaseId"))
        assertEquals(13L, result.record().getLong("cpuNs"))
    }

    @Test fun crossingThreadsCannotProduceACpuDelta() {
        val clock = Clock()
        val recorder = clock.recorder()
        val span = recorder.start("bad", null, null)!!
        clock.wall = 130; clock.cpu = 500; clock.tid = 8
        recorder.end(span)
        val result = recorder.finishJson()
        assertEquals("partial", result.getString("coverage"))
        assertEquals("thread_mismatch", result.record().getString("status"))
        assertTrue(result.record().isNull("cpuNs"))
        assertEquals(30L, result.record().getLong("wallNs"))
    }

    @Test fun finishLeavesActiveSpansUnknownAndLateExitCannotRewriteEvidence() {
        val clock = Clock()
        val recorder = clock.recorder()
        val span = recorder.start("active", null, null)!!
        clock.wall = 160
        val result = recorder.finishJson()
        assertEquals("partial", result.getString("coverage"))
        assertEquals(1, result.getInt("unfinishedRecords"))
        assertTrue(result.record().isNull("endNs"))
        assertTrue(result.record().isNull("wallNs"))
        assertTrue(result.record().isNull("cpuNs"))
        clock.wall = 200; clock.cpu = 50
        assertTrue(recorder.end(span))
        assertFalse(recorder.end(span))
        assertNull(span.endNs)
        assertNull(recorder.start("late", null, null))
    }

    @Test fun capacityLossIsExplicitAndNeverLooksLikeZeroWork() {
        val clock = Clock()
        val recorder = clock.recorder(records = 1, phases = 1)
        val span = recorder.start("kept", null, null)!!
        assertNull(recorder.start("lost", null, null))
        recorder.phase("lost-phase")
        clock.wall = 120; clock.cpu = 15
        recorder.end(span)
        val result = recorder.finishJson()
        assertEquals("partial", result.getString("coverage"))
        assertEquals(1L, result.getLong("lostRecords"))
        assertEquals(1L, result.getLong("lostPhases"))
        assertEquals(1, result.getJSONArray("records").length())
    }

    @Test fun invalidClockAndNonLifoEndAreReported() {
        val clock = Clock()
        val recorder = clock.recorder()
        val outer = recorder.start("outer", null, null)!!
        val inner = recorder.start("inner", null, null)!!
        recorder.end(outer)
        clock.wall = 90; clock.cpu = 5
        recorder.end(inner)
        val result = recorder.finishJson()
        assertEquals("partial", result.getString("coverage"))
        assertEquals(2, result.getInt("invalidRecords"))
        assertEquals("non_lifo_end", result.record(0).getString("status"))
        assertEquals("invalid_clock", result.record(1).getString("status"))
        assertTrue(result.record(1).isNull("wallNs"))
        assertTrue(result.record(1).isNull("cpuNs"))
    }
}
