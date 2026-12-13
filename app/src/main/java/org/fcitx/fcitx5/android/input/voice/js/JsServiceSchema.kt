/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import kotlinx.serialization.json.*
import java.math.BigDecimal

/** Foxy's bounded object schema: declared fields, primitive/container types and UTF-16 lengths. */
internal object JsServiceSchema {
    private val propertyId = Regex("[a-zA-Z][a-zA-Z0-9_-]{0,63}")
    private val types = setOf("string", "number", "integer", "boolean", "object", "array")

    fun declaration(schema: JsonObject?) {
        if (schema == null) return
        require(schema.text("type") == "object") { "Service schemas must describe an object" }
        val properties = properties(schema)
        require(properties.size <= 64) { "Service schema has too many properties" }
        properties.forEach { (key, value) ->
            require(propertyId.matches(key)) { "Invalid service property" }
            val field = value as? JsonObject ?: error("Invalid service property schema")
            require(field.text("type") in types) { "Unsupported service property type" }
            field["maxLength"]?.let {
                val limit = (it as? JsonPrimitive)?.takeUnless { p -> p.isString }?.intOrNull
                require(limit != null && limit in 0..65_536) { "Invalid service maxLength" }
            }
        }
        val required = required(schema)
        require(required.distinct().size == required.size && required.all { it in properties }) {
            "Invalid service required fields"
        }
    }

    fun validate(value: JsonElement?, schema: JsonObject?, subject: String): JsonObject {
        val obj = value as? JsonObject ?: throw IllegalArgumentException("Service $subject must be a JSON object")
        if (schema == null) return obj
        declaration(schema)
        val properties = properties(schema)
        require(obj.keys.all { it in properties }) { "Service $subject contains an undeclared field" }
        required(schema).forEach { key ->
            require(obj[key] != null && obj[key] != JsonNull) { "Service $subject is missing required field: $key" }
        }
        obj.forEach { (key, fieldValue) ->
            val field = properties.getValue(key) as JsonObject
            val primitive = fieldValue as? JsonPrimitive
            val valid = when (field.text("type")) {
                "string" -> primitive?.isString == true
                "boolean" -> primitive?.let { !it.isString && it.booleanOrNull != null } == true
                "number" -> number(primitive) != null
                "integer" -> number(primitive)?.stripTrailingZeros()?.scale()?.let { it <= 0 } == true
                "object" -> fieldValue is JsonObject
                "array" -> fieldValue is JsonArray
                else -> false
            }
            require(valid) { "Service $subject field has the wrong type: $key" }
            if (primitive?.isString == true) {
                val limit = (field["maxLength"] as? JsonPrimitive)?.intOrNull
                require(limit == null || primitive.content.length <= limit) { "Service $subject field exceeds maxLength: $key" }
            }
        }
        return obj
    }

    fun stringField(schema: JsonObject?, key: String): JsonObject? {
        require(propertyId.matches(key)) { "Invalid text input mode field" }
        if (schema == null) return null
        val field = properties(schema)[key] as? JsonObject
        require(field?.text("type") == "string") { "Text input mode field must be a declared string" }
        return field
    }

    fun properties(schema: JsonObject): JsonObject = schema["properties"]?.let {
        it as? JsonObject ?: throw IllegalArgumentException("Invalid service properties")
    } ?: JsonObject(emptyMap())

    fun required(schema: JsonObject): List<String> = schema["required"]?.let { value ->
        val array = value as? JsonArray ?: throw IllegalArgumentException("Invalid service required fields")
        array.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content
            ?: throw IllegalArgumentException("Invalid service required field") }
    } ?: emptyList()

    private fun number(value: JsonPrimitive?): BigDecimal? =
        value?.takeUnless { it.isString }?.content?.toBigDecimalOrNull()
}
