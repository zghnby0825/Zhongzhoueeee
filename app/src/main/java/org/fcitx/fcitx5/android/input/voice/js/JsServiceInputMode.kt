/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import kotlinx.serialization.json.*

internal data class JsServiceInputMode(
    val id: String,
    val label: String,
    val input: JsonObject = JsonObject(emptyMap()),
    val inputField: String = "text",
    val outputField: String = "text",
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("label", label)
        put("input", input)
        put("inputField", inputField)
        put("outputField", outputField)
    }

    fun inputLimit(descriptor: JsServiceDescriptor): Int =
        minOf(TEXT_LIMIT, (JsServiceSchema.stringField(descriptor.input, inputField)?.get("maxLength") as? JsonPrimitive)?.intOrNull ?: TEXT_LIMIT)

    fun request(descriptor: JsServiceDescriptor, text: String): JsonObject {
        validate(descriptor)
        require(text.isNotEmpty() && text.length <= inputLimit(descriptor)) { "Text input mode text is empty or exceeds its limit" }
        return JsonObject(input + (inputField to JsonPrimitive(text))).also {
            JsServiceSchema.validate(it, descriptor.input, "input")
        }
    }

    fun result(descriptor: JsServiceDescriptor, output: JsonElement): String {
        val obj = JsServiceSchema.validate(output, descriptor.output, "output")
        val value = (obj[outputField] as? JsonPrimitive)?.takeIf { it.isString }?.content
        require(value != null && value.isNotEmpty() && value.length <= TEXT_LIMIT) { "Text input mode returned empty or invalid text" }
        return value
    }

    fun validate(descriptor: JsServiceDescriptor) {
        require(ID.matches(id)) { "Invalid text input mode id" }
        require(label.isNotBlank() && label.length <= 100) { "Invalid text input mode label" }
        require(inputField !in input) { "Text input mode must not preset its captured text" }
        JsServiceSchema.stringField(descriptor.input, inputField)
        JsServiceSchema.stringField(descriptor.output, outputField)
        descriptor.input?.let { schema ->
            val properties = JsServiceSchema.properties(schema)
            require(input.keys.all { it in properties }) { "Unknown text input mode parameter" }
            require(JsServiceSchema.required(schema).all { it == inputField || (input[it] != null && input[it] != JsonNull) }) {
                "Text input mode is missing a required service parameter"
            }
            // Validate the fixed parameters independently of the captured text.
            JsServiceSchema.validate(input, JsonObject(schema + ("required" to JsonArray(
                JsServiceSchema.required(schema).filterNot { it == inputField }.map(::JsonPrimitive)
            ))), "mode parameters")
        }
        require(inputLimit(descriptor) > 0) { "Text input mode must accept nonempty text" }
        require(input.toString().length <= TEXT_LIMIT) { "Text input mode parameters are too large" }
    }

    companion object {
        const val TEXT_LIMIT = 8192
        private val ID = Regex("[a-z0-9][a-z0-9._-]{0,63}")

        /** Missing legacy metadata projects defaultTarget choices; explicit [] never reaches here. */
        fun legacyTranslation(descriptor: JsServiceDescriptor, fields: List<JsVoiceField>): List<JsServiceInputMode> {
            val options = fields.firstOrNull { it.key == "defaultTarget" && it.kind == JsVoiceField.KIND_SELECT }
                ?.options.orEmpty().filter { ID.matches(it.value.lowercase(java.util.Locale.ROOT)) }
                .distinctBy { it.value.lowercase(java.util.Locale.ROOT) }.take(32)
                .ifEmpty { listOf(JsVoiceFieldOption("English", "English")) }
            return options.mapNotNull { option ->
                runCatching {
                    JsServiceInputMode(
                        id = option.value.lowercase(java.util.Locale.ROOT),
                        label = "→ " + option.label.take(98),
                        input = buildJsonObject { put("targetLanguage", option.value) },
                        outputField = "translatedText",
                    ).also { it.validate(descriptor) }
                }.getOrNull()
            }
        }

        fun parse(value: JsonElement?, descriptor: JsServiceDescriptor): List<JsServiceInputMode>? {
            if (value == null) return null
            if (value == JsonNull) return emptyList()
            val array = value as? JsonArray ?: throw IllegalArgumentException("Invalid text input modes")
            require(array.size <= 32) { "Too many text input modes" }
            val modes = array.map { element ->
                val obj = element as? JsonObject ?: throw IllegalArgumentException("Invalid text input mode")
                val id = (obj["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: throw IllegalArgumentException("Invalid text input mode id")
                JsServiceInputMode(
                    id = id,
                    label = obj["label"]?.let { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content
                        ?: throw IllegalArgumentException("Invalid text input mode label") } ?: id,
                    input = obj["input"]?.let { it as? JsonObject ?: throw IllegalArgumentException("Invalid text input mode parameters") }
                        ?: JsonObject(emptyMap()),
                    inputField = obj["inputField"]?.let { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content
                        ?: throw IllegalArgumentException("Invalid text input mode field") } ?: "text",
                    outputField = obj["outputField"]?.let { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content
                        ?: throw IllegalArgumentException("Invalid text output mode field") } ?: "text",
                ).also { it.validate(descriptor) }
            }
            require(modes.map { it.id }.distinct().size == modes.size) { "Duplicate text input mode id" }
            return modes
        }
    }
}
