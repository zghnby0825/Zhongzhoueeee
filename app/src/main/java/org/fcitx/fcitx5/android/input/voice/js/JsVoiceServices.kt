/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import com.dokar.quickjs.QuickJs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okio.utf8Size

/**
 * 一个插件通过 `foxy.service.register` 声明出来的服务。
 *
 * 与 Foxy 的差异只在归属：服务永远属于声明它的插件，调用方拿到的 [pluginId] 就是宿主解析位置
 * 与授权校验的依据，脚本自己报的 label 只用于展示。
 */
internal data class JsServiceDescriptor(
    val pluginId: String,
    val pluginLabel: String,
    val serviceId: String,
    val version: Int,
    val label: String,
    val description: String,
    val permissions: List<String> = emptyList(),
    val input: JsonObject? = null,
    val output: JsonObject? = null,
    /** null means absent; an empty list explicitly disables keyboard exposure. */
    val inputModes: List<JsServiceInputMode>? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("pluginId", pluginId)
        put("pluginLabel", pluginLabel)
        put("serviceId", serviceId)
        // 数字而不是字符串：脚本用 item.version === 1 严格比较。
        put("version", JsonPrimitive(version))
        put("label", label)
        put("description", description)
        put("permissions", JsonArray(permissions.map(::JsonPrimitive)))
        input?.let { put("input", it) }
        output?.let { put("output", it) }
        inputModes?.let { put("inputModes", JsonArray(it.map(JsServiceInputMode::toJson))) }
    }
}

/**
 * 版本化插件服务的发现与隔离调用。
 *
 * 发现：每个已安装脚本在自己的 QuickJS 里跑一次顶层代码，读 `__servicesJson()`。
 * 调用：为服务提供方单独起一个 QuickJS，**不**共用调用方的实例——两个插件共享堆就等于
 * 共享内存预算与全局变量，服务方一句 `var foxy` 就能改写调用方状态。
 *
 * 目录是进程内缓存：一次会话里频繁查询（设置页、start 前的解析）不该反复求值全部脚本。
 */
internal object JsVoiceServices {

    /** 服务调用预算。翻译是一次 HTTPS，比单帧音频回调宽松，但必须小于 stop 的 35s。 */
    const val CALL_TIMEOUT_MS = 20_000L

    /** 传给服务的输入上限，同时也是 QuickJS 之间复制一次的边界。 */
    private const val MAX_INPUT_BYTES = 256 * 1024

    private val lock = Mutex()

    private data class Catalog(val revision: Long, val locale: String, val descriptors: List<JsServiceDescriptor>)
    @Volatile
    private var cached: Catalog? = null

    private val sourceLock = Any()
    @Volatile internal var sourceRevision = 0L
        private set
    private val activeCalls = mutableSetOf<Job>()

    /** Source replacement also cancels leases owned by previously configured bindings. */
    fun invalidate() {
        val stale = synchronized(sourceLock) {
            sourceRevision += 1
            cached = null
            activeCalls.toList()
        }
        stale.forEach { it.cancel(CancellationException("Service source changed")) }
    }

    internal suspend fun <T> withCurrentSource(revision: Long, operation: suspend () -> T): T = coroutineScope {
        val job = currentCoroutineContext().job
        synchronized(sourceLock) {
            check(sourceRevision == revision) { "Service source changed; start a new session" }
            activeCalls += job
        }
        try {
            operation().also {
                check(sourceRevision == revision) { "Service source changed; start a new session" }
            }
        } finally { synchronized(sourceLock) { activeCalls -= job } }
    }

    /** Commit a small consent mutation only while its source snapshot is still current. */
    fun <T> withSourceRevision(revision: Long, block: () -> T): T = synchronized(sourceLock) {
        check(revision == sourceRevision) { "Service source changed; start a new session" }
        block()
    }

