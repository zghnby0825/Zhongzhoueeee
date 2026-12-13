/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import android.content.Context
import com.dokar.quickjs.QuickJs
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import org.fcitx.fcitx5.android.utils.appContext
import java.security.MessageDigest

/** Grants name an exact caller App and provider version, and are bound to both script contents. */
internal object JsAppServicePermissions {
    private val lock = Any()
    private fun prefs() = appContext.getSharedPreferences("js_app_service_permissions", Context.MODE_PRIVATE)

    fun key(caller: String, app: String, descriptor: JsServiceDescriptor): String = JsonArray(listOf(
        caller, app, descriptor.pluginId, descriptor.serviceId, descriptor.version.toString(),
    ).map(::JsonPrimitive)).toString()

    fun approved(key: String, stamp: String): Boolean = synchronized(lock) {
        prefs().getString(key, null) == stamp
    }

    fun grant(key: String, stamp: String, sourceRevision: Long, ensureCurrent: () -> Unit) = synchronized(lock) {
        JsVoiceServices.withSourceRevision(sourceRevision) {
            ensureCurrent()
            check(prefs().edit().putString(key, stamp).commit()) { "Cannot save service permission" }
        }
    }

    fun revoke(pluginId: String) = synchronized(lock) {
        val edit = prefs().edit()
        prefs().all.keys.forEach { key ->
            val parts = runCatching { Json.parseToJsonElement(key).jsonArray }.getOrNull()
            if (parts == null || parts.getOrNull(0)?.jsonPrimitive?.content == pluginId ||
                parts.getOrNull(2)?.jsonPrimitive?.content == pluginId) edit.remove(key)
        }
        check(edit.commit()) { "Cannot revoke service permission" }
    }
}

/** One App's service bridge; providers always execute with their own settings and credentials. */
internal class JsAppServiceBinding(
    private val callerId: String,
    private val appId: String,
    private val locale: String,
    private val approvals: JsHostApprovalCoordinator,
    private val requirePermission: () -> Unit,
    private val ensureCurrent: () -> Unit,
    private val promptService: suspend (JsServiceDescriptor) -> Boolean,
    private val promptHost: suspend (String, String) -> Boolean,
) {
    private val revision = JsVoiceServices.sourceRevision
    private var descriptors = emptyList<JsServiceDescriptor>()
    private var callerDigest = ""

    suspend fun initialize() {
        checkCurrent()
        val caller = requireNotNull(JsVoiceProviders.specOf(callerId)) { "Caller is not installed" }
        callerDigest = digest(JsVoiceProviders.readScript(caller))
        descriptors = JsVoiceServices.catalog(locale, excludePluginId = callerId)
        checkCurrent()
    }

    fun install(js: QuickJs) {
        js.hostFunction("__n_servicesCatalog") {
            checkCurrent()
            JsonArray(descriptors.map(JsServiceDescriptor::toJson)).toString()
        }
        js.hostAsyncFunction("__n_serviceCall") { args ->
            call(args.getOrNull(0)?.toString().orEmpty(), args.getOrNull(1)?.toString().orEmpty(),
                args.getOrNull(2)?.toString().orEmpty(), args.getOrNull(3)?.toString().orEmpty())
        }
    }

    suspend fun call(providerId: String, serviceId: String, version: String, input: String): String =
        JsVoiceServices.withCurrentSource(revision) {
            currentCoroutineContext().ensureActive()
            requirePermission()
            checkCurrent()
            val descriptor = descriptors.singleOrNull {
                it.pluginId == providerId && it.serviceId == serviceId && it.version.toString() == version
            } ?: error("Service is not available")
            require(input.toByteArray(Charsets.UTF_8).size <= 256 * 1024) { "Service input exceeds its limit" }
            val value = Json.parseToJsonElement(input)
            JsServiceSchema.validate(value, descriptor.input, "input")
            val provider = requireNotNull(JsVoiceProviders.specOf(providerId)) { "Service provider is not installed" }
            val stamp = callerDigest + "/" + digest(JsVoiceProviders.readScript(provider))
            val key = JsAppServicePermissions.key(callerId, appId, descriptor)
            check(approvals.approve(
                host = "service:" + key,
                isApproved = { checkAuthorized(); JsAppServicePermissions.approved(key, stamp) },
                prompt = { checkAuthorized(); promptService(descriptor).also { checkAuthorized() } },
                persist = { JsAppServicePermissions.grant(key, stamp, revision, ::checkAuthorized) },
            )) { "Service permission denied" }
            checkAuthorized()
            val host = JsServiceHost(locale = locale, secretOf = JsVoiceSettingsStore::secret,
                sourceRevision = revision, authorizeHost = { provider, destination ->
                    checkAuthorized()
                    approvals.approve(
                        host = "provider:" + provider + "/" + destination,
                        isApproved = { checkAuthorized(); JsVoiceHostPermissions.isApproved(provider, setOf(destination)) },
                        prompt = { checkAuthorized(); promptHost(provider, destination).also { checkAuthorized() } },
                        // The provider host owns persistence after checking its source lease.
                        persist = {},
                    )
                })
            host.call(descriptor, value).also { checkAuthorized() }
        }

    private fun checkAuthorized() {
        requirePermission()
        checkCurrent()
    }

    private fun checkCurrent() {
        ensureCurrent()
        check(revision == JsVoiceServices.sourceRevision) { "Service source changed; start a new session" }
    }

    private fun digest(script: String): String = MessageDigest.getInstance("SHA-256")
        .digest(script.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
}
