package org.fcitx.fcitx5.android.input

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.SystemClock
import android.os.Handler
import android.os.HandlerThread
import android.text.Editable
import android.text.TextWatcher
import android.view.ContextThemeWrapper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.FrameMetrics
import android.view.ViewTreeObserver
import android.view.inputmethod.InputMethodManager
import android.view.inspector.WindowInspector
import android.widget.EditText
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.*
import org.fcitx.directrime.Native
import org.fcitx.fcitx5.android.daemon.FcitxDaemon
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.stats.InputStats
import org.fcitx.fcitx5.android.data.theme.ThemePreset
import org.fcitx.fcitx5.android.input.candidates.CandidateItemUi
import org.fcitx.fcitx5.android.input.candidates.floating.FloatingCandidatesMode
import org.fcitx.fcitx5.android.input.config.ConfigProvider
import org.fcitx.fcitx5.android.input.config.ConfigProviders
import org.fcitx.fcitx5.android.input.keyboard.*
import org.fcitx.fcitx5.android.ui.main.settings.im.RimeImportActivity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MacroAndPipelinePerfTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val arguments = InstrumentationRegistry.getArguments()
    private val restartTiming = arguments.getString("restartTiming", "after_up")!!
    private val chinese = arguments.getString("workload") == "chinese"
    private val result = JSONObject()
    private val trials = JSONArray()
    private val touches = ConcurrentHashMap<Long, Touch>()
    private var inputView: InputView? = null
    private var wrappedWindow: Window? = null
    private var originalCallback: Window.Callback? = null
    private var restartCallback: (() -> Unit)? = null
    private fun now() = SystemClock.elapsedRealtimeNanos()
    private fun shell(command: String) = instrumentation.uiAutomation.executeShellCommand(command).use {
        FileInputStream(it.fileDescriptor).bufferedReader().use { reader -> reader.readText().trim() }
    }
    private fun save() = File(context.getExternalFilesDir(null), "macro-pipeline-perf.json").writeText(result.toString(2))
    private fun onMain(action: () -> Unit) {
        var failure: Throwable? = null
        instrumentation.runOnMainSync { try { action() } catch (error: Throwable) { failure = error } }
        failure?.let { throw it }
    }
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }
    private fun await(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 30_000
        while (!condition()) {
            check(SystemClock.uptimeMillis() < deadline) { message }
            SystemClock.sleep(20)
        }
    }
    private class Target(val view: View, val bounds: Rect)
    private class Touch(val label: String, val target: Target, val planned: Long, val restart: Boolean = false) {
        var down = 0L
        var up = 0L
        @Volatile var receivedDown = 0L
        @Volatile var receivedUp = 0L
        @Volatile var returnedUp = 0L
        @Volatile var valid = false
        val completed = CountDownLatch(1)
        fun json() = JSONObject().put("key", label).put("planned_down_ns", planned)
            .put("injected_down_ns", down).put("injected_up_ns", up)
            .put("window_down_ns", receivedDown).put("window_up_ns", receivedUp)
            .put("window_up_return_ns", returnedUp).put("geometry_valid", valid)
    }
    private fun target(label: String): Target {
        val root = checkNotNull(inputView)
        val specialId = when (label) {
            "shift" -> R.id.button_caps
            "backspace" -> R.id.button_backspace
            else -> null
        }
        val view = if (specialId != null) descendants(root).filterIsInstance<KeyView>()
            .first { it.isShown && it.def.viewId == specialId } else {
            val text = descendants(root).filterIsInstance<AutoScaleTextView>()
                .first { it.isShown && it.text.toString().equals(label, ignoreCase = true) }
            generateSequence(text as View) { it.parent as? View }.filterIsInstance<KeyView>().first()
        }
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        return Target(view, Rect(location[0], location[1], location[0] + view.width, location[1] + view.height))
    }
    private fun wrapWindow() {
        val window = checkNotNull(inputView).service.window.window!!
        if (wrappedWindow === window) return
        wrappedWindow?.callback = originalCallback
        val previous = window.callback
        originalCallback = previous
        wrappedWindow = window
        window.callback = object : Window.Callback by previous {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                val touch = touches[event.downTime]
                if (touch != null && event.actionMasked == MotionEvent.ACTION_DOWN) {
                    touch.receivedDown = now()
                    val location = IntArray(2)
                    touch.target.view.getLocationOnScreen(location)
                    touch.valid = touch.target.view.isAttachedToWindow && touch.target.view.isShown &&
                        event.rawX >= location[0] && event.rawX < location[0] + touch.target.view.width &&
                        event.rawY >= location[1] && event.rawY < location[1] + touch.target.view.height
                    if (touch.restart && restartTiming == "before_down") restartCallback?.invoke()
                }
                if (touch != null && event.actionMasked == MotionEvent.ACTION_UP) touch.receivedUp = now()
                return try { previous.dispatchTouchEvent(event) } finally {
                    if (touch != null && event.actionMasked == MotionEvent.ACTION_UP) {
                        touch.returnedUp = now()
                        if (touch.restart && restartTiming == "after_up") restartCallback?.invoke()
                        touch.completed.countDown()
                    }
                }
            }
        }
    }
    private fun injectTouches(labels: List<String>, targets: Map<String, Target>, cadence: Long,
        restart: Boolean = false): List<Touch> {
        val planned = now() + 800_000_000L
        val uptime = SystemClock.uptimeMillis() + 800L
        val records = labels.mapIndexed { index, label ->
            Touch(label, targets.getValue(label), planned + index * cadence * 1_000_000L,
                restart && (index + 1) % 4 == 0)
        }
        val plan = JSONArray(records.mapIndexed { index, touch ->
            val identity = uptime + index * cadence
            check(touches.putIfAbsent(identity, touch) == null)
            JSONObject().put("id", identity).put("planned", touch.planned)
                .put("x", touch.target.bounds.exactCenterX()).put("y", touch.target.bounds.exactCenterY())
        })
        val encoded = android.util.Base64.encodeToString(plan.toString().toByteArray(), android.util.Base64.NO_WRAP)
        val apk = shell("pm path ${context.packageName}.test").removePrefix("package:")
        require(apk.matches(Regex("[A-Za-z0-9_./~=-]+")))
        val applicationApk = context.applicationInfo.sourceDir
        require(applicationApk.matches(Regex("[A-Za-z0-9_./~=-]+")))
        val output = JSONArray(shell("env CLASSPATH=$apk:$applicationApk app_process /system/bin org.fcitx.fcitx5.android.input.MacroPerfShellInjector $encoded"))
        check(output.length() == records.size)
        records.forEachIndexed { index, touch ->
            touch.down = output.getJSONObject(index).getLong("down")
            touch.up = output.getJSONObject(index).getLong("up")
            finishTouch(touch)
        }
        return records
    }
    private fun finishTouch(touch: Touch) {
        check(touch.completed.await(30, TimeUnit.SECONDS)) { "Missing touch: ${touch.label}" }
        check(touch.valid) { "Wrong target: ${touch.label}" }
        check(touch.receivedDown > 0 && touch.receivedUp >= touch.receivedDown)
        check(touch.up - touch.down >= 20_000_000L)
    }

    @Test fun measure(): Unit = runBlocking {
        require(restartTiming in listOf("before_down", "after_up"))
        result.put("source", BuildConfig.BUILD_GIT_HASH).put("label", arguments.getString("label", "baseline"))
            .put("restart_timing", restartTiming)
            .put("clock", "SystemClock.elapsedRealtimeNanos")
            .put("endpoint", if (chinese) "owner sendKey/native timings; panel/draw observations and Window FrameMetrics; not key-to-presentation latency"
                else "same-process EditText TextWatcher; CPU-side, not display presentation")
            .put("protocol", if (chinese) "configured MacroKey layout; copied current profile; API append/backspace/retype, then >=22ms touch holds at 120/35ms; two touch rounds; no restartInput during trials"
                else "cached-target InputManager async; >=22ms actual DOWN hold; ABBA; restartInput every four keys")
            .put("trials", trials)
        val prefs = AppPrefs.getInstance()
        val oldProvider = ConfigProviders.provider
        val oldMode = prefs.candidates.mode.getValue()
        val oldPopup = prefs.keyboard.popupOnKeyPress.getValue()
        val oldShow = shell("settings get secure show_ime_with_hard_keyboard")
        require(oldShow == "null" || oldShow.toIntOrNull() != null)
        val stats = InputStats.get(context)
        val oldStats = withTimeout(30_000) { stats.settings.first { it.loaded } }.enabled
        result.put("original_settings", JSONObject().put("candidate_mode", oldMode.toString())
            .put("popup", oldPopup).put("statistics", oldStats).put("hardware_keyboard_ime", oldShow))
        val connection = FcitxDaemon.connect(javaClass.name)
        val profile = "macro-perf-${System.currentTimeMillis()}"
        var previousProfile: String? = null
        var parkingCreated = false
        val parkingProfile = "$profile-parking"
        var sourceDirectory: File? = null
        var created = false
        var activity: RimeImportActivity? = null
        var editor: EditText? = null
        var watcher: TextWatcher? = null
        val changes = mutableListOf<Pair<String, Long>>()
        val restartRecords = mutableListOf<JSONObject>()
        try {
            check(shell("settings get secure default_input_method") ==
                "${context.packageName}/${FcitxInputMethodService::class.java.name}") {
                "Select the installed debug IME before running this dedicated probe"
            }
            stats.setEnabled(false)
            connection.runOnReady {
                val state = getAddonSubConfig("rime", "profile-manager")
                previousProfile = state["Current"].value
                if (chinese) {
                    fun decode(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray().toString(Charsets.UTF_8)
                    sourceDirectory = state["PathsV2"].value.lineSequence().map { it.split('|', limit = 2) }
                        .first { decode(it[0]) == previousProfile }.let { File(decode(it[1])) }
                }
                result.put("original_profile", previousProfile)
                save()
                if (chinese) {
                    setAddonSubConfig("rime", "profile-manager", RawConfig(arrayOf(RawConfig("Action", "create"), RawConfig("Name", parkingProfile))))
                    parkingCreated = true
                }
                setAddonSubConfig("rime", "profile-manager", RawConfig(arrayOf(RawConfig("Action", "create"), RawConfig("Name", profile))))
                check(getAddonSubConfig("rime", "profile-manager")["Profiles"].value.lineSequence().contains(profile))
                created = true
            }
            val directory = File(context.getExternalFilesDir(null), "data/$profile")
            val smokeDirectory = if (chinese) File(context.getExternalFilesDir(null), "data/$parkingProfile") else directory
            instrumentation.context.assets.list("smoke")!!.forEach { name ->
                instrumentation.context.assets.open("smoke/$name").use { source -> File(smokeDirectory, name).outputStream().use { source.copyTo(it) } }
            }
            if (chinese) {
                connection.runOnReady {
                    setAddonSubConfig("rime", "profile-manager", RawConfig(arrayOf(RawConfig("Action", "switch"), RawConfig("Name", parkingProfile))))
                }
                check(checkNotNull(sourceDirectory).copyRecursively(directory, overwrite = true))
                result.put("fixture", "copy of configured profile after native owner closed it; disposable dictionaries")
                    .put("source_directory", sourceDirectory!!.absolutePath)
                val files = JSONArray()
                directory.walkTopDown().filter { it.isFile && (it.extension == "yaml" || it.extension == "gram" || it.name.endsWith(".bin")) }.forEach { file ->
                    val digest = MessageDigest.getInstance("SHA-256")
                    file.inputStream().use { input -> val buffer = ByteArray(262144); while (true) {
                        val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count)
                    } }
                    files.put(JSONObject().put("path", file.relativeTo(directory).path).put("bytes", file.length())
                        .put("sha256", digest.digest().joinToString("") { "%02x".format(it) }))
                }
                result.put("fixture_files", files)
            }
            connection.runOnReady {
                setAddonSubConfig("rime", "profile-manager", RawConfig(arrayOf(RawConfig("Action", "switch"), RawConfig("Name", profile))))
                check(getAddonSubConfig("rime", "profile-manager")["Current"].value == profile)
            }
            val activeLayout = if (chinese) checkNotNull(oldProvider.textKeyboardLayoutFile()) else null
            val layoutText = activeLayout?.readText() ?: shell("cat /data/local/tmp/sandy_user_layout.json")
            result.put("layout_source", activeLayout?.absolutePath ?: "/data/local/tmp/sandy_user_layout.json")
                .put("layout_sha256", MessageDigest.getInstance("SHA-256").digest(layoutText.toByteArray()).joinToString("") { "%02x".format(it) })
            val source = Json.parseToJsonElement(layoutText).jsonObject
            val macroRows = source.getValue("rime").jsonObject.getValue("wanxiang").jsonArray
            var converted = 0
            val alphabetRows = JsonArray(macroRows.map { row -> JsonArray(row.jsonArray.map { key ->
                val item = key.jsonObject
                val label = item["label"]?.jsonPrimitive?.content.orEmpty()
                if (item["type"]?.jsonPrimitive?.content == "MacroKey" && label.matches(Regex("[A-Za-z]"))) {
                    converted++
                    buildJsonObject {
                        put("type", "AlphabetKey"); put("main", label)
                        put("alt", item["swipeDownLabel"] ?: JsonPrimitive(""))
                        for (name in listOf("weight", "rowHeightPercent")) item[name]?.let { put(name, it) }
                    }
                } else item
            }) })
            check(converted == 26)
            result.put("converted_letters", if (chinese) 0 else converted)
            if (!chinese) result.put("fixture", "bundled direct_smoke; isolated disposable profile; ASCII typing")
            shell("input keyevent KEYCODE_WAKEUP")
            shell("settings put secure show_ime_with_hard_keyboard 1")
            onMain {
                prefs.candidates.mode.setValue(FloatingCandidatesMode.Disabled)
                prefs.keyboard.popupOnKeyPress.setValue(false)
            }
            activity = instrumentation.startActivitySync(Intent(context, RimeImportActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as RimeImportActivity
            val host = checkNotNull(activity)
            val field = host.findViewById<EditText>(R.id.direct_rime_test_editor)
            editor = field
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            onMain {
                field.requestFocus()
                imm.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
                watcher = object : TextWatcher {
                    override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) {}
                    override fun afterTextChanged(text: Editable?) { changes.add(text.toString() to now()) }
                }
                field.addTextChangedListener(watcher)
            }
            await("IME visible on test editor") {
                onMain { inputView = WindowInspector.getGlobalWindowViews().asSequence().flatMap(::descendants)
                    .filterIsInstance<InputView>().firstOrNull { it.isShown && it.service.isInputViewShown } }
                inputView != null
            }
            restartCallback = {
                restartRecords.add(JSONObject().put("started_ns", now()))
                imm.restartInput(field)
            }
            suspend fun prepareLayout(kind: String): Map<String, Target> {
                val rows = if (kind == "macro") macroRows else alphabetRows
                val layout = buildJsonObject { put("default", rows); put("rime", rows) }
                onMain {
                    ConfigProviders.provider = object : ConfigProvider by oldProvider {
                        override fun textKeyboardLayoutFile(): File? = null
                        override fun textKeyboardLayoutJson() = layout
                    }
                    TextKeyboard.clearCachedKeyDefLayouts()
                    descendants(checkNotNull(inputView)).filterIsInstance<TextKeyboard>().forEach { it.refreshStyle() }
                    TextKeyboard.clearCapsStateOnAll()
                    field.setText("")
                    imm.restartInput(field)
                }
                SystemClock.sleep(250)
                connection.runOnReady { reset(); setRimeOption("ascii_mode", true) }
                instrumentation.waitForIdleSync()
                val targets = mutableMapOf<String, Target>()
                onMain {
                    val definitions = TextKeyboard.getLayout(TextKeyboardLayoutState(TextKeyboard.ime)).flatten()
                    check(definitions.filterIsInstance<AlphabetKey>().size == if (kind == "alphabet") 26 else 0)
                    wrapWindow()
                    for (label in "helowrdni".map { it.toString() }.distinct() + "shift") targets[label] = target(label)
                    changes.clear(); restartRecords.clear()
                }
                return targets
            }
            if (chinese) {
                measureChinese(connection, field, imm)
                result.put("completed", true)
                return@runBlocking
            }
            for (cadence in listOf(120L, 35L)) for (restart in listOf(false, true)) {
                for ((round, kind) in listOf("alphabet", "macro", "macro", "alphabet").withIndex()) {
                    val targets = prepareLayout(kind)
                    val word = "helloworld"
                    val recorded = injectTouches(word.map { it.toString() }, targets, cadence, restart)
                    SystemClock.sleep(350)
                    onMain {
                        trials.put(JSONObject().put("kind", kind).put("cadence_ms", cadence).put("restart", restart).put("round", round)
                            .put("expected", word).put("actual", field.text.toString())
                            .put("touches", JSONArray(recorded.map { it.json() }))
                            .put("changes", JSONArray(changes.map { JSONObject().put("text", it.first).put("time_ns", it.second) }))
                            .put("restarts", JSONArray(restartRecords)))
                    }
                    save()
                }
            }
            val shifts = JSONArray()
            result.put("shift_trials", shifts)
            repeat(5) {
                val targets = prepareLayout("macro")
                val shift = injectTouches(listOf("shift"), targets, 35L).single()
                SystemClock.sleep(100)
                val letters = injectTouches(listOf("h", "e"), targets, 35L)
                SystemClock.sleep(250)
                onMain { shifts.put(JSONObject().put("expected", "He").put("actual", field.text.toString())
                    .put("touches", JSONArray(listOf(shift.json()) + letters.map { it.json() }))) }
                save()
            }
            onMain {
                val themed = ContextThemeWrapper(context, R.style.Theme_InputViewTheme)
                val items = List(8) { index -> CandidateItemUi(themed, ThemePreset.MaterialLight).apply {
                    updateCandidate(CandidateWord("", "候选文本$index", "comment$index"))
                } }
                val bitmap = Bitmap.createBitmap(220, 100, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                fun layout(item: CandidateItemUi) {
                    item.root.measure(View.MeasureSpec.makeMeasureSpec(220, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY))
                    item.root.layout(0, 0, 220, 100)
                }
                items.forEach { layout(it); it.root.draw(canvas) }
                var requests = 0
                val durations = JSONArray()
                repeat(64) { iteration ->
                    val began = now()
                    for (item in items) {
                        item.setActive(iteration % 2 == 0)
                        if (item.root.isLayoutRequested) requests++
                        layout(item)
                        item.root.draw(canvas)
                    }
                    durations.put(now() - began)
                }
                result.put("highlight", JSONObject().put("toggles", 512).put("layout_requests", requests).put("eight_item_pass_ns", durations))
                bitmap.recycle()
            }
            result.put("completed", true)
        } catch (error: Throwable) {
            result.put("error", error.stackTraceToString())
            throw error
        } finally {
            var restoreFailure: Throwable? = null
            suspend fun restore(action: suspend () -> Unit) {
                try { action() } catch (error: Throwable) {
                    if (restoreFailure == null) restoreFailure = error else restoreFailure!!.addSuppressed(error)
                }
            }
            restore { onMain {
                wrappedWindow?.callback = originalCallback
                editor?.removeTextChangedListener(watcher)
                ConfigProviders.provider = oldProvider
                TextKeyboard.cachedLayoutJsonMap = null
                TextKeyboard.clearCachedKeyDefLayouts()
                prefs.candidates.mode.setValue(oldMode)
                prefs.keyboard.popupOnKeyPress.setValue(oldPopup)
                activity?.finish()
            } }
            restore { connection.runOnReady {
                previousProfile?.let { name ->
                    setAddonSubConfig("rime", "profile-manager", RawConfig(arrayOf(RawConfig("Action", "switch"), RawConfig("Name", name))))
                    check(getAddonSubConfig("rime", "profile-manager")["Current"].value == name)
                }
                if (created) setAddonSubConfig("rime", "profile-manager", RawConfig(arrayOf(RawConfig("Action", "delete"), RawConfig("Name", profile))))
                if (parkingCreated) setAddonSubConfig("rime", "profile-manager", RawConfig(arrayOf(RawConfig("Action", "delete"), RawConfig("Name", parkingProfile))))
            } }
            restore { stats.setEnabled(oldStats) }
            restore {
                if (oldShow == "null") shell("settings delete secure show_ime_with_hard_keyboard")
                else shell("settings put secure show_ime_with_hard_keyboard $oldShow")
                check(shell("settings get secure show_ime_with_hard_keyboard") == oldShow)
            }
            instrumentation.uiAutomation.dropShellPermissionIdentity()
            FcitxDaemon.disconnect(javaClass.name)
            result.put("restored", restoreFailure == null)
            restoreFailure?.let { result.put("restore_error", it.stackTraceToString()) }
            save()
            restoreFailure?.let { throw it }
        }
    }

    private suspend fun measureChinese(connection: org.fcitx.fcitx5.android.daemon.FcitxConnection,
        field: EditText, imm: InputMethodManager) = coroutineScope {
        val samples = JSONArray()
        val events = JSONArray()
        val draws = JSONArray()
        val frames = java.util.concurrent.ConcurrentLinkedQueue<JSONObject>()
        result.put("workload", "configured-wanxiang-macro").put("api_keys", samples)
            .put("panel_events", events).put("draws", draws).put("touch_trials", trials)
            .put("diagnostics_enabled", BuildConfig.INPUT_DIAGNOSTICS)
            .put("native_timing_fields", JSONArray(listOf("core_wall_ns", "read_commit_ns", "read_context_ns", "read_status_ns", "input_tabs_ns", "core_cpu_ns", "minor_faults", "major_faults", "voluntary_switches", "involuntary_switches", "io_open_ns", "io_read_ns", "io_write_ns", "io_sync_ns", "io_stat_ns", "io_calls")))
        onMain {
            TextKeyboard.clearCachedKeyDefLayouts()
            descendants(checkNotNull(inputView)).filterIsInstance<TextKeyboard>().forEach { it.refreshStyle() }
            TextKeyboard.clearCapsStateOnAll()
            field.setText("")
            imm.restartInput(field)
        }
        delay(500)
        connection.runOnReady { reset(); check(setRimeOption("ascii_mode", false)) }
        val definitions = TextKeyboard.getLayout(TextKeyboardLayoutState(TextKeyboard.ime)).flatten()
        check(definitions.none { it is AlphabetKey }) { "Chinese primary workload must use the configured MacroKey layout" }
        result.put("macro_key_count", definitions.count { it is MacroKey })
        val inputs = listOf("nihao", "zhongzhoushurufa", "cangmangdetianyashiwodeaimianyandeqingshanjiaoxiahuazhengkai")
        val references = mutableMapOf<String, Pair<String, List<String>>>()
        val dispatcher = checkNotNull(connection.interactiveDispatcher)
        for (round in 0..2) for (input in inputs) {
            connection.runOnReady { reset(); setRimeOption("ascii_mode", false) }
            val sequence = input.map { it.toString() } + List(minOf(8, input.length)) { "BackSpace" } + input.takeLast(minOf(8, input.length)).map { it.toString() }
            for ((index, key) in sequence.withIndex()) {
                val queued = now()
                val sample = withContext(dispatcher) {
                    val began = now()
                    connection.runOnReady {
                        sendKey(key, KeyState.Virtual.state)
                        val ended = now()
                        val timing = Native.operationTiming()
                        JSONObject().put("round", round).put("warmup", round == 0).put("input", input)
                            .put("index", index).put("key", key).put("started_ns", began)
                            .put("owner_dispatch_ns", began - queued).put("adapter_ns", ended - began)
                            .put("timing", JSONArray(timing.toList())).put("preedit", inputPanelCached.preedit.toString())
                    }
                }
                samples.put(sample)
                delay(5)
            }
            val words = connection.runOnReady { getCandidates(0, 5) }
            check(words.isNotEmpty()) { "Chinese input produced no candidates: $input" }
            check(words.any { word -> word.text.any { it.code in 0x3400..0x9fff } })
            references[input] = connection.runImmediately { inputPanelCached.preedit.toString() } to words.map { it.text }
            save()
        }
        val frameThread = HandlerThread("chinese-perf-frames").apply { start() }
        val window = checkNotNull(inputView).service.window.window!!
        var trialId = "idle"
        val listener = ViewTreeObserver.OnDrawListener {
            draws.put(JSONObject().put("trial", trialId).put("time_ns", now())
                .put("preedit", connection.runImmediately { inputPanelCached.preedit.toString() }))
        }
        val frameListener = Window.OnFrameMetricsAvailableListener { _, metrics, dropped ->
            frames.add(JSONObject().put("intended_vsync_ns", metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP))
                .put("total_ns", metrics.getMetric(FrameMetrics.TOTAL_DURATION))
                .put("layout_measure_ns", metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION))
                .put("draw_ns", metrics.getMetric(FrameMetrics.DRAW_DURATION))
                .put("sync_ns", metrics.getMetric(FrameMetrics.SYNC_DURATION)).put("dropped_reports", dropped))
        }
        val collector = launch(Dispatchers.Main.immediate) {
            connection.runImmediately { eventFlow }.collect { event ->
                if (event is FcitxEvent.InputPanelEvent) events.put(JSONObject().put("trial", trialId)
                    .put("time_ns", now()).put("preedit", event.data.preedit.toString()))
            }
        }
        try {
            onMain { checkNotNull(inputView).viewTreeObserver.addOnDrawListener(listener)
                window.addOnFrameMetricsAvailableListener(frameListener, Handler(frameThread.looper)) }
            for (cadence in listOf(120L, 35L)) for (round in 0..1) for (input in listOf(inputs.first(), inputs.last())) {
                connection.runOnReady { reset(); setRimeOption("ascii_mode", false) }
                delay(350)
                val sequence = input.map { it.toString() } + List(minOf(8, input.length)) { "backspace" } + input.takeLast(minOf(8, input.length)).map { it.toString() }
                val targets = mutableMapOf<String, Target>()
                onMain { wrapWindow(); sequence.distinct().forEach { targets[it] = target(it) }
                    trialId = "$cadence/$round/$input" }
                val recorded = injectTouches(sequence, targets, cadence)
                delay(1500)
                val words = connection.runOnReady { getCandidates(0, 5) }
                val preedit = connection.runImmediately { inputPanelCached.preedit.toString() }
                val reference = references.getValue(input)
                val binding = JSONObject()
                onMain {
                    val service = checkNotNull(inputView).service
                    val jobs = service.javaClass.getDeclaredField("jobs").apply { isAccessible = true }.get(service)
                    binding.put("editor_text", field.text.toString())
                        .put("editor_has_focus", field.hasFocus())
                        .put("input_connection", service.currentInputConnection != null)
                        .put("view_is_current", service.inputView === inputView)
                        .put("service_state", service.lifecycle.currentState.name)
                        .put("service_jobs", jobs.toString().take(1000))
                }
                withContext(dispatcher) {
                    connection.runOnReady {
                        binding.put("generation", inputSession).put("accepts_input", acceptsInput)
                            .put("current_ime", inputMethodEntryCached.uniqueName)
                    }
                }
                trials.put(JSONObject().put("id", trialId).put("kind", "macro").put("input", input)
                    .put("cadence_ms", cadence).put("round", round).put("touches", JSONArray(recorded.map { it.json() }))
                    .put("final_preedit", preedit).put("candidates", JSONArray(words.map { it.text }))
                    .put("expected_preedit", reference.first).put("expected_candidates", JSONArray(reference.second))
                    .put("matches_api_reference", preedit == reference.first && words.map { it.text } == reference.second)
                    .put("binding", binding))
                if (words.isEmpty()) {
                    instrumentation.uiAutomation.takeScreenshot()?.let { image ->
                        File(context.getExternalFilesDir(null), "macro-pipeline-failure.png").outputStream().use {
                            image.compress(Bitmap.CompressFormat.PNG, 100, it)
                        }
                        image.recycle()
                    }
                }
                check(words.isNotEmpty()) { "Touch workload ended without candidates: $trialId" }
                save()
            }
            result.put("model_mapped", File("/proc/self/maps").readText().contains(".gram"))
        } finally {
            collector.cancelAndJoin()
            onMain { checkNotNull(inputView).viewTreeObserver.removeOnDrawListener(listener)
                window.removeOnFrameMetricsAvailableListener(frameListener) }
            frameThread.quitSafely()
            frameThread.join(5000)
            result.put("frames", JSONArray(frames.toList()))
        }
    }
}