    /** 读单个脚本声明的服务。脚本坏掉时返回空表，由调用方决定是「没有服务」还是报错。 */
    suspend fun discover(
        script: String,
        pluginId: String,
        pluginLabel: String,
        locale: String,
    ): List<JsServiceDescriptor> {
        val js = JsVoiceRuntime.create()
        return try {
            JsVoiceStubNatives.install(js, locale)
            JsVoiceRuntime.initialize(js, JsVoicePrelude.SOURCE + "\n" + script)
            val descriptors = parseServices(JsVoiceRuntime.withAppExecution(js) {
                js.evaluate<String>("__servicesJson()")
            }, pluginId, pluginLabel)
            if (descriptors.none { it.serviceId == "text.translate" && it.version == 1 && it.inputModes == null }) {
                descriptors
            } else {
                val fields = JsVoiceFields.parse(JsVoiceRuntime.withAppExecution(js) {
                    js.evaluate<String>("__describe(" + JsonPrimitive(locale) + ")")
                })
                descriptors.map { descriptor ->
                    if (descriptor.serviceId != "text.translate" || descriptor.version != 1 || descriptor.inputModes != null) descriptor
                    else descriptor.copy(inputModes = JsServiceInputMode.legacyTranslation(descriptor, fields))
                }
            }
        } finally {
            runCatching { js.close() }
        }
    }

    /**
     * 全部已安装插件声明的服务。
     *
     * [excludePluginId] 用来把调用方自己拿掉：Foxy 里服务方不会看到自己，否则一个插件能给自己
     * 签发「翻译服务提供方」并绕开「必须由别的插件提供」的语义。
     */
    suspend fun catalog(locale: String, excludePluginId: String? = null): List<JsServiceDescriptor> {
        val all = load(locale)
        return if (excludePluginId == null) all else all.filterNot { it.pluginId == excludePluginId }
    }

    private suspend fun load(locale: String): List<JsServiceDescriptor> {
        cached?.takeIf { it.revision == sourceRevision && it.locale == locale }?.let { return it.descriptors }
        return lock.withLock {
            cached?.takeIf { it.revision == sourceRevision && it.locale == locale }?.let { return@withLock it.descriptors }
            val revision = sourceRevision
            val out = collectCatalog(JsVoiceProviders.all()) { spec ->
                discover(JsVoiceProviders.readScript(spec), spec.id, spec.label, locale)
            }
            out.also { if (revision == sourceRevision) cached = Catalog(revision, locale, it) }
        }
    }

    /** Discover each provider independently while preserving cancellation of the caller. */
    internal suspend fun collectCatalog(
        specs: List<JsVoiceProviders.Spec>,
        discoverProvider: suspend (JsVoiceProviders.Spec) -> List<JsServiceDescriptor>,
    ): List<JsServiceDescriptor> {
        val out = mutableListOf<JsServiceDescriptor>()
        specs.forEach { spec ->
            // 一个脚本的服务声明坏了不该拖垮整张目录：跳过它，别的插件照常可选。
            val found = try {
                discoverProvider(spec)
            } catch (_: TimeoutCancellationException) {
                // A provider's own deadline is a discovery failure. An outer deadline or
                // caller cancellation must still escape instead of returning partial data.
                currentCoroutineContext().ensureActive()
                emptyList()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                emptyList()
            }
            out += found
        }
        return out
    }

