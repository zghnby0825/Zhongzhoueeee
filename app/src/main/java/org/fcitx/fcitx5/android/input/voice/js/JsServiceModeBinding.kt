/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/** Stable identity for a keyboard mode, independent of catalog order or translated labels. */
internal object JsServiceModeBinding {
    private const val PREFIX = "service."
    private val MODE_ID = Regex("[a-z0-9][a-z0-9._-]{0,63}")

    data class Target(val pluginId: String, val serviceId: String, val modeId: String)
    data class Choice(
        val target: Target, val label: String, val detail: String,
        val modeLabel: String, val pluginLabel: String, val serviceLabel: String,
    )

    fun encode(pluginId: String, serviceId: String, modeId: String): String? {
        val rawPluginId = pluginId.removePrefix(JsVoicePluginMeta.PROVIDER_ID_PREFIX)
        if (pluginId != JsVoicePluginMeta.PROVIDER_ID_PREFIX + rawPluginId ||
            !JsVoicePluginMeta.isValidId(rawPluginId) || serviceId.isBlank() ||
            !MODE_ID.matches(modeId)) return null
        return PREFIX + listOf(pluginId, serviceId, modeId).joinToString("/") { encodePart(it) }
    }

    fun decode(command: String): Target? {
        if (!command.startsWith(PREFIX)) return null
        val parts = command.removePrefix(PREFIX).split('/')
        if (parts.size != 3 || parts.any { it.isEmpty() }) return null
        val decoded = runCatching {
            parts.map { URLDecoder.decode(it, StandardCharsets.UTF_8.name()) }
        }.getOrNull() ?: return null
        val (pluginId, serviceId, modeId) = decoded
        return encode(pluginId, serviceId, modeId)?.takeIf { it == command }
            ?.let { Target(pluginId, serviceId, modeId) }
    }

    suspend fun available(locale: String): List<Choice> = withContext(Dispatchers.Default) {
        choices(JsVoiceServices.catalog(locale))
    }

    /** Catalog metadata has already validated each mode; never synthesize disabled modes here. */
    internal fun choices(descriptors: List<JsServiceDescriptor>): List<Choice> = descriptors.flatMap { descriptor ->
        descriptor.inputModes.orEmpty().mapNotNull { mode ->
            if (encode(descriptor.pluginId, descriptor.serviceId, mode.id) == null) return@mapNotNull null
            val provider = descriptor.pluginLabel.ifBlank { descriptor.pluginId }
            Choice(
                target = Target(descriptor.pluginId, descriptor.serviceId, mode.id),
                label = "${mode.label} · $provider",
                modeLabel = mode.label,
                pluginLabel = provider,
                serviceLabel = descriptor.label.ifBlank { descriptor.serviceId },
                detail = "${descriptor.label.ifBlank { descriptor.serviceId }}\n${descriptor.pluginId}/${descriptor.serviceId}/${mode.id}",
            )
        }
    }.distinctBy { it.target }

    private fun encodePart(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())
            .replace("+", "%20").replace("*", "%2A").replace("%7E", "~")
}
