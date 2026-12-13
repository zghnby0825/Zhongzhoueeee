/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.core

import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.os.Trace
import android.view.*
import android.view.inputmethod.InputMethodManager
import android.view.inspector.WindowInspector
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import androidx.navigation.fragment.NavHostFragment
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.daemon.FcitxConnection
import org.fcitx.fcitx5.android.daemon.FcitxDaemon
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.data.theme.ThemePreset
import org.fcitx.fcitx5.android.input.AutoScaleTextView
import org.fcitx.fcitx5.android.input.BaseInputView
import org.fcitx.fcitx5.android.input.candidates.floating.FloatingCandidatesMode
import org.fcitx.fcitx5.android.input.config.ConfigProvider
import org.fcitx.fcitx5.android.input.config.ConfigProviders
import org.fcitx.fcitx5.android.input.config.UserConfigFiles
import org.fcitx.fcitx5.android.input.keyboard.CustomGestureView
import org.fcitx.fcitx5.android.input.keyboard.TextKeyboard
import org.fcitx.fcitx5.android.ui.main.MainActivity
import org.fcitx.fcitx5.android.ui.main.settings.SettingsRoute
import org.fcitx.fcitx5.android.ui.main.settings.behavior.TextKeyboardLayoutEditorActivity
import org.fcitx.fcitx5.android.ui.main.settings.im.RimeImportActivity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import java.io.File
import java.lang.reflect.Modifier
import java.security.MessageDigest
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Random
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Dedicated measurement overlay; do not add to the ordinary frontend suite.
 * Build the SAME file against both products. Run each method with am instrument -e class
 * org.fcitx.fcitx5.android.core.ControlPlaneWorkloadTest#METHOD -e expectedCommit SHA.
 * Prerequisites: CandidateTapTest.prepare, its neutral BenchHost, active candidate-bench,
 * the existing enabled Debug IME, and API 29+. No installation/reset/fixture extraction here.
 * Optional runId labels the unique report; traceMode must be supplied as trace or no-trace.
 * Reports are app files/control-plane-METHOD-RUNID.json (also returned as instrumentation status).
 * Callback times use elapsedRealtimeNanos. PreDraw/draw are observations, NOT presentation.
 * The visible observer polls a predicate on frames; it never injects an extra warm-up key.
 * Identity changes are NOT parse counts. API overlap is NOT evidence of stage/owner overlap.
 */
class ControlPlaneWorkloadTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val host = "io.github.sandyyur.inputbench"
    private fun now() = SystemClock.elapsedRealtimeNanos()
    private fun shell(command: String) = ins.uiAutomation.executeShellCommand(command).use {
        java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim()
    }
    private fun <T> main(block: () -> T): T {
        var value: T? = null
        var failure: Throwable? = null
        ins.runOnMainSync { try { value = block() } catch (error: Throwable) { failure = error } }
        failure?.let { throw it }
        @Suppress("UNCHECKED_CAST") return value as T
    }
    private suspend fun await(label: String, timeout: Long = 30_000, predicate: () -> Boolean) {
        val completed = withTimeoutOrNull(timeout) { while (!predicate()) delay(10); true }
        check(completed == true) { "Timed out after " + timeout + " ms waiting for " + label }
    }
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }
    private fun ime(): BaseInputView? = WindowInspector.getGlobalWindowViews().asSequence()
        .flatMap(::descendants).filterIsInstance<BaseInputView>().firstOrNull { it.isShown }
    private fun key(text: String): View? {
        val root = ime() ?: return null
        val label = descendants(root).filterIsInstance<AutoScaleTextView>().firstOrNull {
            it.isShown && (it.text.toString().trim().equals(text, true) ||
                (text == "你" && it.text.toString().trim().startsWith(text)))
        } ?: return null
        var view: View = label
        while (view !is CustomGestureView && view.parent is View && view.parent !== root) view = view.parent as View
        return view
    }
    private fun field(instance: Any, name: String): Any? {
        var type: Class<*>? = if (instance is Class<*>) instance else instance.javaClass
        while (type != null) {
            val found = type.declaredFields.firstOrNull { it.name == name || it.name == name + "\$delegate" }
            if (found != null) {
                found.isAccessible = true
                val value = found.get(if (Modifier.isStatic(found.modifiers)) null else instance)
                return if (found.name.endsWith("\$delegate")) (value as Lazy<*>).value else value
            }
            type = type.superclass
        }
        error("Missing reflection field " + name + " in " + instance.javaClass.name)
    }
    private fun identity(value: Any?): Any = value?.let(System::identityHashCode) ?: JSONObject.NULL
    private fun hash(file: File): String = file.inputStream().use { stream ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        while (true) { val count = stream.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
        digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun decodeHex(value: String): String {
        require(value.length % 2 == 0)
        return value.chunked(2).map { it.toInt(16).toByte() }.toByteArray().toString(Charsets.UTF_8)
    }
    private suspend fun FcitxConnection.profiles(): RawConfig = runOnReady {
        getAddonSubConfig("rime", "profile-manager").let { it.findByName("cfg") ?: it }
    }
    private fun paths(config: RawConfig): Map<String, String> = config["PathsV2"].value.lineSequence()
        .filter(String::isNotBlank).associate { line ->
            val pieces = line.split('|'); require(pieces.size == 2)
            decodeHex(pieces[0]) to decodeHex(pieces[1])
        }

    private class PreparationIncomplete(message: String) : IllegalStateException(message)
    private class ShowCycle(val id: Int, val expectedPackage: String, val record: JSONObject) {
        var syncAttempted = false
        var firstTouch: Touch? = null
        var firstCommit = 0L
    }
    private class PreparedLetters(val cycle: ShowCycle, val record: JSONObject, val targets: Map<String, Target>)
    private class Target(val view: View, val bounds: Rect, val expectedWindow: Window,
                         val labels: List<AutoScaleTextView>, val input: BaseInputView) {
        val decor = expectedWindow.decorView
        val expectedToken = decor.windowToken
        val targetToken = view.windowToken
        val editor = input.service.currentInputEditorInfo
        val windowLocation = IntArray(2).also(view::getLocationInWindow)
        val decorScreen = IntArray(2).also(decor::getLocationOnScreen)
        val decorWindow = IntArray(2).also(decor::getLocationInWindow)
        val decorWidth = decor.width; val decorHeight = decor.height
        val ancestors = generateSequence(view) { it.parent as? View }.toList()
        val parents = ancestors.map { it.parent }
    }
    private class WindowReceipt {
        var windowIdentity = 0; var tokenIdentity: Int? = null; var targetTokenIdentity: Int? = null
        var label: String? = null
        var expectedWindow = false; var expectedToken = false
        var rawX = 0f; var rawY = 0f; var x = 0f; var y = 0f
        val screen = IntArray(2); val window = IntArray(2)
        val decorScreen = IntArray(2); val decorWindow = IntArray(2)
        var width = 0; var height = 0
        var rawHit = false; var localHit = false
        @Volatile var at = 0L
        fun capture(event: MotionEvent, actual: Window, name: String, target: Target, time: Long) {
            windowIdentity = System.identityHashCode(actual); label = name
            val token = actual.decorView.windowToken
            tokenIdentity = token?.let(System::identityHashCode)
            targetTokenIdentity = target.view.windowToken?.let(System::identityHashCode)
            expectedWindow = actual === target.expectedWindow
            expectedToken = target.expectedToken != null && token == target.expectedToken && target.view.windowToken == target.expectedToken
            rawX = event.rawX; rawY = event.rawY; x = event.x; y = event.y
            target.view.getLocationOnScreen(screen); target.view.getLocationInWindow(window)
            actual.decorView.getLocationOnScreen(decorScreen); actual.decorView.getLocationInWindow(decorWindow)
            width = target.view.width; height = target.view.height
            rawHit = rawX >= screen[0] && rawX < screen[0] + width && rawY >= screen[1] && rawY < screen[1] + height
            localHit = x >= window[0] && x < window[0] + width && y >= window[1] && y < window[1] + height
            at = time
        }
        fun json(): Any = if (at == 0L) JSONObject.NULL else JSONObject()
            .put("at_ns", at).put("window", label).put("window_identity", windowIdentity)
            .put("window_token_identity", tokenIdentity ?: JSONObject.NULL)
            .put("target_token_identity", targetTokenIdentity ?: JSONObject.NULL)
            .put("expected_window", expectedWindow).put("expected_token", expectedToken)
            .put("raw_xy", JSONArray(listOf(rawX, rawY))).put("local_xy", JSONArray(listOf(x, y)))
            .put("target_screen_xy", JSONArray(screen.toList())).put("target_window_xy", JSONArray(window.toList()))
            .put("target_size", JSONArray(listOf(width, height)))
            .put("decor_screen_xy", JSONArray(decorScreen.toList())).put("decor_window_xy", JSONArray(decorWindow.toList()))
            .put("mapping_delta_xy", JSONArray(listOf((rawX - x) - (screen[0] - window[0]), (rawY - y) - (screen[1] - window[1]))))
            .put("screen_hit", rawHit).put("window_local_hit", localHit)
    }
    private class Touch(val label: String, val target: Target, val planned: Long) {
        val downReceipt = WindowReceipt(); val upReceipt = WindowReceipt()
        @Volatile var observationError: Throwable? = null
        @Volatile var injected = 0L
        @Volatile var released = 0L
        @Volatile var downReturned = 0L
        @Volatile var upReturned = 0L
        @Volatile var received = 0L
        @Volatile var upReceived = 0L
        @Volatile var dispatchReturned = 0L
        @Volatile var hit = false
        @Volatile var cachedDownTargetValidity = "not-dispatched"
        @Volatile var cachedUpTargetValidity = "not-dispatched"
        val done = CountDownLatch(1)
        fun json() = JSONObject().put("key", label).put("planned_down_ns", planned)
            .put("planned_up_ns", planned + 20_000_000L).put("inject_down_ns", injected)
            .put("inject_up_ns", released).put("inject_down_return_ns", downReturned)
            .put("inject_up_return_ns", upReturned).put("dispatch_down_ns", received)
            .put("dispatch_up_ns", upReceived).put("dispatch_return_ns", dispatchReturned)
            .put("geometry_valid", hit).put("hold_ns", released - injected)
            .apply {
                target.expectedWindow.let { window ->
                    put("cached_target_identity", System.identityHashCode(target.view))
                    put("cached_window_identity", System.identityHashCode(window))
                    put("expected_window_token_identity", target.expectedToken?.let(System::identityHashCode) ?: JSONObject.NULL)
                    put("window_down", downReceipt.json()).put("window_up", upReceipt.json())
                    put("observation_error", observationError?.toString() ?: JSONObject.NULL)
                    put("cached_target_bounds", JSONArray(listOf(target.bounds.left, target.bounds.top, target.bounds.right, target.bounds.bottom)))
                    put("cached_down_target_validity", cachedDownTargetValidity).put("cached_up_target_validity", cachedUpTargetValidity)
                    put("inject_lateness_ns", if (injected > 0L) injected - planned else JSONObject.NULL)
                }
            }
    }

    private data class DisplayEvent(val kind: String, val at: Long, val visible: Boolean?, val active: Int)
    // Public Insets observation is separate from the actual first-key routing receipt.
    private inner class ImeDisplayPreparation(val launchRequested: Long) : Application.ActivityLifecycleCallbacks {
        private var activity: Activity? = null
        private var view: View? = null
        private var installed = 0L; private var requested = 0L; private var attempted = 0L
        private var observedInsets = 0
        private var observedImeAnimations = 0
        private var visible: Boolean? = null
        private var visibleBeforeShow: Boolean? = null
        private var unknown: String? = if (Build.VERSION.SDK_INT < 30) "WindowInsetsAnimation requires API 30" else null
        private var status = "pending"
        private val active = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<WindowInsetsAnimation, Boolean>())
        private val events = ArrayList<DisplayEvent>()
        private var omitted = 0
        private fun record(kind: String) {
            if (events.size < 128) events.add(DisplayEvent(kind, now(), visible, active.size)) else {
                omitted++
                if (unknown == null) unknown = "Public Insets event record limit exceeded"
            }
        }
        private fun observe(action: () -> Unit) {
            try { action() } catch (error: Throwable) { if (unknown == null) unknown = error.toString() }
        }
        override fun onActivityPostCreated(activity: Activity, savedInstanceState: Bundle?) {
            if (activity !is RimeImportActivity || this.activity != null) return
            this.activity = activity
            if (Build.VERSION.SDK_INT < 30) return
            observe {
                val parent = requireNotNull(activity.findViewById<ViewGroup>(android.R.id.content))
                val leaf = View(activity).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    isClickable = false; isFocusable = false
                }
                view = leaf
                leaf.setOnApplyWindowInsetsListener { _, insets ->
                    observe { visible = insets.isVisible(WindowInsets.Type.ime()); observedInsets++; record("apply") }
                    insets
                }
                leaf.setWindowInsetsAnimationCallback(object : WindowInsetsAnimation.Callback(WindowInsetsAnimation.Callback.DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                    override fun onPrepare(animation: WindowInsetsAnimation) {
                        if ((animation.typeMask and WindowInsets.Type.ime()) != 0) observe {
                            if (active.add(animation)) observedImeAnimations++
                            record("prepare")
                        }
                    }
                    override fun onProgress(insets: WindowInsets, runningAnimations: MutableList<WindowInsetsAnimation>): WindowInsets {
                        observe {
                            visible = insets.isVisible(WindowInsets.Type.ime())
                            for (animation in runningAnimations) if ((animation.typeMask and WindowInsets.Type.ime()) != 0 && active.add(animation)) {
                                unknown = "IME animation progress observed without its prepare callback"
                                record("uncovered_animation")
                            }
                        }
                        return insets
                    }
                    override fun onEnd(animation: WindowInsetsAnimation) {
                        if ((animation.typeMask and WindowInsets.Type.ime()) != 0) observe {
                            if (!active.remove(animation) && unknown == null) unknown = "IME animation end observed without its prepare callback"
                            record("end")
                        }
                    }
                })
                parent.addView(leaf, ViewGroup.LayoutParams(1, 1))
                installed = now(); leaf.requestApplyInsets(); record("installed_before_activity_start")
            }
        }
        fun beforeShow(app: Activity) {
            requested = now()
            val leaf = view
            if (Build.VERSION.SDK_INT < 30 || leaf == null || activity !== app || installed == 0L || !leaf.isAttachedToWindow ||
                leaf.rootView !== app.window.decorView || observedInsets == 0) {
                if (unknown == null) unknown = "Test-owned Insets observer did not cover the pre-show state"
            } else {
                visibleBeforeShow = leaf.rootWindowInsets?.isVisible(WindowInsets.Type.ime())
                if (visibleBeforeShow == null && unknown == null) unknown = "Pre-show root insets unavailable"
            }
            record("show_requested")
        }
        fun canAttempt(): Boolean {
            if (unknown != null) { status = "unknown"; return true }
            val leaf = view
            if (Build.VERSION.SDK_INT < 30 || leaf == null || !leaf.isAttachedToWindow || requested == 0L) {
                unknown = "Public show-cycle observation unavailable"; status = "unknown"; return true
            }
            val insets = leaf.rootWindowInsets
            if (insets == null) { unknown = "Current root insets unavailable"; status = "unknown"; return true }
            visible = insets.isVisible(WindowInsets.Type.ime())
            if (visible == true && visibleBeforeShow == false && observedImeAnimations == 0) {
                unknown = "IME became visible without an observed animation lifecycle"; status = "unknown"; return true
            }
            val ready = visible == true && active.isEmpty()
            status = if (ready) "observed_public_ready" else "awaiting_public_state"
            return ready
        }
        fun markAttempt() { attempted = now(); record("attempt_admitted") }
        fun result() = JSONObject().put("status", if (unknown != null) "unknown" else status).put("unknown_reason", unknown ?: JSONObject.NULL)
            .put("semantics", "public Insets visibility and observed animation completion only; actual first-key routing is checked separately")
            .put("input_dispatcher_mapping_guaranteed", false)
            .put("launch_requested_ns", launchRequested).put("observer_installed_ns", installed.takeIf { it > 0L } ?: JSONObject.NULL)
            .put("show_requested_ns", requested.takeIf { it > 0L } ?: JSONObject.NULL)
            .put("attempt_admitted_ns", attempted.takeIf { it > 0L } ?: JSONObject.NULL)
            .put("launch_to_admission_ns", if (attempted > 0L) attempted - launchRequested else JSONObject.NULL)
            .put("show_to_admission_ns", if (attempted > 0L && requested > 0L) attempted - requested else JSONObject.NULL)
            .put("insets_visible_before_show", visibleBeforeShow ?: JSONObject.NULL).put("insets_visible", visible ?: JSONObject.NULL)
            .put("observed_insets_count", observedInsets).put("observed_ime_animations", observedImeAnimations)
            .put("active_observed_ime_animations", active.size)
            .put("events", JSONArray(events.map { JSONObject().put("kind", it.kind).put("at_ns", it.at)
                .put("visible", it.visible ?: JSONObject.NULL).put("active_observed_ime_animations", it.active) }))
            .put("omitted_events", omitted)
        fun close() {
            view?.let { leaf ->
                leaf.setOnApplyWindowInsetsListener(null)
                if (Build.VERSION.SDK_INT >= 30) leaf.setWindowInsetsAnimationCallback(null)
                (leaf.parent as? ViewGroup)?.removeView(leaf)
            }
            view = null
        }
        override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    private inner class Probe(val scenario: String, val scope: CoroutineScope) {
        val runId = (args.getString("runId") ?: now().toString()).also {
            require(it.matches(Regex("[A-Za-z0-9_-]{1,80}")))
        }
        val connection by lazy { FcitxDaemon.connect(javaClass.name + ":" + scenario) }
        val report = JSONObject().put("protocol", "control_plane_visible_structure_v1")
            .put("target_policy", "expected_ime_window_cached_pair_v1")
            .put("observer_policy", "actual_window_and_coordinate_receipt_v1")
            .put("settings_display_policy", "test_owned_public_insets_show_cycle_v1")
            .put("scenario", scenario).put("run_id", runId).put("source_commit", BuildConfig.BUILD_GIT_HASH)
            .put("package", ctx.packageName).put("pid", android.os.Process.myPid())
            .put("clock", "elapsedRealtimeNanos across product and neutral host")
            .put("trace_mode", args.getString("traceMode") ?: "unspecified")
            .put("input_diagnostics_enabled", BuildConfig.INPUT_DIAGNOSTICS)
            .put("started_ns", now()).put("status", "failed")
        val stages = JSONArray()
        val missing = JSONArray().put("No compositor presentation/input-to-photon timestamps")
            .put("No parse counters; object identity and provider query counts only")
            .put("No stage timestamps; import API overlap does not identify stage/owner intervals")
            .put("Native single-session identity is not exposed; binding epochs are not native session IDs")
        val cleanup = mutableListOf<Pair<String, suspend () -> Unit>>()
        val recoveries = JSONArray()
        private val events = Collections.synchronizedList(mutableListOf<JSONObject>())
        private val frames = Collections.synchronizedList(mutableListOf<JSONObject>())
        private val draws = Collections.synchronizedList(mutableListOf<JSONObject>())
        private val touches = ConcurrentHashMap<Long, Touch>()
        private val allTouches = mutableListOf<Touch>()
        private val windows = IdentityHashMap<Window, () -> Unit>()
        private val frameThread = HandlerThread("control-plane-frame-metrics").apply { start() }
        private var shellIdentityAdopted = false
        private var collector: Job? = null
        private var injector: Any? = null
        private var injectMethod: java.lang.reflect.Method? = null
        private var droppedEventRecords = 0
        private var droppedFrameRecords = 0
        private var omittedDrawRecords = 0
        val reportFile = File(ctx.filesDir, "control-plane-" + scenario + "-" + runId + ".json")
        fun restore(label: String, block: suspend () -> Unit) { cleanup += label to block }
        private val preparationThread = Thread.currentThread()
        private val showCycles = ArrayList<ShowCycle>()
        private var showCycle: ShowCycle? = null
        fun beginShowCycle(name: String, expectedPackage: String): ShowCycle {
            val rows = report.optJSONArray("preparation") ?: JSONArray().also { report.put("preparation", it) }
            val record = JSONObject().put("name", name).put("show_cycle_id", showCycles.size + 1)
                .put("expected_editor_package", expectedPackage).put("started_ns", now()).put("status", "running")
                .put("preparation_policy", "per_show_cache_observers_sync_noarg_validate_v1")
                .put("sync_call_count", 0).put("internal_wait_status", "unknown")
                .put("instrumentation_thread", preparationThread.name)
                .put("sync_semantics", "noarg API return does not prove internal waits succeeded or establish input-window mapping")
                .put("letter_preparations", JSONArray())
            rows.put(record)
            return ShowCycle(showCycles.size + 1, expectedPackage, record).also { showCycles.add(it); showCycle = it }
        }
        private fun <T> preparationMain(record: JSONObject, prefix: String, block: () -> T): T {
            check(Thread.currentThread() === preparationThread) { "Preparation must run on the instrumentation thread" }
            val queued = now(); val entered = AtomicLong(); val ended = AtomicLong()
            val done = CountDownLatch(1); val abandoned = AtomicBoolean()
            val value = AtomicReference<T>(); val failure = AtomicReference<Throwable>()
            val handler = Handler(android.os.Looper.getMainLooper())
            val action = Runnable {
                if (!abandoned.get()) {
                    entered.set(now())
                    try { value.set(block()) } catch (error: Throwable) { failure.set(error) }
                    finally { ended.set(now()); done.countDown() }
                }
            }
            record.put(prefix + "_queued_ns", queued).put(prefix + "_timeout_ms", 5000)
            val posted = handler.post(action)
            val completed = posted && done.await(5, TimeUnit.SECONDS)
            if (!completed) { abandoned.set(true); handler.removeCallbacks(action) }
            record.put(prefix + "_entered_ns", entered.get().takeIf { it > 0L } ?: JSONObject.NULL)
                .put(prefix + "_finished_ns", ended.get().takeIf { it > 0L } ?: JSONObject.NULL)
                .put(prefix + "_wait_return_ns", now()).put(prefix + "_completed", completed)
                .put(prefix + "_queue_wait_ns", if (entered.get() > 0L) entered.get() - queued else JSONObject.NULL)
                .put(prefix + "_execution_ns", if (ended.get() > 0L) ended.get() - entered.get() else JSONObject.NULL)
            if (!completed) throw PreparationIncomplete("Bounded main preparation did not finish: " + prefix)
            failure.get()?.let { throw it }
            return value.get()
        }
        fun cacheLetters(name: String, stage: JSONObject, expectedWindow: Window? = null): PreparedLetters {
            val cycle = requireNotNull(showCycle) { "Missing editor show cycle" }
            val record = JSONObject().put("name", name).put("show_cycle_id", cycle.id)
                .put("started_ns", now()).put("status", "preparing")
            cycle.record.getJSONArray("letter_preparations").put(record)
            stage.put("input_preparation", record)
            try {
                val targets = preparationMain(record, "cache_main") {
                    val letters = mapOf("n" to targetOnMain("n", expectedWindow), "i" to targetOnMain("i", expectedWindow))
                    letters.values.forEach { watchOnMain(it.expectedWindow, "ime") }
                    letters
                }
                record.put("window_observers_ready_ns", record.getLong("cache_main_finished_ns"))
                return PreparedLetters(cycle, record, targets)
            } catch (error: Throwable) { preparationFailure(cycle, record, error); throw error }
        }
        private fun preparationFailure(cycle: ShowCycle, record: JSONObject, error: Throwable) {
            val status = if (error is PreparationIncomplete) "incomplete" else "failed"
            record.put("status", status).put("error", error.toString()).put("finished_ns", now())
            cycle.record.put("key_preparation_status", status).put("key_preparation_finished_ns", record.getLong("finished_ns"))
            if (error is PreparationIncomplete) {
                report.put("input_preparation_coverage", "incomplete")
                missing.put("First-key preparation incomplete for show cycle " + cycle.id + ": " + error)
            }
        }
        fun finishInputPreparation(prepared: PreparedLetters, prepareOnMain: (() -> Unit)? = null) {
            val cycle = prepared.cycle; val record = prepared.record
            try {
                if (prepareOnMain != null) preparationMain(record, "content_observer_main", prepareOnMain)
                record.put("all_observers_ready_ns", now())
                check(Thread.currentThread() === preparationThread && android.os.Looper.myLooper() !== android.os.Looper.getMainLooper())
                if (!cycle.syncAttempted) {
                    cycle.syncAttempted = true
                    record.put("method_lookup_started_ns", now())
                        .put("requested_method", "public void android.app.UiAutomation.syncInputTransactions()")
                        .put("internal_wait_status", "unknown")
                    try {
                        val method = android.app.UiAutomation::class.java.getMethod("syncInputTransactions")
                        check(method.parameterCount == 0 && method.returnType == java.lang.Void.TYPE)
                        record.put("resolved_method", method.toGenericString()).put("method_lookup_finished_ns", now())
                            .put("sync_started_ns", now())
                            .put("barrier_status", "running")
                        cycle.record.put("sync_call_count", 1).put("sync_started_ns", record.getLong("sync_started_ns"))
                        try { method.invoke(ins.uiAutomation); record.put("barrier_status", "returned") }
                        finally {
                            val end = now()
                            record.put("sync_finished_ns", end).put("sync_duration_ns", end - record.getLong("sync_started_ns"))
                            cycle.record.put("sync_finished_ns", end)
                        }
                    } catch (error: Throwable) {
                        val cause = (error as? java.lang.reflect.InvocationTargetException)?.targetException ?: error
                        record.put("barrier_status", "incomplete").put("method_error", error.toString()).put("method_failure_ns", now())
                        throw PreparationIncomplete("Noarg input-transaction synchronization unavailable or failed: " + cause).apply { initCause(cause) }
                    }
                } else record.put("barrier_status", "already_attempted_this_show_cycle")
                    .put("show_cycle_sync_finished_ns", cycle.record.opt("sync_finished_ns") ?: JSONObject.NULL)
                // Validate the same cached objects once; do not find keys again or replace targets.
                val checks = preparationMain(record, "validation_main") {
                    JSONArray(prepared.targets.map { (label, target) ->
                        val view = target.view; val decor = target.decor
                        val screen = IntArray(2).also(view::getLocationOnScreen)
                        val local = IntArray(2).also(view::getLocationInWindow)
                        val decorScreen = IntArray(2).also(decor::getLocationOnScreen)
                        val decorWindow = IntArray(2).also(decor::getLocationInWindow)
                        val current = target.input.service.currentInputEditorInfo
                        val present = target.expectedToken != null && target.targetToken != null && target.editor != null
                        val sameWindow = target.input.service.window.window === target.expectedWindow &&
                            target.expectedWindow.decorView === decor && view.rootView === decor
                        val sameToken = present && decor.windowToken == target.expectedToken &&
                            view.windowToken == target.targetToken && target.targetToken == target.expectedToken
                        val currentInput = target.input.service.inputView === target.input && current === target.editor &&
                            current?.packageName == cycle.expectedPackage
                        val sameParents = target.ancestors.indices.all { target.ancestors[it].parent === target.parents[it] }
                        val sameGeometry = screen[0] == target.bounds.left && screen[1] == target.bounds.top &&
                            view.width == target.bounds.width() && view.height == target.bounds.height() &&
                            local.contentEquals(target.windowLocation) && decorScreen.contentEquals(target.decorScreen) &&
                            decorWindow.contentEquals(target.decorWindow) && decor.width == target.decorWidth && decor.height == target.decorHeight
                        val sameLabel = target.labels.any { it.isAttachedToWindow && it.isShown && it.text.toString().trim().equals(label, true) }
                        val valid = present && view.isAttachedToWindow && view.isShown && currentInput &&
                            sameWindow && sameToken && sameParents && sameGeometry && sameLabel
                        JSONObject().put("key", label).put("snapshot_complete", present).put("valid", valid)
                            .put("target_identity", identity(view)).put("window_identity", identity(target.expectedWindow))
                            .put("cached_input_identity", identity(target.input)).put("current_input_identity", identity(target.input.service.inputView))
                            .put("cached_token_identity", identity(target.expectedToken)).put("current_token_identity", identity(decor.windowToken))
                            .put("cached_parent_identities", JSONArray(target.parents.map { identity(it) }))
                            .put("current_parent_identities", JSONArray(target.ancestors.map { identity(it.parent) }))
                            .put("current_input", currentInput).put("same_window", sameWindow).put("same_token", sameToken)
                            .put("same_parent_chain", sameParents).put("same_geometry", sameGeometry).put("same_label", sameLabel)
                            .put("attached", view.isAttachedToWindow).put("shown", view.isShown)
                            .put("cached_screen_bounds", JSONArray(listOf(target.bounds.left, target.bounds.top, target.bounds.right, target.bounds.bottom)))
                            .put("screen_xy", JSONArray(screen.toList())).put("window_xy", JSONArray(local.toList()))
                    })
                }
                record.put("validation", checks)
                if ((0 until checks.length()).any { !checks.getJSONObject(it).getBoolean("snapshot_complete") })
                    throw PreparationIncomplete("Cached target/token/editor snapshot missing")
                check((0 until checks.length()).all { checks.getJSONObject(it).getBoolean("valid") }) { "Cached letter targets changed during preparation: " + checks }
                record.put("status", "ready").put("finished_ns", now())
                cycle.record.put("key_preparation_status", "ready").put("key_preparation_finished_ns", record.getLong("finished_ns"))
            } catch (error: Throwable) { preparationFailure(cycle, record, error); throw error }
        }
        suspend fun start() {
            check(!reportFile.exists()) { "Preserve the previous report; choose a fresh runId" }
            require(Build.VERSION.SDK_INT >= 29 && BuildConfig.DEBUG && ctx.packageName.endsWith(".debug"))
            require(args.getString("expectedCommit") == BuildConfig.BUILD_GIT_HASH) { "Wrong expectedCommit" }
            require(args.getString("traceMode") in listOf("trace", "no-trace")) { "Specify traceMode" }
            report.put("reflection_policy", "read-only structural fields plus at most one noarg UiAutomation preparation sync per show cycle; missing optional counters are unsupported")
                .put("visible_metric_semantics", "correct-content frame callback observation; not first-presentation time")
                .put("touch_protocol", "100ms planned n/i cadence, async injection, >=20ms actual DOWN hold")
                .put("frame_metric_semantics", "FrameMetrics timings; dropped_reports counts missing reports, not dropped frames")
            val state = connection.profiles()
            require(state["Current"].value == "candidate-bench") { "Run cadence prepare first" }
            val expected = File(ctx.getExternalFilesDir(null), "data/candidate-bench").canonicalFile
            require(expected.path.startsWith(ctx.getExternalFilesDir(null)!!.canonicalPath + File.separator) &&
                File(paths(state).getValue("candidate-bench")).canonicalFile == expected && expected.isDirectory) {
                "Only the cadence-owned candidate-bench copy is allowed"
            }
            report.put("profile", "candidate-bench").put("fixture_path", expected.path)
            val fixture = File(ctx.filesDir, "candidate-fixture.zip")
            report.put("fixture_sha256", if (fixture.isFile) hash(fixture) else JSONObject.NULL)
            check(shell("settings get secure default_input_method") ==
                ctx.packageName + "/org.fcitx.fcitx5.android.input.FcitxInputMethodService") { "Enable this Debug IME first" }
            val prefs = AppPrefs.getInstance()
            val floating = main { prefs.candidates.mode.getValue() }
            val popup = main { prefs.keyboard.popupOnKeyPress.getValue() }
            restore("input presentation preferences") { main {
                prefs.candidates.mode.setValue(floating); prefs.keyboard.popupOnKeyPress.setValue(popup)
            } }
            main { prefs.candidates.mode.setValue(FloatingCandidatesMode.Disabled); prefs.keyboard.popupOnKeyPress.setValue(false) }
            val manager = Class.forName("android.hardware.input.InputManagerGlobal")
            injector = manager.getMethod("getInstance").invoke(null)
            injectMethod = manager.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType!!)
            ins.uiAutomation.adoptShellPermissionIdentity("android.permission.INJECT_EVENTS")
            shellIdentityAdopted = true
            // Shared fields only: this suspend helper compiles with both runImmediately signatures.
            val flow = connection.runImmediately { eventFlow }
            collector = scope.launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                flow.collect { event ->
                    val item = JSONObject().put("at_ns", now()).put("type", event.javaClass.simpleName)
                        .put("input_session", event.inputSession)
                    if (BuildConfig.INPUT_DIAGNOSTICS) {
                        val collected = System.nanoTime()
                        val emitted = event.diagnosticEmittedNanos
                        val produced = event.diagnosticProducedNanos
                        item.put("diagnostic", JSONObject().put("sequence", event.diagnosticSequence)
                            .put("produced_nano_time_ns", produced).put("emitted_nano_time_ns", emitted)
                            .put("collected_nano_time_ns", collected)
                            .put("flow_wait_ns", if (emitted > 0) (collected - emitted).coerceAtLeast(0) else JSONObject.NULL)
                            .put("result_wait_ns", if (produced > 0) (collected - produced).coerceAtLeast(0) else JSONObject.NULL))
                    }
                    when (event) {
                        is FcitxEvent.CommitStringEvent -> item.put("text", event.data.text)
                        is FcitxEvent.InputPanelEvent -> item.put("preedit", event.data.preedit.toString())
                        is FcitxEvent.CandidateListEvent -> item.put("candidates", event.data.candidates.size)
                        is FcitxEvent.PagedCandidateEvent -> item.put("candidates", event.data.candidates.size)
                        else -> Unit
                    }
                    synchronized(events) { if (events.size < 10000) events.add(item) else droppedEventRecords++ }
                }
            }
            report.put("event_diagnostic_clock", "System.nanoTime, only subtract fields with nano_time in their names; not elapsedRealtimeNanos")
                .put("event_diagnostic_semantics", "this test collector, not service delivery; sequence gaps are not lost text; no owner occupancy metric")
            if (!BuildConfig.INPUT_DIAGNOSTICS) missing.put("Existing rime.service/rime.events Trace counters and event diagnostic fields are disabled in this product")
        }
        suspend fun state(): JSONObject = connection.runImmediately {
            JSONObject().put("observed_ns", now()).put("input_session", inputSession).put("accepts_input", acceptsInput)
                .put("is_ready", isReady).put("ime", inputMethodEntryCached.uniqueName)
                .put("schema_icon", inputMethodEntryCached.subMode.icon).put("submode", inputMethodEntryCached.subMode.label)
                .put("preedit", inputPanelCached.preedit.toString()).put("status_action_count", statusAreaActionsCached.size)
        }
        fun structure(): JSONObject = main {
            val view = ime()
            val item = JSONObject().put("observed_ns", now()).put("input_view_identity", identity(view))
                .put("text_keyboard_count", view?.let { descendants(it).filterIsInstance<TextKeyboard>().count() } ?: 0)
                .put("key_view_count", view?.let { descendants(it).filterIsInstance<CustomGestureView>().count() } ?: 0)
                .put("raw_json_identity", identity(TextKeyboard.cachedLayoutJsonMap))
                .put("editor_package", view?.service?.currentInputEditorInfo?.packageName ?: JSONObject.NULL)
                .put("editor_field_id", view?.service?.currentInputEditorInfo?.fieldId ?: JSONObject.NULL)
            runCatching {
                synchronized(TextKeyboard.Companion) {
                    val cache = field(TextKeyboard::class.java, "cachedKeyDefLayouts") as Map<*, *>
                    item.put("layout_cache", JSONObject().put("status", "observed").put("size", cache.size)
                        .put("entries", JSONArray(cache.entries.map { JSONObject().put("key", it.key.toString())
                            .put("identity", identity(it.value)) })))
                }
            }.onFailure { item.put("layout_cache", JSONObject().put("status", "unsupported").put("reason", it.toString())) }
            runCatching {
                val registry = field(Class.forName("org.fcitx.fcitx5.android.input.config.DirectoryObservers"), "shared")!!
                synchronized(field(registry, "lock")!!) {
                    val entries = field(registry, "entries") as Map<*, *>
                    item.put("watchers", JSONObject().put("status", "observed").put("directories", entries.size)
                        .put("subscriptions", entries.values.sumOf { (field(it!!, "listeners") as Collection<*>).size }))
                }
            }.onFailure { item.put("watchers", JSONObject().put("status", "unsupported").put("reason", it.toString())) }
            item
        }
        fun watch(window: Window, label: String) = main { watchOnMain(window, label) }
        private fun watchOnMain(window: Window, label: String) {
            if (windows.containsKey(window)) return
            val previous = window.callback
            val callback = object : Window.Callback by previous {
                override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                    val touch = touches[event.downTime]
                    if (touch != null && event.actionMasked == MotionEvent.ACTION_DOWN) touch.received = now()
                    if (touch != null && event.actionMasked == MotionEvent.ACTION_UP) touch.upReceived = now()
                    if (touch != null && (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_UP)) {
                        // Bounded receipts only; always dispatch to the original callback exactly once.
                        val receipt = if (event.actionMasked == MotionEvent.ACTION_DOWN) touch.downReceipt else touch.upReceipt
                        val validity = try {
                            receipt.capture(event, window, label, touch.target, now())
                            val view = touch.target.view
                            when {
                                !receipt.expectedWindow -> "wrong_window"
                                !receipt.expectedToken -> "window_token_changed"
                                !view.isAttachedToWindow -> "detached"
                                !view.isShown -> "hidden"
                                view.rootView !== window.decorView -> "window_changed"
                                touch.target.labels.none { it.isShown && (it.text.toString().trim().equals(touch.label, true) ||
                                    (touch.label == "你" && it.text.toString().trim().startsWith(touch.label))) } -> "label_changed"
                                !receipt.rawHit || !receipt.localHit -> "coordinate_mismatch"
                                else -> "valid"
                            }
                        } catch (error: Throwable) {
                            touch.observationError = error
                            "observation_incomplete"
                        }
                        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                            touch.hit = validity == "valid"; touch.cachedDownTargetValidity = validity
                        } else {
                            touch.hit = touch.hit && validity == "valid"; touch.cachedUpTargetValidity = validity
                        }
                    }
                    return try { previous.dispatchTouchEvent(event) } finally {
                        if (touch != null && event.actionMasked == MotionEvent.ACTION_UP) {
                            touch.dispatchReturned = now(); touch.done.countDown()
                        }
                    }
                }
            }
            window.callback = callback
            val draw = ViewTreeObserver.OnDrawListener {
                synchronized(draws) {
                    if (draws.size < 5000) draws.add(JSONObject().put("window", label).put("at_ns", now()))
                    else omittedDrawRecords++
                }
            }
            window.decorView.viewTreeObserver.addOnDrawListener(draw)
            val listener = Window.OnFrameMetricsAvailableListener { _, metrics, dropped ->
                val sample = JSONObject().put("window", label).put("observed_ns", now()).put("dropped_reports", dropped)
                    .put("total_ns", metrics.getMetric(FrameMetrics.TOTAL_DURATION))
                    .put("layout_measure_ns", metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION))
                    .put("draw_ns", metrics.getMetric(FrameMetrics.DRAW_DURATION))
                    .put("sync_ns", metrics.getMetric(FrameMetrics.SYNC_DURATION))
                synchronized(frames) { if (frames.size < 5000) frames.add(sample) else droppedFrameRecords++ }
            }
            window.addOnFrameMetricsAvailableListener(listener, Handler(frameThread.looper))
            windows[window] = {
                if (window.callback === callback) window.callback = previous
                if (window.decorView.viewTreeObserver.isAlive) window.decorView.viewTreeObserver.removeOnDrawListener(draw)
                window.removeOnFrameMetricsAvailableListener(listener)
            }
        }
        suspend fun showHost(reorder: Boolean = false) {
            val power = ctx.getSystemService(PowerManager::class.java)
            val keyguard = ctx.getSystemService(KeyguardManager::class.java)
            fun displayState() = JSONObject().put("interactive", power.isInteractive)
                .put("keyguard_locked", keyguard.isKeyguardLocked).put("device_locked", keyguard.isDeviceLocked)
            val cycle = beginShowCycle("BenchHost launch and IME binding", host)
            val record = cycle.record.put("before_display", displayState()).put("reorder", reorder)
            try {
                // A longer screen-off timeout does not wake an already sleeping device.
                // Wake only during preparation; the host keeps its visible window awake.
                if (!power.isInteractive) record.put("wake_output", shell("input keyevent KEYCODE_WAKEUP"))
                await("Interactive display before BenchHost", 5_000) { power.isInteractive }
                if (keyguard.isKeyguardLocked) {
                    check(!keyguard.isKeyguardSecure) { "Unlock the secure keyguard before running the probe" }
                    record.put("dismiss_keyguard_output", shell("wm dismiss-keyguard"))
                    await("Unlocked display before BenchHost", 5_000) { !keyguard.isKeyguardLocked }
                }
                record.put("launch_output", shell("am start -W " + (if (reorder) "--activity-reorder-to-front " else "") + "-n " + host + "/.BenchHost"))
                await("BenchHost IME binding") { main { ime()?.service?.currentInputEditorInfo?.packageName == host && key("n") != null } }
                watch(main { ime()!!.service.window.window!! }, "ime")
                record.put("status", "ready")
            } catch (error: Throwable) {
                record.put("status", "failed").put("error", error.toString())
                throw error
            } finally {
                record.put("finished_ns", now()).put("after_display", displayState())
                record.put("binding", main {
                    val view = ime()
                    JSONObject().put("visible_ime", view != null)
                        .put("editor_package", view?.service?.currentInputEditorInfo?.packageName ?: JSONObject.NULL)
                        .put("n_key_visible", key("n") != null).put("i_key_visible", key("i") != null)
                })
            }
        }
        suspend fun readyChinese() {
            connection.runOnReady { reset(); activateIme("rime"); setCandidatePagingMode(1) }
            await("Prepared schema") { main { key("n") != null && key("i") != null } }
            check(state().getString("schema_icon") == "fcitx-rime:wanxiang") { "candidate-bench schema changed" }
        }
        fun hostDump(): JSONObject {
            shell("am broadcast -n " + host + "/.BenchControl --es command dump")
            return JSONObject(shell("run-as " + host + " cat files/candidate-editor.json"))
        }
        suspend fun visible(name: String, window: Window, predicate: () -> Boolean, action: suspend () -> Unit): JSONObject {
            watch(window, if (window === main { ime()?.service?.window?.window }) "ime" else name)
            val record = JSONObject().put("name", name).put("before_structure", structure()).put("before_state", state())
            stages.put(record)
            val observed = AtomicLong()
            val observerError = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val listener = ViewTreeObserver.OnPreDrawListener {
                if (observed.get() == 0L) try { if (predicate()) observed.compareAndSet(0, now()) }
                catch (error: Throwable) { observerError.set(error) }
                true
            }
            val start = now()
            record.put("request_ns", start)
            main { window.decorView.viewTreeObserver.addOnPreDrawListener(listener) }
            Trace.beginAsyncSection("controlplane." + name, 1)
            try {
                action()
                main { window.decorView.postInvalidateOnAnimation() }
                await(name + " correct content pre-draw") { observerError.get()?.let { throw it }; observed.get() != 0L }
                record.put("correct_content_predraw_ns", observed.get()).put("request_to_observed_predraw_ns", observed.get() - start)
                    .put("after_structure", structure()).put("after_state", state()).put("status", "observed")
                return record
            } catch (error: Throwable) {
                record.put("status", "failed").put("error", error.toString()); throw error
            } finally {
                Trace.endAsyncSection("controlplane." + name, 1)
                main { if (window.decorView.viewTreeObserver.isAlive) window.decorView.viewTreeObserver.removeOnPreDrawListener(listener) }
            }
        }
        fun target(label: String, expectedWindow: Window? = null): Target = main { targetOnMain(label, expectedWindow) }
        private fun targetOnMain(label: String, expectedWindow: Window? = null): Target {
            val input = requireNotNull(ime()) { "Missing active input view" }
            val window = input.service.window.window!!
            check(input.service.inputView === input && (expectedWindow == null || expectedWindow === window))
            val view = requireNotNull(key(label)) { "Missing visible key " + label }
            check(view.isAttachedToWindow && view.rootView === window.decorView) { "Key belongs to a different window" }
            val xy = IntArray(2); view.getLocationOnScreen(xy)
            return Target(view, Rect(xy[0], xy[1], xy[0] + view.width, xy[1] + view.height), window,
                descendants(view).filterIsInstance<AutoScaleTextView>().toList(), input)
        }
        fun tap(label: String, planned: Long): Touch = tapCached(Touch(label, target(label), planned))
        fun tapCached(touch: Touch): Touch {
            val planned = touch.planned
            val target = touch.target
            while (now() < planned) SystemClock.sleep(((planned - now()).coerceAtLeast(0) + 999999) / 1000000)
            val downTime = SystemClock.uptimeMillis()
            check(touches.putIfAbsent(downTime, touch) == null)
            allTouches.add(touch)
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                if (action == MotionEvent.ACTION_UP) {
                    val up = maxOf(planned + 20_000_000L, touch.injected + 20_000_000L)
                    while (now() < up) SystemClock.sleep(((up - now()).coerceAtLeast(0) + 999999) / 1000000)
                }
                val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
                    target.bounds.exactCenterX(), target.bounds.exactCenterY(), 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                if (action == MotionEvent.ACTION_DOWN) touch.injected = now() else touch.released = now()
                try { check(injectMethod!!.invoke(injector, event, 0) as Boolean) { "Injection rejected" } }
                finally { event.recycle() }
                if (action == MotionEvent.ACTION_DOWN) touch.downReturned = now() else touch.upReturned = now()
            }
            return touch
        }
        fun delivered(touch: Touch) {
            check(touch.done.await(30, TimeUnit.SECONDS)) { "Touch dispatch missing: " + touch.label }
            validateDelivered(touch)
        }
        fun validateDelivered(touch: Touch) {
            check(touch.hit && touch.received > 0 && touch.upReceived >= touch.received &&
                touch.dispatchReturned >= touch.upReceived && touch.released - touch.injected >= 20_000_000L) {
                "Invalid touch: " + touch.json()
            }
        }
        fun eventSnapshot(): List<JSONObject> = synchronized(events) { events.toList() }
        suspend fun typeNi(name: String, appEditor: EditText? = null): JSONObject {
            val before = if (appEditor == null) hostDump().getString("text") else main { appEditor.text.toString() }
            val stage = JSONObject().put("name", name).put("before_structure", structure()).put("before_state", state())
            stages.put(stage)
            val preparation = cacheLetters(name, stage)
            finishInputPreparation(preparation)
            val planned = now() + 30_000_000L
            val firstTouch = Touch("n", preparation.targets.getValue("n"), planned)
            if (preparation.cycle.firstTouch == null) preparation.cycle.firstTouch = firstTouch
            val n = tapCached(firstTouch)
            val i = tapCached(Touch("i", preparation.targets.getValue("i"), planned + 100_000_000L))
            val dispatchDeadline = now() + 30_000_000_000L
            for (touch in listOf(n, i)) check(touch.done.await((dispatchDeadline - now()).coerceAtLeast(0L), TimeUnit.NANOSECONDS)) {
                "Touch dispatch missing: " + touch.json()
            }
            // Keep both real UP receipts before classifying a wrong-window first key.
            validateDelivered(n); validateDelivered(i)
            await("ni publication") { eventSnapshot().any { it.optString("preedit") == "ni" && it.getLong("at_ns") >= planned } }
            val ni = eventSnapshot().first { it.optString("preedit") == "ni" && it.getLong("at_ns") >= planned }.getLong("at_ns")
            val visible = visible(name + "-candidate", main { ime()!!.service.window.window!! }, { key("你") != null }) { }
            val select = tap("你", now() + 10_000_000L); delivered(select)
            await("One candidate commit") { eventSnapshot().any { it.optString("text") == "你" && it.getLong("at_ns") >= select.injected } }
            val commits = eventSnapshot().filter { it.optString("type") == "CommitStringEvent" && it.getLong("at_ns") >= select.injected }
            check(commits.size == 1 && commits.single().optString("text") == "你") { "Unexpected commit sequence" }
            val commit = commits.single().getLong("at_ns")
            if (preparation.cycle.firstTouch === firstTouch) preparation.cycle.firstCommit = commit
            if (appEditor != null) {
                await("App editor text") { main { appEditor.text.toString() == before + "你" } }
                stage.put("editor_text", main { appEditor.text.toString() })
            } else {
                var dump = hostDump()
                await("BenchHost text and draw") {
                    dump = hostDump()
                    dump.getString("text") == before + "你" && dump.getJSONArray("draws").let { rows ->
                        (0 until rows.length()).any { rows.getJSONObject(it).optString("text") == before + "你" }
                    }
                }
                stage.put("editor", dump)
            }
            return stage.put("status", "observed").put("n", n.json()).put("i", i.json()).put("select", select.json())
                .put("ni_collected_ns", ni).put("commit_collected_ns", commit)
                .put("candidate_observed_predraw_ns", visible.getLong("correct_content_predraw_ns"))
                .put("after_state", state()).put("after_structure", structure())
        }
        suspend fun close() {
            var failure: Throwable? = null
            suspend fun finish(label: String, action: suspend () -> Unit) {
                try { action() } catch (error: Throwable) {
                    recoveries.put(JSONObject().put("step", label).put("status", "failed").put("error", error.toString()))
                    if (failure == null) failure = error else failure!!.addSuppressed(error)
                }
            }
            finish("event collector") { collector?.cancelAndJoin() }
            for (remove in main { windows.values.toList().asReversed() }) finish("window observers") { main { remove() } }
            main { windows.clear() }
            finish("shell identity") { if (shellIdentityAdopted) ins.uiAutomation.dropShellPermissionIdentity() }
            finish("frame thread") { frameThread.quitSafely(); frameThread.join(5000); check(!frameThread.isAlive) }
            finish("daemon connection") { FcitxDaemon.disconnect(javaClass.name + ":" + scenario) }
            showCycles.forEach { cycle ->
                val touch = cycle.firstTouch
                val started = cycle.record.getLong("started_ns")
                cycle.record.put("first_key_planned_ns", touch?.planned ?: JSONObject.NULL)
                    .put("first_key_injected_ns", touch?.injected?.takeIf { it > 0L } ?: JSONObject.NULL)
                    .put("first_key_dispatch_ns", touch?.received?.takeIf { it > 0L } ?: JSONObject.NULL)
                    .put("first_commit_ns", cycle.firstCommit.takeIf { it > 0L } ?: JSONObject.NULL)
                    .put("show_to_first_key_ns", touch?.injected?.takeIf { it > 0L }?.minus(started) ?: JSONObject.NULL)
                    .put("show_to_first_commit_ns", cycle.firstCommit.takeIf { it > 0L }?.minus(started) ?: JSONObject.NULL)
            }
            val captured = eventSnapshot()
            val counts = JSONObject()
            captured.groupingBy { it.getString("type") }.eachCount().forEach { (name, count) -> counts.put(name, count) }
            val sequences = captured.mapNotNull { it.optJSONObject("diagnostic")?.optLong("sequence")?.takeIf { value -> value > 0L } }
            report.put("event_diagnostics", JSONObject().put("status", if (BuildConfig.INPUT_DIAGNOSTICS) "observed" else "disabled")
                .put("sequenced_event_count", if (BuildConfig.INPUT_DIAGNOSTICS) sequences.size else JSONObject.NULL)
                .put("collector_sequence_gaps", if (BuildConfig.INPUT_DIAGNOSTICS) sequences.zipWithNext().sumOf { (before, after) ->
                    (after - before - 1L).coerceAtLeast(0) } else JSONObject.NULL))
            report.put("events", JSONArray(captured)).put("event_counts", counts)
                .put("touches", JSONArray(allTouches.map { it.json() }))
                .put("frames", JSONArray(synchronized(frames) { frames.toList() }))
                .put("draws", JSONArray(synchronized(draws) { draws.toList() }))
                .put("omitted_event_records", droppedEventRecords).put("omitted_frame_records", droppedFrameRecords)
                .put("omitted_draw_records", omittedDrawRecords)
            failure?.let { throw it }
        }
    }

    private suspend fun exercise(name: String, block: suspend Probe.() -> Unit): Unit = coroutineScope {
        val probe = Probe(name, this)
        var failure: Throwable? = null
        try {
            probe.start(); probe.block()
            probe.report.put("status", if (probe.report.optString("concurrency_coverage") == "incomplete" ||
                probe.report.optString("public_admission_coverage") == "unknown" ||
                probe.report.optString("input_preparation_coverage") == "incomplete") "incomplete" else "complete")
        }
        catch (error: Throwable) { failure = error; probe.report.put("error", error.toString()) }
        finally {
            withContext(NonCancellable) {
                for ((label, restore) in probe.cleanup.asReversed()) {
                    try { restore(); probe.recoveries.put(JSONObject().put("step", label).put("status", "restored")) }
                    catch (error: Throwable) {
                        probe.recoveries.put(JSONObject().put("step", label).put("status", "failed").put("error", error.toString()))
                        if (failure == null) failure = error else failure!!.addSuppressed(error)
                    }
                }
                try { probe.close() } catch (error: Throwable) { if (failure == null) failure = error else failure!!.addSuppressed(error) }
                if (failure != null) probe.report.put("status",
                    if (failure is PreparationIncomplete && failure!!.suppressed.isEmpty()) "incomplete" else "failed")
                    .put("error", failure.toString())
                probe.report.put("stages", probe.stages).put("missing_coverage", probe.missing).put("recovery", probe.recoveries)
                    .put("recovery_complete", (0 until probe.recoveries.length()).all { probe.recoveries.getJSONObject(it).getString("status") == "restored" })
                    .put("finished_ns", now())
                // Never overwrite earlier evidence, including a failed precondition on duplicate runId.
                if (!probe.reportFile.exists()) {
                    probe.reportFile.writeText(probe.report.toString(2))
                    ins.sendStatus(0, Bundle().apply { putString("controlPlaneReport", probe.reportFile.name) })
                }
            }
        }
        failure?.let { throw it }
    }

    private fun layout(marker: String, schemaMarker: String = marker): String {
        fun rows(tag: String): JSONArray = JSONArray().put(JSONArray()
            .put(JSONObject().put("type", "AlphabetKey").put("main", "n").put("alt", "N").put("weight", 0.35))
            .put(JSONObject().put("type", "AlphabetKey").put("main", "i").put("alt", "I").put("weight", 0.35))
            .put(JSONObject().put("type", "PlaceholderKey").put("main", tag).put("weight", 0.3)))
            .put(JSONArray().put(JSONObject().put("type", "BackspaceKey").put("weight", 0.3))
                .put(JSONObject().put("type", "SpaceKey").put("weight", 0.4))
                .put(JSONObject().put("type", "ReturnKey").put("weight", 0.3)))
        return JSONObject().put("default", rows(marker)).put("rime", JSONObject()
            .put("default", rows(marker)).put("wanxiang", rows(schemaMarker))).toString() + "\n"
    }
    private inner class LayoutFixture(probe: Probe, schemaMarker: String? = null) {
        val a = "control-plane-a-" + UUID.randomUUID()
        val b = "control-plane-b-" + UUID.randomUUID()
        val fileA = requireNotNull(UserConfigFiles.textKeyboardLayoutJson(a))
        val fileB = requireNotNull(UserConfigFiles.textKeyboardLayoutJson(b))
        val queries = AtomicInteger()
        val callbacks = AtomicInteger()
        val callbackTimes = Collections.synchronizedList(mutableListOf<Long>())
        val prefs = AppPrefs.getInstance().keyboard.textKeyboardLayoutProfile
        init {
            check(!fileA.exists() && !fileB.exists())
            val previous = main { prefs.getValue() }
            val provider = ConfigProviders.provider
            val callback: () -> Unit = { callbacks.incrementAndGet(); callbackTimes.add(now()); Unit }
            @Suppress("UNCHECKED_CAST")
            val listeners = field(ConfigProviders, "textLayoutListeners") as MutableSet<() -> Unit>
            probe.restore("layout files, provider, preference and own listener") {
                main {
                    synchronized(ConfigProviders) { listeners.remove(callback) }
                    prefs.setValue(previous); ConfigProviders.provider = provider
                }
                val removedA = !fileA.exists() || fileA.delete()
                val removedB = !fileB.exists() || fileB.delete()
                check(removedA && removedB) { "Cannot remove test-owned layouts" }
            }
            fileA.parentFile!!.mkdirs()
            fileA.writeText(layout("A", schemaMarker ?: "A")); fileB.writeText(layout("B", schemaMarker ?: "B"))
            main {
                ConfigProviders.provider = object : ConfigProvider by provider {
                    override fun textKeyboardLayoutJson(): kotlinx.serialization.json.JsonObject? = null
                    override fun textKeyboardLayoutFile(): File? {
                        queries.incrementAndGet()
                        return when (prefs.getValue()) { a -> fileA; b -> fileB; else -> provider.textKeyboardLayoutFile() }
                    }
                }
                ConfigProviders.addTextKeyboardLayoutListener(callback)
                prefs.setValue(a)
            }
        }
        fun counters() = JSONObject().put("provider_file_queries", queries.get()).put("layout_callbacks", callbacks.get())
            .put("callback_times_ns", JSONArray(synchronized(callbackTimes) { callbackTimes.toList() }))
    }

    @Test fun configThemeLayoutChanges(): Unit = runBlocking {
        exercise("configThemeLayoutChanges") {
            val fixture = LayoutFixture(this)
            val themePrefs = ThemeManager.prefs
            val previousTheme = main { themePrefs.normalModeTheme.getValue() }
            val previousFollow = main { themePrefs.followSystemDayNightTheme.getValue() }
            val themeCallbacks = AtomicInteger()
            val themeTimes = Collections.synchronizedList(mutableListOf<Long>())
            val themeListener = ThemeManager.OnThemeChangeListener { themeCallbacks.incrementAndGet(); themeTimes.add(now()) }
            restore("theme listener") { main { ThemeManager.removeOnChangedListener(themeListener) } }
            main { ThemeManager.addOnChangedListener(themeListener) }
            restore("theme selection") { main {
                themePrefs.normalModeTheme.setValue(previousTheme); themePrefs.followSystemDayNightTheme.setValue(previousFollow)
            } }
            main { themePrefs.followSystemDayNightTheme.setValue(false); ThemeManager.setNormalModeTheme(ThemePreset.PixelLight) }
            showHost(); readyChinese()
            await("Test file layout") { main { ime()?.let { root -> descendants(root).filterIsInstance<TextView>().any { it.isShown && it.text.toString() == "A" } } == true } }
            fun marker(value: String): Boolean = ime()?.let { root -> descendants(root).filterIsInstance<TextView>()
                .any { it.isShown && it.text.toString() == value } } == true
            fun window() = main { ime()!!.service.window.window!! }
            typeNi("configuration-baseline")
            visible("no-change", window(), { marker("A") }) { }.put("counters", fixture.counters())
            val temporary = File(fixture.fileA.parentFile, fixture.fileA.name + ".pending")
            restore("unpublished layout temporary file") { if (temporary.exists()) check(temporary.delete()) }
            visible("layout-atomic-replace", window(), { marker("C") }) {
                temporary.writeText(layout("C"))
                check(temporary.renameTo(fixture.fileA)) { "Atomic layout publication failed" }
            }.put("counters", fixture.counters())
            typeNi("after-layout-file")
            visible("layout-profile-switch", window(), { marker("B") }) { main { fixture.prefs.setValue(fixture.b) } }
                .put("counters", fixture.counters())
            typeNi("after-layout-profile")
            visible("theme-switch", window(), { ime()?.theme?.name == ThemePreset.PixelDark.name && marker("B") }) {
                main { ThemeManager.setNormalModeTheme(ThemePreset.PixelDark) }
            }.put("counters", fixture.counters()).put("theme_callback_count", themeCallbacks.get())
                .put("theme_callback_times_ns", JSONArray(synchronized(themeTimes) { themeTimes.toList() }))
            typeNi("after-theme")
            report.put("coverage", JSONArray(listOf("file watcher atomic rename", "profile preference target change",
                "theme application", "first input after each change", "no-change redraw control")))
            missing.put("Bound custom font/icon content replacement is not exercised by builtin light/dark themes")
        }
    }

    @Test fun profileImportWhileTyping(): Unit = runBlocking {
        exercise("profileImportWhileTyping") {
            showHost(); readyChinese(); typeNi("before-import")
            val beforeProfiles = paths(connection.profiles())
            val directory = File(ctx.cacheDir, "control-plane-import-" + UUID.randomUUID()).apply { check(mkdirs()) }
            val archiveDirectory = File(ctx.cacheDir, "rime-import").apply { mkdirs() }
            val archive = File(archiveDirectory, directory.name + ".zip")
            restore("original profile, test import registration and test directories") {
                withTimeout(240_000) {
                    connection.runOnReady { setAddonSubConfig("rime", "profile-manager", RawConfig(arrayOf(
                        RawConfig("Action", "switch"), RawConfig("Name", "candidate-bench")))) }
                    val current = connection.profiles()
                    check(current["Current"].value == "candidate-bench")
                    paths(current).filter { (name, path) -> name !in beforeProfiles &&
                        File(path).canonicalPath.startsWith(directory.canonicalPath + File.separator) }.keys.forEach { name ->
                        connection.runOnReady { setAddonSubConfig("rime", "profile-manager", RawConfig(arrayOf(
                            RawConfig("Action", "delete"), RawConfig("Name", name)))) }
                    }
                    check(paths(connection.profiles()) == beforeProfiles) { "Profile registrations not restored; retain evidence directory" }
                    check(directory.deleteRecursively()); check(!archive.exists() || archive.delete())
                }
            }
            val assets = ins.context.assets.list("smoke").orEmpty().sorted()
            require(assets.containsAll(listOf("default.yaml", "direct_smoke.dict.yaml", "direct_smoke.schema.yaml"))) {
                "Build overlay with the existing androidTest smoke assets"
            }
            val payloadSeed = 20261208L
            val payloadEntryBytes = 4 * 1024 * 1024
            val payloadNames = List(32) { "p0_payload/" + it.toString().padStart(3, '0') + ".bin" }
            val payloadBytes = payloadNames.size * payloadEntryBytes.toLong()
            report.put("import_workload", "synthetic-import-io").put("import_payload_seed", payloadSeed)
                .put("import_payload_random", "java.util.Random.nextBytes").put("import_payload_bytes", payloadBytes)
                .put("import_payload_entry_bytes", payloadEntryBytes).put("import_payload_entry_count", payloadNames.size)
                .put("import_archive_entry_count", assets.size + payloadNames.size)
                .put("import_zip_method", "DEFLATED").put("import_zip_level", 1).put("import_zip_entry_time_ms", 0)
                .put("import_workload_semantics", "smoke schema plus fixed synthetic I/O payload; not the full Wanxiang fixture")
            // Prepare and hash before the API interval. Keep the production 512MiB limit unchanged.
            require(directory.usableSpace >= payloadBytes * 3 + 32L * 1024 * 1024) { "Insufficient space for the fixed import payload" }
            report.put("import_archive_prepare_started_ns", now())
            val random = Random(payloadSeed)
            val buffer = ByteArray(64 * 1024)
            var smokeBytes = 0L
            ZipOutputStream(archive.outputStream().buffered()).use { zip ->
                zip.setLevel(1)
                assets.forEach { name ->
                    zip.putNextEntry(ZipEntry(name).apply { time = 0 })
                    ins.context.assets.open("smoke/" + name).use { smokeBytes += it.copyTo(zip) }; zip.closeEntry()
                }
                payloadNames.forEach { name ->
                    zip.putNextEntry(ZipEntry(name).apply { time = 0 })
                    repeat(payloadEntryBytes / buffer.size) { random.nextBytes(buffer); zip.write(buffer) }
                    zip.closeEntry()
                }
            }
            check(payloadBytes + smokeBytes <= 512L * 1024 * 1024)
            report.put("import_archive_sha256", hash(archive)).put("import_archive_bytes", archive.length())
                .put("import_archive_uncompressed_bytes", payloadBytes + smokeBytes)
                .put("import_archive_prepare_completed_ns", now())
                .put("import_archive_prepare_semantics", "generation and hash finish before import API and scheduled touches")
            val stage = JSONObject().put("name", "import-api-with-touch").put("before_state", state()).put("before_structure", structure())
                .put("expected_touch_count", 12).put("planned_interval_ns", 100_000_000L).put("first_touch_offset_ns", 10_000_000L)
                .put("payload_verification", "not-reached").put("status", "failed")
                .put("overlap_semantics", "DOWN timestamp within API request/completion; no stage or owner interval")
            stages.put(stage)
            val started = AtomicLong(); val finished = AtomicLong()
            val plannedTouches = mutableListOf<Touch>()
            val touchFailures = JSONArray()
            stage.put("touch_failures", touchFailures)
            val visibleSamples = JSONArray()
            val preparation = cacheLetters("import-api-with-touch", stage)
            val targets = preparation.targets
            val measuredWindow = targets.getValue("n").expectedWindow
            stage.put("cached_window_identity", identity(measuredWindow))
                .put("target_policy", "cache n/i and original window before import; never reacquire or resend after invalidation")
            val contentListener = ViewTreeObserver.OnPreDrawListener {
                if (visibleSamples.length() < 240) {
                    val root = ime()
                    visibleSamples.put(JSONObject().put("at_ns", now()).put("input_view_identity", identity(root))
                        .put("visible_labels", JSONArray(root?.let { view -> descendants(view)
                            .filterIsInstance<AutoScaleTextView>().filter { it.isShown }.map { it.text.toString() }.take(32).toList() } ?: emptyList<String>())))
                }
                true
            }
            restore("import content observer") { main {
                if (measuredWindow.decorView.viewTreeObserver.isAlive) measuredWindow.decorView.viewTreeObserver.removeOnPreDrawListener(contentListener)
            } }
            stage.put("visible_samples", visibleSamples).put("visible_sample_limit", 240)
                .put("visible_sampling_semantics", "bounded content snapshots on pre-draw during import/taps; observer overhead is included")
            finishInputPreparation(preparation) {
                measuredWindow.decorView.viewTreeObserver.addOnPreDrawListener(contentListener)
            }
            missing.put("Maintenance admission changes may reject taps; these events alone cannot classify missing commits as lost text")
            var touchFailure: Throwable? = null
            fun recordTouchFailure(error: Throwable) {
                touchFailures.put(error.toString())
                if (touchFailure == null) touchFailure = error else touchFailure!!.addSuppressed(error)
            }
            var failed = false
            try {
                coroutineScope {
                    val apiStarted = CompletableDeferred<Long>()
                    val import = async(Dispatchers.Default) {
                        started.set(now()); Trace.beginAsyncSection("controlplane.import-api", 2)
                        apiStarted.complete(started.get())
                        try { withTimeout(240_000) { connection.runOnReady {
                            setAddonSubConfig("rime", "import-profile", RawConfig(arrayOf(
                                RawConfig("Archive", archive.absolutePath), RawConfig("Destination", directory.absolutePath))))
                        } } } finally { finished.set(now()); Trace.endAsyncSection("controlplane.import-api", 2) }
                    }
                    val plan = apiStarted.await() + 10_000_000L
                    repeat(12) { index ->
                        val label = if (index % 2 == 0) "n" else "i"
                        plannedTouches += Touch(label, targets.getValue(label), plan + index * 100_000_000L)
                    }
                    // No main-thread lookup or dispatch acknowledgement gates this absolute schedule.
                    for (touch in plannedTouches) {
                        try { tapCached(touch) } catch (error: Throwable) {
                            if (error is CancellationException) throw error
                            recordTouchFailure(error); break
                        }
                    }
                    // Bound the whole dispatch wait, including a window replaced during the import.
                    val dispatchDeadline = now() + 30_000_000_000L
                    for (touch in plannedTouches.filter { it.injected > 0L }) {
                        try {
                            check(touch.done.await((dispatchDeadline - now()).coerceAtLeast(0L), TimeUnit.NANOSECONDS)) {
                                "Touch dispatch missing: " + touch.json()
                            }
                            delivered(touch)
                        } catch (error: Throwable) {
                            if (error is CancellationException) throw error
                            recordTouchFailure(error)
                        }
                    }
                    import.await()
                }
                main { measuredWindow.decorView.viewTreeObserver.removeOnPreDrawListener(contentListener) }
                val imported = connection.profiles()
                val importedName = imported["Current"].value
                check(importedName !in beforeProfiles) { "Import did not select a new profile" }
                val importedDirectory = File(paths(imported).getValue(importedName)).canonicalFile
                check(importedDirectory.path.startsWith(directory.canonicalPath + File.separator))
                var verifiedBytes = 0L
                payloadNames.forEach { name ->
                    val file = File(importedDirectory, name)
                    check(file.isFile && file.length() == payloadEntryBytes.toLong()) { "Imported payload missing or truncated: " + name }
                    verifiedBytes += file.length()
                }
                check(verifiedBytes == payloadBytes)
                stage.put("imported_profile", importedName).put("imported_directory", importedDirectory.path)
                    .put("payload_verification", "complete").put("payload_verified_entries", payloadNames.size)
                    .put("payload_verified_bytes", verifiedBytes)
                    .put("after_state", state()).put("after_structure", structure()).put("editor_after_import", hostDump())
                touchFailure?.let { throw it }
            } catch (error: Throwable) {
                failed = true
                stage.put("error", error.toString())
                throw error
            } finally {
                val request = started.get(); val completed = finished.get()
                fun inApi(at: Long) = request > 0L && completed >= request && at >= request && at <= completed
                fun valid(touch: Touch) = touch.injected > 0L && touch.done.count == 0L && touch.hit && touch.received > 0L &&
                    touch.upReceived >= touch.received && touch.dispatchReturned >= touch.upReceived &&
                    touch.released - touch.injected >= 20_000_000L
                val injectedOverlap = plannedTouches.count { inApi(it.injected) }
                val dispatchOverlap = plannedTouches.count { inApi(it.received) }
                val validDispatchOverlap = plannedTouches.count { valid(it) && inApi(it.received) }
                stage.put("request_ns", request).put("completed_ns", completed)
                    .put("touch_api_overlap_count", injectedOverlap).put("touch_inject_api_overlap_count", injectedOverlap)
                    .put("touch_dispatch_api_overlap_count", dispatchOverlap)
                    .put("touch_valid_dispatch_api_overlap_count", validDispatchOverlap)
                    .put("injected_touch_count", plannedTouches.count { it.injected > 0L })
                    .put("valid_touch_count", plannedTouches.count { valid(it) })
                    .put("scheduled_touches", JSONArray(plannedTouches.map { it.json() }))
                    .put("status", if (failed) "failed" else if (validDispatchOverlap > 0) "observed" else "incomplete")
                report.put("concurrency_coverage", if (validDispatchOverlap > 0) "api-overlap-observed" else "incomplete")
                if (validDispatchOverlap == 0) missing.put("No valid window-delivered touch DOWN inside import API interval; injection overlap alone is insufficient")
            }
            connection.runOnReady { reset(); setAddonSubConfig("rime", "profile-manager", RawConfig(arrayOf(
                RawConfig("Action", "switch"), RawConfig("Name", "candidate-bench")))) }
            showHost(true); readyChinese()
            typeNi("after-import-restored").put("import_completed_ns", finished.get())
            report.put("coverage", JSONArray(listOf("real public import-profile with fixed synthetic I/O payload", "twelve scheduled cached n/i taps",
                "bounded IME content pre-draw observations during import", "restored-profile input")))
        }
    }

    @Test fun settingsPreviewAndApplicationRoundTrip(): Unit = runBlocking {
        exercise("settingsPreviewAndApplicationRoundTrip") {
            val fixture = LayoutFixture(this, schemaMarker = "W")
            val preference = AppPrefs.getInstance().keyboard.useSingleRimeSession
            val previous = main { preference.getValue() }
            restore("single-session preference") { main { preference.setValue(previous) } }
            main { preference.setValue(true) }
            showHost(); readyChinese(); typeNi("before-settings")
            val retainedText = hostDump().getString("text")
            val launchAt = now()
            val activity = ins.startActivitySync(Intent(ctx, MainActivity::class.java).setAction(Intent.ACTION_RUN)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(MainActivity.EXTRA_SETTINGS_ROUTE, SettingsRoute.Index)) as MainActivity
            restore("settings activity") { main { activity.finish() } }
            val navigation = main { activity.supportFragmentManager.fragments.filterIsInstance<NavHostFragment>().single() }
            visible("settings-index", activity.window, { activity.window.decorView.isShown }) { }
                .put("activity_launch_request_ns", launchAt)
            suspend fun page(route: SettingsRoute, expected: String) {
                visible(expected, activity.window, {
                    val fragment = navigation.childFragmentManager.primaryNavigationFragment
                    val loadedPreferences = fragment !is androidx.preference.PreferenceFragmentCompat ||
                        ((fragment.preferenceScreen?.preferenceCount ?: 0) > 0 &&
                            (expected != "InputMethodConfigFragment" || fragment.findPreference<androidx.preference.Preference>(
                                AppPrefs.getInstance().keyboard.useSingleRimeSession.key) != null))
                    fragment?.javaClass?.simpleName == expected && fragment.view?.isShown == true && loadedPreferences
                }) { main { navigation.navController.navigate(route) } }
            }
            page(SettingsRoute.InputMethodConfig("Rime", "rime"), "InputMethodConfigFragment")
            page(SettingsRoute.Theme, "ThemeFragment")
            page(SettingsRoute.VirtualKeyboard, "KeyboardSettingsFragment")
            val editorLaunchAt = now()
            val editor = ins.startActivitySync(Intent(ctx, TextKeyboardLayoutEditorActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(TextKeyboardLayoutEditorActivity.EXTRA_INITIAL_PROFILE, fixture.a)
                .putExtra(TextKeyboardLayoutEditorActivity.EXTRA_INITIAL_LAYOUT, "rime")) as TextKeyboardLayoutEditorActivity
            restore("layout editor activity") { main { editor.finish() } }
            visible("layout-editor-loaded", editor.window, {
                field(editor, "stateLoaded") == true && descendants(editor.window.decorView)
                    .filterIsInstance<TextKeyboard>().any { it.isShown && it.width > 0 && it.height > 0 }
            }) { }.put("activity_launch_request_ns", editorLaunchAt)
            val spinner = main { field(editor, "subModeSpinner") as Spinner }
            @Suppress("UNCHECKED_CAST")
            val choices = main { (field(editor, "subModeSpinnerSelectionMap") as List<String?>).toList() }
            check(choices.size >= 2 && choices.any { it == null }) { "Missing real default/schema selector" }
            val initial = main { spinner.selectedItemPosition }
            val schemaLabel = state().getString("submode")
            val nameToId = main { field(field(editor, "subModeManager")!!, "nameToIdMap") as Map<*, *> }
            val schemaChoice = choices.indexOfFirst { it != null && (it == "wanxiang" || it == schemaLabel || nameToId[it] == "wanxiang") }
            check(schemaChoice > 0) { "Missing wanxiang selector: " + choices }
            val next = if (initial == schemaChoice) 0 else schemaChoice
            val expectedMarker = if (next == 0) "A" else "W"
            val rawBefore = main { TextKeyboard.cachedLayoutJsonMap }
            val previewBefore = main { field(field(editor, "previewManager")!!, "previewKeyboard") }
            visible("submode-preview-selection", editor.window, {
                spinner.selectedItemPosition == next && field(editor, "previewSubModeLabel") == choices[next] &&
                    field(field(editor, "previewManager")!!, "previewKeyboard") !== previewBefore &&
                    descendants(editor.window.decorView).filterIsInstance<TextKeyboard>().any { keyboard ->
                        keyboard.isShown && descendants(keyboard).filterIsInstance<TextView>().any { it.isShown && it.text.toString() == expectedMarker }
                    }
            }) { main { spinner.setSelection(next) } }.put("selection", choices[next] ?: "default").put("expected_visible_marker", expectedMarker)
                .put("preview_before_identity", identity(previewBefore))
                .put("preview_after_identity", identity(main { field(field(editor, "previewManager")!!, "previewKeyboard") }))
            val sameRaw = main { TextKeyboard.cachedLayoutJsonMap === rawBefore }
            report.put("preview_preserved_runtime_raw_json", sameRaw)
            check(sameRaw) { "Preview changed the live layout JSON cache" }
            main { editor.finish(); activity.finish() }
            // Register before launch; never replace any listener owned by the application.
            val editorCycle = beginShowCycle("Second-package editor launch and IME binding", ctx.packageName)
            val display = ImeDisplayPreparation(editorCycle.record.getLong("started_ns"))
            val application = ctx.applicationContext as Application
            val displayEvidence = JSONObject().put("launch_requested_ns", display.launchRequested)
            report.put("second_editor_display", displayEvidence)
            restore("test-owned public Insets observer") { main {
                try {
                    val finalObservation = display.result()
                    displayEvidence.put("final_observation", finalObservation)
                    if (finalObservation.getString("status") == "unknown") {
                        if (report.optString("public_admission_coverage") != "unknown") missing.put("Public show-cycle coverage became unknown; see final_observation")
                        report.put("public_admission_coverage", "unknown")
                        if (report.optString("status") == "complete") report.put("status", "incomplete")
                    }
                }
                finally { application.unregisterActivityLifecycleCallbacks(display); display.close() }
            } }
            main { application.registerActivityLifecycleCallbacks(display) }
            // A real editable field in a second package establishes an Android input binding.
            val app = ins.startActivitySync(Intent(ctx, RimeImportActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as RimeImportActivity
            val returnEvidence = JSONObject()
                .put("policy", "single_explicit_reorder_keep_editor_until_cleanup_v1")
                .put("editor_finish_phase", "finally_cleanup")
                .put("return_request_ns", JSONObject.NULL).put("show_host_returned_ns", JSONObject.NULL)
                .put("editor_finish_call_started_ns", JSONObject.NULL).put("editor_finish_call_finished_ns", JSONObject.NULL)
            report.put("application_return", returnEvidence)
            restore("app editor activity") { main {
                returnEvidence.put("editor_finish_call_started_ns", now())
                    .put("editor_finishing_before_cleanup", app.isFinishing).put("editor_destroyed_before_cleanup", app.isDestroyed)
                try { app.finish() }
                finally {
                    // finish() returning is not evidence that Activity destruction has completed.
                    returnEvidence.put("editor_finish_call_finished_ns", now())
                        .put("editor_destroyed_after_finish_call", app.isDestroyed)
                }
            } }
            val input = app.findViewById<EditText>(R.id.direct_rime_test_editor)
            val appEdits = JSONArray(); val appDraws = JSONArray()
            val textWatcher = object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) { appEdits.put(JSONObject().put("at_ns", now()).put("text", s.toString())) }
            }
            val appDraw = ViewTreeObserver.OnDrawListener {
                if (appDraws.length() < 2000) appDraws.put(JSONObject().put("at_ns", now()).put("text", input.text.toString()))
            }
            restore("app editor observers") { main {
                input.removeTextChangedListener(textWatcher)
                if (input.viewTreeObserver.isAlive) input.viewTreeObserver.removeOnDrawListener(appDraw)
            } }
            await("App editor window focus") { main { input.isShown && app.hasWindowFocus() } }
            main {
                input.addTextChangedListener(textWatcher); input.viewTreeObserver.addOnDrawListener(appDraw)
                input.requestFocus()
                display.beforeShow(app)
                (ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                    .showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
            }
            await("Actual app editor binding and observed public display state") { main {
                val editor = ime()?.service?.currentInputEditorInfo
                editor != null && editor.packageName == ctx.packageName && editor.fieldId == input.id && key("n") != null && display.canAttempt()
            } }
            main { display.markAttempt(); displayEvidence.put("at_admission", display.result()) }
            val publicAdmission = displayEvidence.getJSONObject("at_admission").getString("status")
            report.put("public_admission_coverage", publicAdmission)
            if (publicAdmission == "unknown") missing.put("Second-editor public show-cycle observation is unknown; real first-key routing remains a separate observation")
            missing.put("Public Insets observation is not proof of InputDispatcher window mapping; actual first-key window is validated separately")
            watch(main { ime()!!.service.window.window!! }, "ime"); watch(app.window, "app-editor")
            val stateInApp = state()
            check(stateInApp.getString("schema_icon") == "fcitx-rime:wanxiang")
            typeNi("second-package-editor", input)
            await("App editor correct-text draw") { main {
                (0 until appDraws.length()).any { appDraws.getJSONObject(it).optString("text") == input.text.toString() &&
                    appDraws.getJSONObject(it).optString("text").endsWith("你") }
            } }
            // Switch tasks once; the background editor is finished by the registered cleanup.
            val returnAt = now()
            returnEvidence.put("return_request_ns", returnAt)
            showHost(true)
            returnEvidence.put("show_host_returned_ns", now())
            check(hostDump().getString("text") == retainedText) { "BenchHost was recreated or modified during application round trip" }
            check(state().getString("schema_icon") == "fcitx-rime:wanxiang")
            typeNi("after-application-return").put("return_request_ns", returnAt)
            report.put("app_editor_edits", main { JSONArray(appEdits.toString()) })
                .put("app_editor_draws", main { JSONArray(appDraws.toString()) })
                .put("coverage", JSONArray(listOf("actual settings routes", "editor load", "real SubMode selection callback",
                    "KeyboardPreviewManager rebuild", "two package input bindings", "same BenchHost text after return")))
            missing.put("Single-session=false control and native session ID are not measured; this workload tests the enabled policy only")
        }
    }
}
