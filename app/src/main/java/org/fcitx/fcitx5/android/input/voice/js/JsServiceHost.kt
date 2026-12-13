/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import okhttp3.CookieJar
import okhttp3.OkHttpClient

/**
 * Execution shared by voice serviceSelect, App service grants and an explicitly selected native mode.
 * Callers check their own service grant; this owner never borrows their settings, credentials or hosts.
 */
internal class JsServiceHost(
    private val locale: String,
    http: OkHttpClient = JsAppHttp.CLIENT,
    private val secretOf: (pluginId: String, field: String) -> String?,
    private val authorizeHost: (suspend (providerId: String, host: String) -> Boolean)? = null,
    private val sourceRevision: Long = JsVoiceServices.sourceRevision,
) {
    // An injected transport may come from an App; its session cookies never cross this boundary.
    private val http = http.newBuilder().cookieJar(CookieJar.NO_COOKIES).build()

    suspend fun call(
        descriptor: JsServiceDescriptor,
        input: JsonElement,
        timeoutMs: Long = JsVoiceRuntime.APP_CALLBACK_MS,
    ): String = JsVoiceServices.withCurrentSource(sourceRevision) {
        ensureCurrent()
        val catalog = JsVoiceServices.catalog(locale)
        ensureCurrent()
        val current = catalog.firstOrNull {
            it.pluginId == descriptor.pluginId && it.serviceId == descriptor.serviceId && it.version == descriptor.version
        } ?: error("Service is not available: " + descriptor.serviceId + " v" + descriptor.version)
        check(current == descriptor) { "Service descriptor changed; start a new session" }
        val spec = JsVoiceProviders.specOf(current.pluginId) ?: error("Service provider plugin is not installed")
        val script = JsVoiceProviders.readScript(spec)
        val fields = JsVoiceScript.describe(script, locale)
        val settings = JsVoiceFields.currentValues(fields, JsVoiceSettingsStore.values(spec.id))
        ensureCurrent()
        JsVoiceServices.invoke(
            script = script, locale = locale, serviceId = current.serviceId, version = current.version,
            input = input, settings = settings,
            catalogJson = JsonArray(catalog.filterNot { it.pluginId == spec.id }.map { it.toJson() }).toString(),
            timeoutMs = timeoutMs, ensureCurrent = ::ensureCurrent,
            http = { options ->
                ensureCurrent()
                check("network.request" in current.permissions) { "Service does not declare network.request" }
                val destination = JsAppEndpointPolicy(spec.hosts, settings).checkUrl(options.text("url"))
                val host = destination.host.trimEnd('.')
                if (!JsVoiceHostPermissions.isApproved(spec.id, setOf(host))) {
                    check(authorizeHost?.invoke(spec.id, host) == true) { "Network permission denied" }
                    ensureCurrent()
                    JsVoiceServices.withSourceRevision(sourceRevision) {
                        JsVoiceHostPermissions.approve(spec.id, JsVoiceHostPermissions.approvedHosts(spec.id) + host)
                    }
                }
                ensureCurrent()
                JsAppHttp(checkUrl = { url ->
                    checkSource()
                    // Re-read ordinary endpoints so a removed configured host cannot use an old grant.
                    val latest = JsVoiceFields.currentValues(fields, JsVoiceSettingsStore.values(spec.id))
                    val parsed = JsAppEndpointPolicy(spec.hosts, latest).checkUrl(url)
                    check(parsed == destination && JsVoiceHostPermissions.isApproved(spec.id, setOf(host))) {
                        "Network permission denied"
                    }
                    parsed
                }, secret = { key ->
                    checkSource()
                    require(fields.any { it.key == key && it.isSecret }) { "Undeclared credential" }
                    secretOf(spec.id, key)
                }, client = http).request(options)
            },
        )
    }

    suspend fun callInputMode(descriptor: JsServiceDescriptor, modeId: String, text: String): String {
        ensureCurrent()
        val mode = descriptor.inputModes?.singleOrNull { it.id == modeId }
            ?: error("Text input mode is not available")
        val result = call(descriptor, mode.request(descriptor, text))
        ensureCurrent()
        return mode.result(descriptor, Json.parseToJsonElement(result))
    }

    private fun checkSource() {
        check(sourceRevision == JsVoiceServices.sourceRevision) { "Service source changed; start a new session" }
    }

    private suspend fun ensureCurrent() {
        currentCoroutineContext().ensureActive()
        checkSource()
    }
}
