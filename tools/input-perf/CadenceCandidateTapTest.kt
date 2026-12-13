/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.core

import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.*
import android.view.inspector.WindowInspector
import androidx.recyclerview.widget.RecyclerView
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.input.candidates.CandidateViewHolder
import org.fcitx.fcitx5.android.daemon.FcitxDaemon
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.input.candidates.floating.FloatingCandidatesMode
import org.fcitx.fcitx5.android.input.AutoScaleTextView
import org.fcitx.fcitx5.android.input.BaseInputView
import org.fcitx.fcitx5.android.input.keyboard.CustomGestureView
import org.fcitx.fcitx5.android.input.keyboard.KeyView
import org.fcitx.fcitx5.android.input.keyboard.TextKeyboard
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.zip.ZipInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The identical, instrumentation-only harness is built against both original products. */
class CandidateTapTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private fun now() = SystemClock.elapsedRealtimeNanos()
    private fun shell(command: String) = ins.uiAutomation.executeShellCommand(command).use {
        java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim()
    }
    private suspend fun FcitxAPI.profiles(): RawConfig = getAddonSubConfig("rime", "profile-manager").let { it.findByName("cfg") ?: it }
    private fun <T> main(block: () -> T): T {
        var result: T? = null
        var failure: Throwable? = null
        ins.runOnMainSync { try { result = block() } catch (error: Throwable) { failure = error } }
        failure?.let { throw it }
        @Suppress("UNCHECKED_CAST") return result as T
    }
    private suspend fun <T : Any> awaitResult(message: String, action: suspend () -> T): T =
        withTimeoutOrNull(60_000) { action() }
            ?: error("Timed out after 60000 ms waiting for " + message)
    private suspend fun await(message: String, condition: () -> Boolean) {
        awaitResult(message) { while (!condition()) delay(10) }
    }
    private fun extract(archive: File, target: File) {
        val root = target.canonicalPath + File.separator
        var size = 0L
        ZipInputStream(archive.inputStream().buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val out = File(target, entry.name).canonicalFile
                require(out.path.startsWith(root))
                if (entry.isDirectory) out.mkdirs() else {
                    out.parentFile!!.mkdirs()
                    out.outputStream().buffered().use { dest ->
                        val buffer = ByteArray(65536)
                        while (true) {
                            val n = zip.read(buffer); if (n < 0) break
                            size += n; require(size <= 1024L * 1024 * 1024)
                            dest.write(buffer, 0, n)
                        }
                    }
                }
                zip.closeEntry()
            }
        }
    }

    @Test fun prepare(): Unit = runBlocking {
        val connection = FcitxDaemon.connect(javaClass.name)
        try {
            connection.runOnReady {
                setAddonSubConfig("rime", "profile-manager", RawConfig(arrayOf(RawConfig("Action", "create"), RawConfig("Name", "candidate-bench"))))
                check(profiles()["Error"].value.isEmpty())
            }
            val directory = File(ctx.getExternalFilesDir(null), "data/candidate-bench")
            extract(File(ctx.filesDir, "candidate-fixture.zip"), directory)
            connection.runOnReady {
                setImConfig("rime", RawConfig(arrayOf(RawConfig("PreeditMode", "No"))))
                setAddonSubConfig("rime", "profile-manager", RawConfig(arrayOf(RawConfig("Action", "switch"), RawConfig("Name", "candidate-bench"))))
                check(profiles()["Current"].value == "candidate-bench")
                setCapFlags(CapabilityFlags.DefaultFlags); setCandidatePagingMode(1)
                activate(31001, "io.github.sandyyur.inputbench"); activateIme("rime"); focus(true)
            }
            withTimeout(240_000) {
                while (connection.runOnReady { focus(true); currentIme().subMode.icon } != "fcitx-rime:wanxiang") delay(100)
            }
            assertTrue(File("/proc/self/maps").readText().contains("wanxiang-lts-zh-hans.gram"))
        } finally { FcitxDaemon.disconnect(javaClass.name) }
    }

    private class ObservationIncomplete(message: String) : IllegalStateException(message)

    private class Target(val view: View, val bounds: Rect, val description: JSONObject,
                         val input: BaseInputView?, val ancestors: List<View>) {
        // Immutable baseline: a later window sample must never replace the cached geometry.
        val cachedAt = SystemClock.elapsedRealtimeNanos()
        val expectedWindow = input?.service?.window?.window
        val decor = expectedWindow?.decorView
        val windowToken = decor?.windowToken
        val targetToken = view.windowToken
        val parents = ancestors.map { it.parent }
        val windowLocation = IntArray(2).also { view.getLocationInWindow(it) }
        val decorScreen = IntArray(2).also { decor?.getLocationOnScreen(it) }
        val decorWindow = IntArray(2).also { decor?.getLocationInWindow(it) }
        val displayId = decor?.display?.displayId
        val snapshotComplete = expectedWindow != null && windowToken != null && targetToken != null && displayId != null
        init {
            description.put("cached_at_ns", cachedAt)
                .put("expected_window_identity", expectedWindow?.let { System.identityHashCode(it) } ?: JSONObject.NULL)
                .put("expected_decor_identity", decor?.let { System.identityHashCode(it) } ?: JSONObject.NULL)
                .put("expected_window_token_identity", windowToken?.let { System.identityHashCode(it) } ?: JSONObject.NULL)
                .put("expected_target_token_identity", targetToken?.let { System.identityHashCode(it) } ?: JSONObject.NULL)
                .put("cached_window_xy", JSONArray(windowLocation.toList()))
                .put("cached_decor_screen_xy", if (decor != null) JSONArray(decorScreen.toList()) else JSONObject.NULL)
                .put("cached_decor_window_xy", if (decor != null) JSONArray(decorWindow.toList()) else JSONObject.NULL)
                .put("cached_window_display_id", displayId ?: JSONObject.NULL).put("cache_snapshot_complete", snapshotComplete)
        }
    }

    private class CachedTargetValidation(private val target: Target) {
        private val screen = IntArray(2)
        private val window = IntArray(2)
        private val decorScreen = IntArray(2)
        private val decorWindow = IntArray(2)
        private val matrix = FloatArray(9)
        private var width = 0; private var height = 0
        private var windowIdentity: Int? = null; private var decorIdentity: Int? = null
        private var windowTokenIdentity: Int? = null; private var targetTokenIdentity: Int? = null
        private var displayId: Int? = null
        private var attached = false; private var shown = false; private var activeInput = false
        private var sameParents = false; private var translationOnly = true; private var identityComplete = false
        private var sameWindow: Boolean? = null; private var sameTokens: Boolean? = null
        private var sameTargetGeometry = false; private var sameDecorGeometry: Boolean? = null
        private var at = 0L
        var status = "not_observed"
            private set
        var observationError: Throwable? = null
            private set
        // One read of this immutable target and its cached ancestor list. No discovery or re-caching.
        fun capture() {
            try {
                val view = target.view
                val actualWindow = target.input?.service?.window?.window
                val decor = actualWindow?.decorView
                val actualWindowToken = decor?.windowToken
                val actualTargetToken = view.windowToken
                displayId = decor?.display?.displayId
                windowIdentity = actualWindow?.let { System.identityHashCode(it) }
                decorIdentity = decor?.let { System.identityHashCode(it) }
                windowTokenIdentity = actualWindowToken?.let { System.identityHashCode(it) }
                targetTokenIdentity = actualTargetToken?.let { System.identityHashCode(it) }
                attached = view.isAttachedToWindow; shown = view.isShown
                activeInput = target.input != null && target.input.service.inputView === target.input
                identityComplete = target.snapshotComplete && actualWindow != null && decor != null &&
                    actualWindowToken != null && actualTargetToken != null && displayId != null
                sameWindow = if (actualWindow != null && displayId != null) actualWindow === target.expectedWindow &&
                    decor === target.decor && view.rootView === decor && displayId == target.displayId else null
                sameTokens = if (actualWindowToken != null && actualTargetToken != null)
                    actualWindowToken == target.windowToken && actualTargetToken == target.targetToken &&
                        actualTargetToken == actualWindowToken else null
                view.getLocationOnScreen(screen); view.getLocationInWindow(window)
                width = view.width; height = view.height
                sameTargetGeometry = screen[0] == target.bounds.left && screen[1] == target.bounds.top &&
                    width == target.bounds.width() && height == target.bounds.height() &&
                    window[0] == target.windowLocation[0] && window[1] == target.windowLocation[1]
                if (decor != null) {
                    decor.getLocationOnScreen(decorScreen); decor.getLocationInWindow(decorWindow)
                    sameDecorGeometry = decorScreen[0] == target.decorScreen[0] && decorScreen[1] == target.decorScreen[1] &&
                        decorWindow[0] == target.decorWindow[0] && decorWindow[1] == target.decorWindow[1]
                }
                sameParents = true
                target.ancestors.forEachIndexed { index, ancestor ->
                    if (ancestor.parent !== target.parents[index]) sameParents = false
                    ancestor.matrix.getValues(matrix)
                    if (matrix[0] != 1f || matrix[1] != 0f || matrix[3] != 0f || matrix[4] != 1f ||
                        matrix[6] != 0f || matrix[7] != 0f || matrix[8] != 1f) translationOnly = false
                }
                val changed = !attached || !shown || !activeInput || !sameParents || sameWindow == false ||
                    sameTokens == false || !sameTargetGeometry || sameDecorGeometry == false
                status = when {
                    changed -> "changed"
                    !identityComplete || !translationOnly -> "incomplete"
                    else -> "unchanged"
                }
            } catch (error: Throwable) {
                observationError = error
                status = "incomplete"
            } finally { at = SystemClock.elapsedRealtimeNanos() }
        }
        fun result(): Any = if (at == 0L) JSONObject.NULL else JSONObject()
            .put("at_ns", at).put("status", status).put("cached_at_ns", target.cachedAt)
            .put("sample_complete", observationError == null).put("identity_complete", identityComplete)
            .put("window_identity", windowIdentity ?: JSONObject.NULL).put("decor_identity", decorIdentity ?: JSONObject.NULL)
            .put("window_token_identity", windowTokenIdentity ?: JSONObject.NULL).put("target_token_identity", targetTokenIdentity ?: JSONObject.NULL)
            .put("window_display_id", displayId ?: JSONObject.NULL)
            .put("target_screen_xy", JSONArray(screen.toList())).put("target_window_xy", JSONArray(window.toList()))
            .put("target_size", JSONArray(listOf(width, height)))
            .put("decor_screen_xy", if (sameDecorGeometry != null) JSONArray(decorScreen.toList()) else JSONObject.NULL)
            .put("decor_window_xy", if (sameDecorGeometry != null) JSONArray(decorWindow.toList()) else JSONObject.NULL)
            .put("attached", attached).put("shown", shown).put("active_input", activeInput).put("same_parent_chain", sameParents)
            .put("same_cached_window", sameWindow ?: JSONObject.NULL).put("same_cached_tokens", sameTokens ?: JSONObject.NULL)
            .put("same_cached_target_geometry", sameTargetGeometry).put("same_cached_decor_geometry", sameDecorGeometry ?: JSONObject.NULL)
            .put("local_geometry_supported", translationOnly).put("error", observationError?.toString() ?: JSONObject.NULL)
    }

    private class WindowObservation {
        val screen = IntArray(2)
        val window = IntArray(2)
        val decorScreen = IntArray(2)
        val decorWindow = IntArray(2)
        private val matrix = FloatArray(9)
        var rawX = 0f; var rawY = 0f; var x = 0f; var y = 0f
        var width = 0; var height = 0; var action = 0; var eventTime = 0L; var displayId = 0
        var attached = false; var shown = false; var activeInput = false; var sameParents = false
        var translationOnly = true; var localHit = false
        var sameWindow = false; var sameTokens = false; var sameTargetGeometry = false; var sameDecorGeometry = false
        var windowIdentity = 0; var windowTokenIdentity: Int? = null; var targetTokenIdentity: Int? = null
        @Volatile var at = 0L
        fun capture(event: MotionEvent, target: Target, actualWindow: Window, time: Long) {
            val decor = actualWindow.decorView
            val view = target.view
            rawX = event.rawX; rawY = event.rawY; x = event.x; y = event.y
            action = event.actionMasked; eventTime = event.eventTime; displayId = decor.display?.displayId ?: -1
            view.getLocationOnScreen(screen); view.getLocationInWindow(window)
            decor.getLocationOnScreen(decorScreen); decor.getLocationInWindow(decorWindow)
            width = view.width; height = view.height
            attached = view.isAttachedToWindow; shown = view.isShown
            activeInput = target.input != null && target.input.service.inputView === target.input
            windowIdentity = System.identityHashCode(actualWindow)
            val actualWindowToken = decor.windowToken
            val actualTargetToken = view.windowToken
            windowTokenIdentity = actualWindowToken?.let { System.identityHashCode(it) }
            targetTokenIdentity = actualTargetToken?.let { System.identityHashCode(it) }
            sameWindow = actualWindow === target.expectedWindow && decor === target.decor && view.rootView === decor &&
                target.input?.service?.window?.window === actualWindow && displayId == target.displayId
            sameTokens = target.snapshotComplete && actualWindowToken == target.windowToken &&
                actualTargetToken == target.targetToken && actualTargetToken == actualWindowToken
            sameTargetGeometry = screen[0] == target.bounds.left && screen[1] == target.bounds.top &&
                width == target.bounds.width() && height == target.bounds.height() &&
                window[0] == target.windowLocation[0] && window[1] == target.windowLocation[1]
            sameDecorGeometry = decorScreen[0] == target.decorScreen[0] && decorScreen[1] == target.decorScreen[1] &&
                decorWindow[0] == target.decorWindow[0] && decorWindow[1] == target.decorWindow[1]
            sameParents = true
            target.ancestors.forEachIndexed { index, ancestor ->
                if (ancestor.parent !== target.parents[index]) sameParents = false
                ancestor.matrix.getValues(matrix)
                if (matrix[0] != 1f || matrix[1] != 0f || matrix[3] != 0f || matrix[4] != 1f ||
                    matrix[6] != 0f || matrix[7] != 0f || matrix[8] != 1f) translationOnly = false
            }
            localHit = x >= window[0] && x < window[0] + width && y >= window[1] && y < window[1] + height
            at = time
        }
        fun result(): Any = if (at == 0L) JSONObject.NULL else JSONObject()
            .put("at_ns", at).put("action", action).put("event_time_ms", eventTime).put("window_display_id", displayId)
            .put("raw_xy", JSONArray(listOf(rawX, rawY))).put("window_xy", JSONArray(listOf(x, y)))
            .put("target_screen_xy", JSONArray(screen.toList())).put("target_window_xy", JSONArray(window.toList()))
            .put("target_size", JSONArray(listOf(width, height)))
            .put("decor_screen_xy", JSONArray(decorScreen.toList())).put("decor_window_xy", JSONArray(decorWindow.toList()))
            .put("mapping_delta_xy", JSONArray(listOf((rawX - x) - (screen[0] - window[0]), (rawY - y) - (screen[1] - window[1]))))
            .put("attached", attached).put("shown", shown).put("active_input", activeInput).put("same_parent_chain", sameParents)
            .put("actual_window_identity", windowIdentity).put("actual_window_token_identity", windowTokenIdentity ?: JSONObject.NULL)
            .put("actual_target_token_identity", targetTokenIdentity ?: JSONObject.NULL)
            .put("same_cached_window", sameWindow).put("same_cached_tokens", sameTokens)
            .put("same_cached_target_geometry", sameTargetGeometry).put("same_cached_decor_geometry", sameDecorGeometry)
            .put("cache_comparison", if (sameWindow && sameTokens && sameParents && sameTargetGeometry && sameDecorGeometry && attached && shown && activeInput) "valid" else "invalid")
            .put("local_geometry_supported", translationOnly).put("window_local_hit", if (translationOnly) localHit else JSONObject.NULL)
    }

    private class ReceiverObservation {
        var descriptor: JSONObject? = null
        var identity = 0; var windowAction = 0; var gesture: CustomGestureView.GestureType? = null
        var x = 0f; var y = 0f; var expected = false; var inside = false; var cancelled = false
        @Volatile var at = 0L
        fun result() = JSONObject().put("at_ns", at).put("observer_install_description", descriptor)
            .put("identity", identity).put("window_action", windowAction).put("gesture", gesture?.name)
            .put("local_xy", JSONArray(listOf(x, y))).put("expected_receiver", expected)
            .put("inside_receiver", inside).put("cancelled", cancelled)
    }

    private inner class GestureObserver {
        // Each wrapper keeps an immutable delegate. An app wrapper may retain an older
        // observer wrapper; disabling its recorder avoids recursion and duplicate evidence.
        private inner class Binding(val delegate: CustomGestureView.OnGestureListener?, hook: Hook) {
            var recorder: ((View, CustomGestureView.Event) -> Unit)? = { view, event ->
                val touch = activeTouch
                if (touch != null && event.type != CustomGestureView.GestureType.Move) {
                    try { touch.recordReceiver(hook.description, view, event, activeAction, now()) }
                    catch (error: Throwable) { if (touch.observationError == null) touch.observationError = error }
                }
            }
            val wrapper = CustomGestureView.OnGestureListener { view, event ->
                recorder?.invoke(view, event)
                delegate?.onGesture(view, event) ?: false
            }
        }
        private inner class Hook(val view: CustomGestureView) {
            val description = describeView(view)
            var binding = Binding(view.onGestureListener, this)
            @Volatile var rebindings = 0
            @Volatile var restoration = "pending"
            fun install() { view.onGestureListener = binding.wrapper }
            fun refresh() {
                val current = view.onGestureListener
                if (current !== binding.wrapper) {
                    binding.recorder = null
                    binding = Binding(current, this)
                    rebindings++
                    install()
                }
            }
            fun restore() {
                binding.recorder = null
                if (view.onGestureListener === binding.wrapper) {
                    view.onGestureListener = binding.delegate
                    restoration = "restored"
                } else restoration = "preserved_app_replacement"
            }
        }
        private val hooks = ArrayList<Hook>()
        var activeTouch: Touch? = null
        var activeAction = -1
        var visited = 0
        var truncated = false
        var installedAt = 0L
        fun install(input: BaseInputView) {
            fun walk(view: View) {
                if (!view.isShown) return
                if (visited >= 1024 || hooks.size >= 128) { truncated = true; return }
                visited++
                if (view is CustomGestureView) hooks.add(Hook(view).also { it.install() })
                if (view is ViewGroup) for (index in 0 until view.childCount) walk(view.getChildAt(index))
            }
            walk(input)
            installedAt = now()
        }
        fun refresh() { hooks.forEach { it.refresh() } }
        fun restore() {
            activeTouch = null
            var failure: Throwable? = null
            hooks.forEach { hook ->
                try { hook.restore() } catch (error: Throwable) {
                    hook.restoration = "failed"
                    val primary = failure
                    if (primary == null) failure = error else if (primary !== error) primary.addSuppressed(error)
                }
            }
            failure?.let { throw it }
        }
        fun result() = JSONObject().put("installed_at_ns", installedAt).put("visited", visited).put("truncated", truncated)
            .put("receiver_scope", "ordinary n/i Down and Up; candidate hold-swipe receiver is not asserted")
            .put("hooks", JSONArray(hooks.map { JSONObject().put("install_description", it.description).put("rebindings", it.rebindings).put("restoration", it.restoration) }))
    }

    private class Touch(val round: Int, val key: String, val target: Target, val downTime: Long, val plannedDown: Long, val plannedUp: Long) {
        // Allocated on the injection thread, before dispatch; the UI only checks this target.
        val location = IntArray(2)
        @Volatile var injectDown = 0L
        @Volatile var injectUp = 0L
        @Volatile var downReturned = 0L
        @Volatile var upReturned = 0L
        @Volatile var dispatchDown = 0L
        @Volatile var dispatchUp = 0L
        @Volatile var dispatchReturned = 0L
        @Volatile var geometryValid = false
        val windowDown = WindowObservation()
        val windowUp = WindowObservation()
        val receivers = Array(8) { ReceiverObservation() }
        @Volatile var receiverCount = 0
        @Volatile var omittedReceivers = 0
        @Volatile var observationError: Throwable? = null
        val receiverRequired get() = key == "n" || key == "i"
        val completed = CountDownLatch(1)
        fun recordReceiver(description: JSONObject, view: View, event: CustomGestureView.Event, action: Int, time: Long) {
            if (receiverCount == receivers.size) { omittedReceivers++; return }
            val sample = receivers[receiverCount]
            sample.descriptor = description; sample.identity = System.identityHashCode(view)
            sample.windowAction = action; sample.gesture = event.type; sample.x = event.x; sample.y = event.y
            sample.expected = view === target.view
            sample.inside = event.x >= 0f && event.x < view.width && event.y >= 0f && event.y < view.height
            sample.cancelled = event.cancelled; sample.at = time
            receiverCount++
        }
        fun coverageIssues(): List<String> = buildList {
            if (!target.snapshotComplete) add("cached_window_token_or_display_unavailable")
            if (windowDown.at == 0L) add("window_down_not_observed")
            if (windowUp.at == 0L) add("window_up_not_observed")
            if (!windowDown.translationOnly || !windowUp.translationOnly) add("non_translation_view_transform")
            if (observationError != null) add("observer_error: " + observationError)
            if (omittedReceivers > 0) add("receiver_record_limit")
            if (receiverRequired) {
                if ((0 until receiverCount).none { receivers[it].gesture == CustomGestureView.GestureType.Down && receivers[it].windowAction == MotionEvent.ACTION_DOWN }) add("receiver_down_not_observed")
                if ((0 until receiverCount).none { receivers[it].gesture == CustomGestureView.GestureType.Up && receivers[it].windowAction == MotionEvent.ACTION_UP }) add("receiver_up_not_observed")
            }
        }
        fun receiverHold(): Any {
            val down = (0 until receiverCount).map { receivers[it] }.firstOrNull { it.gesture == CustomGestureView.GestureType.Down && it.windowAction == MotionEvent.ACTION_DOWN }
            val up = (0 until receiverCount).map { receivers[it] }.firstOrNull { it.gesture == CustomGestureView.GestureType.Up && it.windowAction == MotionEvent.ACTION_UP }
            return if (down != null && up != null && down.identity == up.identity) up.at - down.at else JSONObject.NULL
        }
        fun result() = JSONObject().put("key", key).put("round", round).put("down_time_ms", downTime)
            .put("target", target.description).put("target_down_x", location[0]).put("target_down_y", location[1])
            .put("planned_down_ns", plannedDown).put("planned_up_ns", plannedUp)
            .put("inject_down_ns", injectDown).put("inject_up_ns", injectUp)
            .put("inject_down_return_ns", downReturned).put("inject_up_return_ns", upReturned)
            .put("dispatch_down_ns", dispatchDown).put("dispatch_up_ns", dispatchUp)
            .put("dispatch_return_ns", dispatchReturned).put("geometry_valid", geometryValid)
            .put("window_down", windowDown.result()).put("window_up", windowUp.result())
            .put("receiver_required", receiverRequired).put("receiver_down_to_up_ns", receiverHold())
            .put("receivers", JSONArray((0 until receiverCount).map { receivers[it].result() }))
            .put("omitted_receiver_records", omittedReceivers).put("missing_coverage", JSONArray(coverageIssues()))
    }

    private fun waitUntil(time: Long) {
        while (true) {
            val remaining = time - now()
            if (remaining <= 0) return
            SystemClock.sleep((remaining + 999_999L) / 1_000_000L)
        }
    }

    private fun target(text: String): Target {
        val view = requireNotNull(find(text)) { "Missing " + text }
        val xy = IntArray(2); view.getLocationOnScreen(xy)
        val bounds = Rect(xy[0], xy[1], xy[0] + view.width, xy[1] + view.height)
        val holder = (view.parent as? RecyclerView)?.getChildViewHolder(view) as? CandidateViewHolder
        val description = JSONObject().put("class", view.javaClass.name).put("id", view.id)
            .put("identity", System.identityHashCode(view)).put("requested_text", text)
            .put("bounds", JSONArray(listOf(bounds.left, bounds.top, bounds.right, bounds.bottom)))
            .put("parent_class", view.parent?.javaClass?.name ?: JSONObject.NULL)
            .put("candidate_text", holder?.candidate?.text ?: JSONObject.NULL)
            .put("candidate_position", holder?.bindingAdapterPosition ?: JSONObject.NULL)
        val ancestors = ArrayList<View>()
        var parent: View? = view
        while (parent != null) { ancestors.add(parent); parent = parent.parent as? View }
        description.put("ancestor_snapshot", JSONArray(ancestors.map { describeNode(it) }))
        return Target(view, bounds, description, ancestors.filterIsInstance<BaseInputView>().firstOrNull(), ancestors)
    }

    private fun describeNode(view: View): JSONObject {
        val screen = IntArray(2); view.getLocationOnScreen(screen)
        val window = IntArray(2); view.getLocationInWindow(window)
        val matrix = FloatArray(9); view.matrix.getValues(matrix)
        return JSONObject().put("class", view.javaClass.name).put("id", view.id).put("identity", System.identityHashCode(view))
            .put("screen_xy", JSONArray(screen.toList())).put("window_xy", JSONArray(window.toList()))
            .put("size", JSONArray(listOf(view.width, view.height))).put("matrix", JSONArray(matrix.toList()))
            .put("shown", view.isShown).put("attached", view.isAttachedToWindow).put("alpha", view.alpha)
            .put("window_token_identity", view.windowToken?.let { System.identityHashCode(it) } ?: JSONObject.NULL)
    }

    private fun describeView(view: View): JSONObject {
        val labels = JSONArray()
        var visited = 0
        fun walk(child: View) {
            if (visited++ >= 64 || labels.length() >= 8) return
            if (child is android.widget.TextView) labels.put(child.text.toString().take(160))
            if (child is ViewGroup) for (index in 0 until child.childCount) walk(child.getChildAt(index))
        }
        walk(view)
        return describeNode(view).put("labels_at_install", labels)
            .put("content_description_at_install", view.contentDescription?.toString()?.take(160) ?: JSONObject.NULL)
    }

    private fun activeInputView(): BaseInputView? {
        fun walk(view: View): BaseInputView? {
            if (!view.isShown || !view.isAttachedToWindow) return null
            if (view is BaseInputView && view.service.inputView === view) return view
            if (view is ViewGroup) for (index in 0 until view.childCount) walk(view.getChildAt(index))?.let { return it }
            return null
        }
        return WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull(::walk)
    }

    private fun findCandidate(text: String): View? {
        fun walk(view: View): View? {
            if (!view.isShown) return null
            if (view is RecyclerView && view.id == R.id.candidate_view) {
                for (index in 0 until view.childCount) {
                    val child = view.getChildAt(index)
                    val holder = view.getChildViewHolder(child) as? CandidateViewHolder ?: continue
                    if (child.isShown && child.isAttachedToWindow && child.width > 0 && child.height > 0 &&
                        holder.bindingAdapterPosition != RecyclerView.NO_POSITION && holder.candidate.text == text
                    ) return child
                }
                return null
            }
            if (view is ViewGroup) for (index in 0 until view.childCount) walk(view.getChildAt(index))?.let { return it }
            return null
        }
        return WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull(::walk)
    }

    private fun find(text: String): View? {
        if (text == "你") return findCandidate(text)
        val input = activeInputView() ?: return null
        val matches = ArrayList<KeyView>(2)
        fun walk(view: View, keyboard: TextKeyboard?) {
            if (!view.isShown || !view.isAttachedToWindow) return
            val current = if (view is TextKeyboard) view else keyboard
            if (current != null && view is AutoScaleTextView && view.text.toString().trim().equals(text, true)) {
                var parent: View? = view
                while (parent != null && parent !== current && parent !is KeyView) parent = parent.parent as? View
                val key = parent as? KeyView
                if (key != null && matches.none { it === key }) matches.add(key)
            }
            if (view is ViewGroup) for (index in 0 until view.childCount) walk(view.getChildAt(index), current)
        }
        walk(input, null)
        return matches.singleOrNull()
    }

    private fun uiObservation(): JSONObject {
        val rows = JSONArray()
        var visited = 0
        fun walk(view: View) {
            if (!view.isShown || rows.length() >= 96 || visited >= 512) return
            visited++
            if (view is android.widget.TextView || view is BaseInputView || view is RecyclerView || view.contentDescription != null) {
                val bounds = Rect()
                val visible = view.getGlobalVisibleRect(bounds)
                rows.put(JSONObject().put("class", view.javaClass.name).put("id", view.id)
                    .put("text", (view as? android.widget.TextView)?.text?.toString()?.take(160) ?: JSONObject.NULL)
                    .put("description", view.contentDescription?.toString()?.take(160) ?: JSONObject.NULL)
                    .put("alpha", view.alpha).put("global_visible", visible)
                    .put("visible_bounds", JSONArray(listOf(bounds.left, bounds.top, bounds.right, bounds.bottom))))
            }
            if (view is ViewGroup) for (index in 0 until view.childCount) walk(view.getChildAt(index))
        }
        WindowInspector.getGlobalWindowViews().forEach(::walk)
        return JSONObject().put("views", rows).put("visited", visited)
            .put("truncated", rows.length() >= 96 || visited >= 512)
    }

    @Test fun replay(): Unit = runBlocking {
        val rounds = JSONArray()
        val stages = JSONArray()
        val recovery = JSONArray()
        val touches = ConcurrentHashMap<Long, Touch>()
        val eventLock = Any()
        val events = java.util.ArrayDeque<Triple<String, String, Long>>()
        var omittedEvents = 0
        var currentRound = 0
        var stage = "preflight"
        var failure: Throwable? = null
        var collector: Job? = null
        var disconnect: (() -> Unit)? = null
        var shellIdentity = false
        var wrappedWindow: Window? = null
        var oldCallback: Window.Callback? = null
        var gestureObserver: GestureObserver? = null
        val cachedValidations = LinkedHashMap<String, CachedTargetValidation>(2)
        val preparation = JSONObject().put("barrier_status", "not_attempted").put("call_count", 0)
            .put("validation_status", "not_attempted").put("validation_call_count", 0)
            .put("requested_method", "public void android.app.UiAutomation.syncInputTransactions()")
            .put("wait_for_animations", true).put("framework_reference_tag", "android-15.0.0_r1")
            .put("framework_matches_device_verified", false).put("internal_wait_status", "unknown")
            .put("input_mapping_guaranteed", false)
            .put("semantics", "one post-setup request and one immutable-cache validation; normal return does not expose internal timeout or swallowed RemoteException; validation is not input-mapping proof; real first-key window and receiver remain authoritative")
        val report = JSONObject().put("commit", BuildConfig.BUILD_GIT_HASH)
            .put("expected_commit", args.getString("expectedCommit") ?: JSONObject.NULL)
            .put("pid", android.os.Process.myPid()).put("run_id", args.getString("runId") ?: java.util.UUID.randomUUID().toString())
            .put("injection_protocol", "fixed_cadence_100ms_input_manager_async_cached_targets_v2")
            .put("target_policy", "active_text_keyboard_key_and_horizontal_candidate_holder_v2")
            .put("observer_policy", "window_local_and_passive_gesture_receiver_v1")
            .put("preparation_policy", "post_setup_sync_input_transactions_and_immutable_validation_v1")
            .put("preparation", preparation)
            .put("android_build", JSONObject().put("sdk_int", Build.VERSION.SDK_INT).put("release", Build.VERSION.RELEASE)
                .put("id", Build.ID).put("display", Build.DISPLAY).put("incremental", Build.VERSION.INCREMENTAL)
                .put("fingerprint", Build.FINGERPRINT))
            .put("vivo_keypress_workaround", AppPrefs.getInstance().advanced.vivoKeypressWorkaround.getValue())
            .put("touch_hold_policy", "minimum_20ms_from_actual_injection_down")
            .put("clock", "SystemClock.elapsedRealtimeNanos, across both Android processes")
            .put("started_ns", now()).put("status", "running")
            .put("model_mapped", JSONObject.NULL).put("fcitx_core_mapped", JSONObject.NULL)
            .put("switch_labels", JSONObject.NULL).put("rounds", rounds).put("stages", stages)
        fun phase(name: String) {
            stage = name
            stages.put(JSONObject().put("round", currentRound).put("stage", name).put("at_ns", now()))
        }
        fun recordEvent(kind: String, text: String, at: Long) = synchronized(eventLock) {
            if (events.size == 256) { events.removeFirst(); omittedEvents++ }
            events.addLast(Triple(kind, text.take(512), at))
        }
        fun timedPreparationMain(prefix: String, block: () -> Unit) {
            preparation.put(prefix + "_queued_ns", now())
            try {
                main {
                    preparation.put(prefix + "_entered_ns", now())
                    try { block() } finally { preparation.put(prefix + "_end_ns", now()) }
                }
            } finally { preparation.put(prefix + "_return_ns", now()) }
        }
        fun updatePreparationTimings() {
            val first = touches.values.firstOrNull { it.round == 1 && it.key == "n" }
            val firstInjection = first?.injectDown?.takeIf { it > 0L }
            val commit = synchronized(eventLock) { events.firstOrNull {
                firstInjection != null && it.first == "commit" && it.third >= firstInjection
            } }
            fun stamp(value: Long?): Any = value?.takeIf { it > 0L } ?: JSONObject.NULL
            fun elapsed(end: Long?, start: Long): Any = if (end != null && end > 0L && start > 0L) end - start else JSONObject.NULL
            val replayStarted = report.getLong("started_ns")
            val launchStarted = preparation.optLong("host_launch_start_ns")
            preparation.put("first_key_planned_ns", stamp(first?.plannedDown))
                .put("first_key_injected_ns", stamp(first?.injectDown)).put("first_key_released_ns", stamp(first?.injectUp))
                .put("first_key_window_down_ns", stamp(first?.dispatchDown)).put("first_key_window_up_ns", stamp(first?.dispatchUp))
                .put("first_commit_collected_ns", stamp(commit?.third)).put("first_commit_text", commit?.second ?: JSONObject.NULL)
                .put("replay_to_first_key_injected_ns", elapsed(first?.injectDown, replayStarted))
                .put("replay_to_first_commit_ns", elapsed(commit?.third, replayStarted))
                .put("host_launch_to_first_key_injected_ns", elapsed(first?.injectDown, launchStarted))
                .put("host_launch_to_first_commit_ns", elapsed(commit?.third, launchStarted))
                .put("first_key_injected_to_commit_ns", elapsed(commit?.third, firstInjection ?: 0L))
                .put("sync_end_to_first_key_injected_ns", elapsed(first?.injectDown, preparation.optLong("sync_end_ns")))
                .put("validation_end_to_first_key_injected_ns", elapsed(first?.injectDown, preparation.optLong("validation_main_end_ns")))
                .put("cached_target_validation", JSONObject().also { samples ->
                    cachedValidations.forEach { (key, sample) -> samples.put(key, sample.result()) }
                })
            for (prefix in listOf("target_setup_main", "validation_main")) {
                preparation.put(prefix + "_queue_delay_ns", elapsed(preparation.optLong(prefix + "_entered_ns"), preparation.optLong(prefix + "_queued_ns")))
                    .put(prefix + "_duration_ns", elapsed(preparation.optLong(prefix + "_end_ns"), preparation.optLong(prefix + "_entered_ns")))
                    .put(prefix + "_return_delay_ns", elapsed(preparation.optLong(prefix + "_return_ns"), preparation.optLong(prefix + "_end_ns")))
            }
        }
        suspend fun recover(name: String, action: suspend () -> Unit) {
            try {
                action()
                recovery.put(JSONObject().put("step", name).put("status", "restored"))
            } catch (error: Throwable) {
                recovery.put(JSONObject().put("step", name).put("status", "failed").put("error", error.toString()))
                val primary = failure
                if (primary == null) { failure = error; phase("cleanup_" + name) }
                else if (primary !== error) primary.addSuppressed(error)
            }
        }
        try {
            phase("preflight")
            check(BuildConfig.BUILD_GIT_HASH == args.getString("expectedCommit")) { "Wrong product: " + BuildConfig.BUILD_GIT_HASH }
            main {
                val prefs = AppPrefs.getInstance()
                prefs.candidates.mode.setValue(FloatingCandidatesMode.Disabled)
                prefs.keyboard.textKeyboardLayoutProfile.setValue("default")
                prefs.keyboard.popupOnKeyPress.setValue(false)
            }
            phase("connect")
            val connection = FcitxDaemon.connect(javaClass.name)
            disconnect = { FcitxDaemon.disconnect(javaClass.name) }
            val commits = Channel<Pair<String, Long>>(Channel.UNLIMITED)
            val preedits = Channel<Pair<String, Long>>(Channel.UNLIMITED)
            collector = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                connection.runImmediately { eventFlow }.collect {
                    when (it) {
                        is FcitxEvent.CommitStringEvent -> {
                            val entry = it.data.text to now()
                            commits.send(entry)
                            recordEvent("commit", entry.first, entry.second)
                        }
                        is FcitxEvent.InputPanelEvent -> {
                            val entry = it.data.preedit.toString() to now()
                            preedits.send(entry)
                            recordEvent("preedit", entry.first, entry.second)
                        }
                        else -> {}
                    }
                }
            }
            val inputClass = Class.forName("android.hardware.input.InputManagerGlobal")
            val inputManager = inputClass.getMethod("getInstance").invoke(null)
            val inject = inputClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType!!)
            ins.uiAutomation.adoptShellPermissionIdentity("android.permission.INJECT_EVENTS")
            shellIdentity = true
            // No input API warm-up, fake keys, or wait for native readiness in this fresh process.
            phase("host_launch")
            preparation.put("host_launch_start_ns", now())
            try { report.put("host_launch_output", shell("am start -W -n io.github.sandyyur.inputbench/.BenchHost")) }
            finally { preparation.put("host_launch_end_ns", now()) }
            phase("keyboard_visible")
            await("Keyboard visible") { main { find("n") != null } }
            // The initial Latin Android subtype may override the saved Chinese mode.
            // Select the real schema, without typing a warm-up word.
            phase("schema_selection")
            connection.runOnReady {
                if (currentIme().subMode.icon != "fcitx-rime:wanxiang") activateIme("rime")
                setCandidatePagingMode(1)
            }
            phase("cache_letter_targets")
            preparation.put("target_cache_start_ns", now())
            val letters = HashMap<String, Target>()
            timedPreparationMain("target_setup_main") {
                letters["n"] = target("n")
                letters["i"] = target("i")
                preparation.put("target_cache_end_ns", now())
                    .put("cached_targets", JSONObject().put("n", letters.getValue("n").description).put("i", letters.getValue("i").description))
                if (letters.values.any { !it.snapshotComplete }) throw ObservationIncomplete("Cached window/token/display identity is unavailable")
                val input = requireNotNull(letters.getValue("n").input)
                check(letters.getValue("i").input === input && input.service.inputView === input)
                val window = input.service.window.window!!
                val observer = GestureObserver().also { gestureObserver = it }
                observer.install(input)
                preparation.put("observer_install_end_ns", observer.installedAt)
                if (observer.truncated) throw ObservationIncomplete("Gesture observer install exceeded its bounded scope")
                val previous = window.callback
                wrappedWindow = window; oldCallback = previous
                window.callback = object : Window.Callback by previous {
                    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                        val touch = touches[event.downTime]
                        if (event.actionMasked == MotionEvent.ACTION_DOWN && touch != null) touch.dispatchDown = now()
                        if (event.actionMasked == MotionEvent.ACTION_UP && touch != null) touch.dispatchUp = now()
                        if (touch != null) try {
                            // Only cached hooks/ancestors and preallocated primitives on this path.
                            observer.refresh()
                            val sample = when (event.actionMasked) {
                                MotionEvent.ACTION_DOWN -> touch.windowDown
                                MotionEvent.ACTION_UP -> touch.windowUp
                                else -> null
                            }
                            sample?.capture(event, touch.target, window, now())
                            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                                val view = touch.target.view
                                val xy = touch.location
                                view.getLocationOnScreen(xy)
                                touch.geometryValid = view.isAttachedToWindow && view.isShown &&
                                    event.rawX >= xy[0] && event.rawX < xy[0] + view.width &&
                                    event.rawY >= xy[1] && event.rawY < xy[1] + view.height
                            }
                        } catch (error: Throwable) {
                            if (touch.observationError == null) touch.observationError = error
                        }
                        val priorTouch = observer.activeTouch
                        val priorAction = observer.activeAction
                        observer.activeTouch = touch; observer.activeAction = event.actionMasked
                        return try { previous.dispatchTouchEvent(event) } finally {
                            observer.activeTouch = priorTouch; observer.activeAction = priorAction
                            if (event.actionMasked == MotionEvent.ACTION_UP && touch != null) {
                                touch.dispatchReturned = now()
                                touch.completed.countDown()
                            }
                        }
                    }
                }
                preparation.put("window_callback_ready_ns", now())
                for (text in listOf("n", "i")) cachedValidations[text] = CachedTargetValidation(letters.getValue(text))
            }
            preparation.put("target_setup_complete_ns", now())
            fun tap(text: String, target: Target, plannedDown: Long): Touch {
                waitUntil(plannedDown)
                val down = SystemClock.uptimeMillis()
                val touch = Touch(currentRound, text, target, down, plannedDown, plannedDown + 20_000_000L)
                check(touches.putIfAbsent(down, touch) == null) { "Duplicate touch identity" }
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    // A delayed DOWN must retain the intended physical hold instead of
                    // immediately chasing an UP deadline that has already passed.
                    if (action == MotionEvent.ACTION_UP) waitUntil(maxOf(touch.plannedUp, touch.injectDown + 20_000_000L))
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, target.bounds.exactCenterX(), target.bounds.exactCenterY(), 0)
                    event.source = InputDevice.SOURCE_TOUCHSCREEN
                    if (action == MotionEvent.ACTION_DOWN) touch.injectDown = now() else touch.injectUp = now()
                    // Test-only direct asynchronous injection avoids UiAutomationConnection's
                    // surface/animation transaction synchronization before DOWN and after UP.
                    try { check(inject.invoke(inputManager, event, 0) as Boolean) } finally { event.recycle() }
                    if (action == MotionEvent.ACTION_DOWN) touch.downReturned = now() else touch.upReturned = now()
                }
                return touch
            }
            fun awaitTouch(touch: Touch) {
                phase("dispatch_" + touch.key)
                check(touch.completed.await(60, TimeUnit.SECONDS)) { "Round " + currentRound + " missing " + touch.key + " dispatch" }
            }
            fun validateTouch(touch: Touch) {
                phase("validate_" + touch.key)
                check(touch.dispatchDown > 0 && touch.dispatchUp >= touch.dispatchDown && touch.dispatchReturned >= touch.dispatchUp)
                val missing = touch.coverageIssues()
                if (missing.isNotEmpty()) throw ObservationIncomplete("Round " + currentRound + " " + touch.key + ": " + missing.joinToString())
                check(touch.geometryValid) { "Cached screen coordinate missed " + touch.key }
                check(touch.windowDown.activeInput && touch.windowDown.sameParents && touch.windowUp.activeInput && touch.windowUp.sameParents) {
                    "Cached target no longer belongs to the active input view: " + touch.key
                }
                check(touch.windowDown.sameWindow && touch.windowUp.sameWindow && touch.windowDown.sameTokens && touch.windowUp.sameTokens) {
                    "Cached window or token changed for " + touch.key
                }
                check(touch.windowDown.sameTargetGeometry && touch.windowUp.sameTargetGeometry &&
                    touch.windowDown.sameDecorGeometry && touch.windowUp.sameDecorGeometry) {
                    "Cached target or decor geometry changed for " + touch.key
                }
                check(touch.windowDown.attached && touch.windowDown.shown && touch.windowUp.attached && touch.windowUp.shown) {
                    "Cached target became detached or hidden: " + touch.key
                }
                check(touch.windowDown.localHit && touch.windowUp.localHit) { "Window-local coordinate missed " + touch.key }
                if (touch.receiverRequired) check((0 until touch.receiverCount).all {
                    val receiver = touch.receivers[it]
                    receiver.expected && receiver.inside && !receiver.cancelled
                }) { "Actual gesture receiver disagreed with cached " + touch.key + " target" }
            }
            // Android 15 UiAutomation: @TestApi, public void syncInputTransactions(); it requests
            // waitForAnimations=true. WMS ignores the boolean result of its window-info latch wait,
            // and the UiAutomation/connection layers may swallow RemoteException. Return is not proof.
            // Reference: android-15.0.0_r1, UiAutomation.java:1043 and WindowManagerService.java:8940.
            // https://android.googlesource.com/platform/frameworks/base/+/refs/tags/android-15.0.0_r1/core/java/android/app/UiAutomation.java
            // https://android.googlesource.com/platform/frameworks/base/+/refs/tags/android-15.0.0_r1/services/core/java/com/android/server/wm/WindowManagerService.java
            // All target, observer and callback preparation has returned from main before this sole request.
            phase("prepare_input_transactions")
            preparation.put("method_lookup_start_ns", now())
            try {
                val onMain = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
                preparation.put("sync_on_main_thread", onMain).put("sync_thread_name", Thread.currentThread().name)
                check(!onMain) { "Preparation barrier must run on the instrumentation thread" }
                val method = android.app.UiAutomation::class.java.getMethod("syncInputTransactions")
                preparation.put("resolved_method", method.toGenericString())
                    .put("declaring_class", method.declaringClass.name)
                check(method.parameterCount == 0 && method.returnType == java.lang.Void.TYPE)
                preparation.put("sync_start_ns", now()).put("call_count", 1).put("barrier_status", "running")
                try {
                    method.invoke(ins.uiAutomation)
                    preparation.put("barrier_status", "returned")
                } finally {
                    val ended = now()
                    preparation.put("sync_end_ns", ended).put("sync_duration_ns", ended - preparation.getLong("sync_start_ns"))
                }
            } catch (error: Throwable) {
                val cause = (error as? java.lang.reflect.InvocationTargetException)?.targetException ?: error
                preparation.put("barrier_status", "incomplete").put("error", cause.toString())
                    .put("reflection_error", error.toString()).put("method_failure_ns", now())
                throw ObservationIncomplete("Post-setup syncInputTransactions unavailable or failed: " + cause).apply { initCause(cause) }
            }
            phase("validate_cached_targets_after_sync")
            preparation.put("validation_status", "running").put("validation_call_count", 1)
            try {
                timedPreparationMain("validation_main") {
                    // Exactly two cached targets and their cached ancestors; no find, recache or listener refresh.
                    cachedValidations.values.forEach { it.capture() }
                }
            } catch (error: Throwable) {
                preparation.put("validation_status", "incomplete").put("validation_error", error.toString())
                throw ObservationIncomplete("Post-barrier cached-target validation unavailable: " + error).apply { initCause(error) }
            }
            val changedTarget = cachedValidations.entries.firstOrNull { it.value.status == "changed" }
            if (changedTarget != null) {
                preparation.put("validation_status", "failed")
                error("Cached target changed after syncInputTransactions: " + changedTarget.key)
            }
            val incompleteTarget = cachedValidations.entries.firstOrNull { it.value.status != "unchanged" }
            if (incompleteTarget != null || cachedValidations.size != 2) {
                preparation.put("validation_status", "incomplete")
                throw ObservationIncomplete("Post-barrier cached-target observation incomplete: " + (incompleteTarget?.key ?: "missing target"))
                    .apply { incompleteTarget?.value?.observationError?.let { initCause(it) } }
            }
            preparation.put("validation_status", "unchanged")
            repeat(6) { round ->
                currentRound = round + 1
                phase("inject_n_i")
                // Six taps in one editor distinguish first-use cost from repeated binding cost.
                val plannedN = now() + 20_000_000L
                val n = tap("n", letters.getValue("n"), plannedN)
                val i = tap("i", letters.getValue("i"), plannedN + 100_000_000L)
                awaitTouch(n); awaitTouch(i)
                // Preserve both members of the planned pair before rejecting a bad receiver.
                validateTouch(n); validateTouch(i)
                var preedit: Long? = null
                phase("ni_preedit")
                val niReady = awaitResult("round " + currentRound + " ni preedit") {
                    var entry: Pair<String, Long>
                    do {
                        entry = preedits.receive()
                        if (entry.first == "n" && entry.second >= n.plannedDown) preedit = entry.second
                    } while (entry.first != "ni")
                    entry.second
                }
                // Selection is measured after the ni UI settles; this does not gate n/i injection.
                phase("candidate_bound")
                ins.waitForIdleSync()
                await("round " + currentRound + " candidate bound") { main { find("你") != null } }
                val candidateTarget = main { target("你") }
                phase("inject_candidate")
                val select = tap("你", candidateTarget, now() + 5_000_000L)
                awaitTouch(select)
                validateTouch(select)
                phase("commit")
                val commit = awaitResult("round " + currentRound + " commit") { commits.receive() }
                assertEquals("你", commit.first)
                rounds.put(JSONObject().put("round", currentRound).put("n", n.result()).put("i", i.result()).put("select", select.result())
                    .put("ni_ready_ns", niReady).put("preedit_collected_ns", preedit ?: JSONObject.NULL).put("commit_collected_ns", commit.second))
                // Dumping happens AFTER the commit; polling never determines the recorded latency.
                phase("host_dump")
                shell("am broadcast -n io.github.sandyyur.inputbench/.BenchControl --es command dump")
            }
            phase("extra_commit_guard")
            assertNull(withTimeoutOrNull(250) { commits.receive() })
            phase("model_and_options")
            val maps = File("/proc/self/maps").readText()
            val labels = connection.runOnReady { statusArea().map { it.shortText } }
            report.put("model_mapped", maps.contains("wanxiang-lts-zh-hans.gram"))
                .put("fcitx_core_mapped", maps.contains("libFcitx5Core.so")).put("switch_labels", JSONArray(labels))
            for (expected in listOf("上下文开", "简码开", "小字集")) assertTrue("Missing " + expected + ": " + labels, labels.any { it.startsWith(expected) })
            assertTrue(maps.contains("wanxiang-lts-zh-hans.gram"))
            phase("complete")
        } catch (error: Throwable) {
            failure = error
        } finally {
            updatePreparationTimings()
            // Save observed evidence before any cleanup that may itself fail or block.
            report.put("status", if (failure == null) "finalizing" else if (failure is ObservationIncomplete) "incomplete" else "failed")
                .put("round", currentRound).put("stage", stage).put("evidence_saved_ns", now())
                .put("gesture_observer", gestureObserver?.result() ?: JSONObject.NULL)
                .put("touches", JSONArray(touches.values.sortedBy { it.plannedDown }.map { it.result() }))
                .put("recovery", recovery)
            synchronized(eventLock) {
                report.put("events", JSONArray(events.map { (kind, text, at) ->
                    JSONObject().put("kind", kind).put("text", text).put("at_ns", at)
                })).put("omitted_event_records", omittedEvents)
            }
            failure?.let { report.put("error", it.toString()).put("stack", it.stackTraceToString()) }
            try { File(ctx.filesDir, "candidate-taps.json").writeText(report.toString(2)) }
            catch (error: Throwable) {
                val primary = failure
                if (primary == null) failure = error else if (primary !== error) primary.addSuppressed(error)
            }
            // Keep the primary failure while restoring every resource, even after cancellation.
            withContext(NonCancellable) {
                if (failure != null) recover("failure_ui_observation") { report.put("failure_ui", main { uiObservation() }) }
                recover("shell_permission") { if (shellIdentity) ins.uiAutomation.dropShellPermissionIdentity() }
                recover("gesture_observers") { main { gestureObserver?.restore() } }
                recover("window_callback") { main {
                    val window = wrappedWindow
                    val callback = oldCallback
                    if (window != null && callback != null) window.callback = callback
                } }
                recover("event_collector") { collector?.cancelAndJoin() }
                recover("connection") { disconnect?.invoke() }
            }
            updatePreparationTimings()
            report.put("status", if (failure == null) "complete" else if (failure is ObservationIncomplete) "incomplete" else "failed")
                .put("round", currentRound).put("stage", stage).put("finished_ns", now())
                .put("gesture_observer", gestureObserver?.result() ?: JSONObject.NULL)
                .put("touches", JSONArray(touches.values.sortedBy { it.plannedDown }.map { it.result() }))
                .put("recovery", recovery)
            synchronized(eventLock) {
                report.put("events", JSONArray(events.map { (kind, text, at) ->
                    JSONObject().put("kind", kind).put("text", text).put("at_ns", at)
                })).put("omitted_event_records", omittedEvents)
            }
            failure?.let { report.put("error", it.toString()).put("stack", it.stackTraceToString()) }
            // Preserve partial rounds and targets on failure; never leave a stale success report.
            try { File(ctx.filesDir, "candidate-taps.json").writeText(report.toString(2)) }
            catch (error: Throwable) {
                val primary = failure
                if (primary == null) failure = error else if (primary !== error) primary.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }
}