    internal fun parseServices(raw: String?, pluginId: String, pluginLabel: String): List<JsServiceDescriptor> =
        runCatching { Json.parseToJsonElement(raw ?: "[]").jsonArray }.getOrNull()?.mapNotNull { element ->
            runCatching {
                val obj = element as? JsonObject ?: return@mapNotNull null
                val serviceId = obj.text("id")
                if (serviceId.isBlank()) return@mapNotNull null
                val version = (obj["version"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
                    ?.takeIf { it > 0 } ?: return@mapNotNull null
                fun schema(key: String): JsonObject? = obj[key]?.takeUnless { it == JsonNull }?.let {
                    it as? JsonObject ?: error("Invalid service schema")
                }?.also(JsServiceSchema::declaration)
                val permissions = obj["permissions"]?.let { declared ->
                    val array = declared as? JsonArray ?: error("Invalid service permissions")
                    array.map {
                        (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content
                            ?: error("Invalid service permission")
                    }
                }.orEmpty()
                require(permissions.all { it == "network.request" }) { "Unsupported service permission" }
                val descriptor = JsServiceDescriptor(
                    pluginId = pluginId, pluginLabel = pluginLabel, serviceId = serviceId, version = version,
                    label = obj.text("label"), description = obj.text("description"),
                    permissions = permissions, input = schema("input"), output = schema("output"),
                )
                descriptor.copy(inputModes = JsServiceInputMode.parse(obj["inputModes"], descriptor))
            }.getOrNull()
        }.orEmpty()

    /**
     * 在服务提供方自己的 QuickJS 里执行一次 `handle(context)`。
     *
     * 返回经声明 schema 校验的 JSON 对象文本；无对象返回值同样视为调用失败。
     * [http] 由宿主按提供方的域名授权构造；服务会话本身不允许再发起嵌套调用。
     */
    suspend fun invoke(
        script: String,
        locale: String,
        serviceId: String,
        version: Int,
        input: JsonElement,
        settings: Map<String, String>,
        catalogJson: String,
        http: (suspend (JsonObject) -> String)? = null,
        timeoutMs: Long = CALL_TIMEOUT_MS,
        ensureCurrent: suspend () -> Unit = {},
    ): String {
        require(timeoutMs in 1..JsVoiceRuntime.APP_CALLBACK_MS) { "Invalid service timeout" }
        JsServiceSchema.validate(input, null, "input")
        require(input.toString().utf8Size() <= MAX_INPUT_BYTES) { "Service input exceeds its limit" }
        val js: QuickJs = JsVoiceRuntime.create()
        return try {
            JsVoiceStubNatives.install(js, locale, JsHostSession.SERVICE)
            js.hostFunction("__n_servicesCatalog") { catalogJson }
            js.hostAsyncFunction("__n_serviceCall") { _ ->
                throw IllegalStateException("Nested service calls are not supported")
            }
            // Initialization keeps the inert describe bindings: top-level code cannot send data.
            JsVoiceRuntime.initialize(js, JsVoicePrelude.SOURCE + "\n" + script)
            val declared = parseServices(JsVoiceRuntime.withAppExecution(js) {
                js.evaluate<String>("__servicesJson()")
            }, "", "")
            val descriptor = declared.firstOrNull { it.serviceId == serviceId && it.version == version }
                ?: throw IllegalStateException("Service is not provided by this plugin: " + serviceId)
            JsServiceSchema.validate(input, descriptor.input, "input")
            if (http != null) {
                js.hostAsyncFunction("__n_appHttp") { args ->
                    ensureCurrent()
                    check("network.request" in descriptor.permissions) { "Service does not declare network.request" }
                    http(parseOptions(text(args, 0))).also { ensureCurrent() }
                }
            }
            installJsAppDelay(js, ensureCurrent)
            ensureCurrent()
            val appExecution = timeoutMs > CALL_TIMEOUT_MS
            if (appExecution) JsVoiceRuntime.prepareAppCallbacks(js)
            else js.evaluationTimeoutMillis = timeoutMs
            val arg = buildJsonObject {
                put("serviceId", serviceId)
                put("version", JsonPrimitive(version))
                put("input", input)
                put("settings", buildJsonObject { settings.forEach { (key, value) -> put(key, value) } })
            }
            val evaluate: suspend (String) -> String? = { code ->
                if (appExecution) JsVoiceRuntime.withAppExecution(js) { js.evaluate<String>(code) }
                else js.evaluate<String>(code)
            }
            val outcome = JsVoiceInvoker.call(
                evaluate = evaluate,
                name = "service",
                argJson = arg.toString(),
                timeoutMs = timeoutMs,
                cleanupEvaluate = { code ->
                    if (appExecution && JsVoiceRuntime.isAppExecutionPoisoned(js)) null else evaluate(code)
                },
            )
            outcome.error?.let { throw IllegalStateException(it) }
            val result = JsServiceSchema.validate(outcome.result, descriptor.output, "output")
            require(result.toString().utf8Size() <= MAX_INPUT_BYTES) { "Service output exceeds its limit" }
            ensureCurrent()
            result.toString()
        } finally {
            runCatching { js.close() }
        }
    }

    private fun parseOptions(raw: String): JsonObject =
        runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrElse {
            throw IllegalArgumentException("Invalid HTTP options")
        }

    private fun text(args: Array<Any?>, index: Int): String = args.getOrNull(index)?.toString().orEmpty()
}

/**
 * 一次语音会话里的服务授权视图。
 *
 * 「能调用谁」不是脚本自己说了算：候选来自服务目录，选择来自用户在设置里存的 serviceSelect 值，
 * 两者交叉出来的集合才允许调用。这样即使脚本把 `translationProvider` 写死成别人的 ID，
 * 只要用户没选过，调用就会在这里被拒。
 */
internal class JsVoiceServiceBinding(
    private val callerId: String,
    private val locale: String,
    private val http: OkHttpClient,
    private val secretOf: (pluginId: String, field: String) -> String?,
) {
    @Volatile
    private var descriptors: List<JsServiceDescriptor> = emptyList()

    private data class ServiceKey(val id: String, val version: Int)
    private val sourceRevision = JsVoiceServices.sourceRevision
    @Volatile private var grants: Map<ServiceKey, Set<String>> = emptyMap()

    /** 传给 `foxy.services.list()` 的目录，不含调用方自己。 */
    fun catalogJson(): String = JsonArray(descriptors.map { it.toJson() }).toString()

    /**
     * 按当前设置重算可调用集合。
     *
     * 空值语义与 Foxy 对齐：目录里恰好只有一个提供方时自动选它，多于一个则必须由用户
     * 在设置里明确选择——脚本因此可以「不配置也能用单插件」，又不会在多提供方时静默选错。
     */
    fun update(fields: List<JsVoiceField>, values: Map<String, String>, catalog: List<JsServiceDescriptor>) {
        descriptors = catalog.filterNot { it.pluginId == callerId }
        val next = mutableMapOf<ServiceKey, Set<String>>()
        fields.filter { it.kind == JsVoiceField.KIND_SERVICE_SELECT }.forEach { field ->
            val candidates = descriptors.filter {
                it.serviceId == field.serviceId && it.version.toString() == field.serviceVersion
            }
            val chosen = values[field.key].orEmpty()
            val selected = when {
                chosen.isNotBlank() -> candidates.firstOrNull { it.pluginId == chosen }
                candidates.size == 1 -> candidates.first()
                else -> null
            } ?: return@forEach
            val key = ServiceKey(field.serviceId, selected.version)
            next[key] = next[key].orEmpty() + selected.pluginId
        }
        grants = next
    }

    /**
     * `foxy.services.call` 的宿主侧实现：校验授权、定位提供方插件、在它自己的 QuickJS 里执行。
     */
    suspend fun call(providerId: String, serviceId: String, versionText: String, inputJson: String): String {
        if (providerId == callerId) throw IllegalStateException("A plugin cannot call its own service")
        val version = versionText.trim().toIntOrNull()
            ?: throw IllegalArgumentException("Invalid service version")
        if (descriptors.none { it.pluginId == providerId && it.serviceId == serviceId && it.version == version }) {
            throw IllegalStateException("Service is not available: " + serviceId + " v" + version)
        }
        check(sourceRevision == JsVoiceServices.sourceRevision) { "Service source changed; start a new session" }
        if (grants[ServiceKey(serviceId, version)]?.contains(providerId) != true) {
            throw IllegalStateException("Service provider is not selected in this plugin's settings")
        }
        // Preserve the inexpensive availability failure before refreshing the shared catalog.
        checkNotNull(JsVoiceProviders.specOf(providerId)) { "Service provider plugin is not installed" }
        require(inputJson.utf8Size() <= 256 * 1024) { "Service input exceeds its limit" }
        val input = try { Json.parseToJsonElement(inputJson) } catch (_: Exception) {
            throw IllegalArgumentException("Service input must be a JSON object")
        }
        val descriptor = descriptors.first { it.pluginId == providerId && it.serviceId == serviceId && it.version == version }
        return JsServiceHost(locale, http, secretOf, sourceRevision = sourceRevision).call(
            descriptor, input, timeoutMs = JsVoiceServices.CALL_TIMEOUT_MS,
        )
    }
}
