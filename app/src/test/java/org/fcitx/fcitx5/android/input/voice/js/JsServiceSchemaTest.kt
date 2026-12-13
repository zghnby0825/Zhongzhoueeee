/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class JsServiceSchemaTest {
    private fun obj(raw: String) = Json.parseToJsonElement(raw).jsonObject
    private val schema = obj("""{
        "type":"object","required":["text","count"],"properties":{
            "text":{"type":"string","maxLength":4},"count":{"type":"integer"},
            "score":{"type":"number"},"flag":{"type":"boolean"},
            "meta":{"type":"object"},"rows":{"type":"array"}
        }
    }""")

    private fun rejects(value: JsonElement, declaration: JsonObject? = schema) {
        assertTrue(runCatching { JsServiceSchema.validate(value, declaration, "input") }.isFailure)
    }

    @Test fun objectsRequireDeclaredKeysAndRequiredTypedValues() {
        JsServiceSchema.validate(obj("""{"text":"a😀b","count":2.0,"score":1.2e3,"flag":true,"meta":{},"rows":[]}"""), schema, "input")
        listOf(
            """{"text":"ok"}""", """{"text":null,"count":1}""", """{"text":"ok","count":"1"}""",
            """{"text":"ok","count":1.5}""", """{"text":"ok","count":1,"extra":true}""",
            """{"text":"a😀bc","count":1}""", """{"text":"ok","count":1,"flag":"true"}""",
            """{"text":"ok","count":1,"meta":[]}""", """{"text":"ok","count":1,"rows":{}}""",
            """{"text":"ok","count":1,"score":"1.2"}""", """{"text":"ok","count":1,"score":null}""",
        ).forEach { rejects(Json.parseToJsonElement(it)) }
    }

    @Test fun schemaFreeServicesStillRequireObjectInputsAndOutputs() {
        JsServiceSchema.validate(obj("""{"custom":[null,1]}"""), null, "output")
        listOf(JsonNull, JsonPrimitive("text"), JsonPrimitive(3), JsonArray(emptyList())).forEach { rejects(it, null) }
    }

    @Test fun malformedSchemaDeclarationsFailClosed() {
        listOf(
            """{"type":"array"}""", """{"type":"object","properties":[]}""",
            """{"type":"object","properties":{"bad.key":{"type":"string"}}}""",
            """{"type":"object","properties":{"x":{"type":"null"}}}""",
            """{"type":"object","properties":{"x":{"type":"string","maxLength":-1}}}""",
            """{"type":"object","properties":{"x":{"type":"string","maxLength":65537}}}""",
            """{"type":"object","properties":{"x":{"type":"string","maxLength":"8"}}}""",
            """{"type":"object","properties":{"x":{"type":"string"}},"required":["missing"]}""",
            """{"type":"object","properties":{"x":{"type":"string"}},"required":["x","x"]}""",
        ).forEach { assertTrue(it, runCatching { JsServiceSchema.declaration(obj(it)) }.isFailure) }
        val tooMany = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject { repeat(65) { put("p$it", obj("""{"type":"string"}""")) } })
        }
        assertTrue(runCatching { JsServiceSchema.declaration(tooMany) }.isFailure)
    }

    private fun descriptor(input: JsonObject? = null, output: JsonObject? = null) =
        JsServiceDescriptor("js:fixture", "Fixture", "text.assist", 1, "Assist", "", input = input, output = output)

    private val modeInput = obj("""{"type":"object","required":["source","purpose"],"properties":{
        "source":{"type":"string","maxLength":4},"purpose":{"type":"string","maxLength":12}
    }}""")
    private val modeOutput = obj("""{"type":"object","required":["result"],"properties":{"result":{"type":"string"}}}""")
    private val fixed = obj("""{"purpose":"polish"}""")

    @Test fun modeMapsCapturedAndOutputFieldsWithUtf16Limits() {
        val descriptor = descriptor(modeInput, modeOutput)
        val mode = JsServiceInputMode("polish", "Polish", fixed, "source", "result")
        assertEquals(4, mode.inputLimit(descriptor))
        assertEquals(obj("""{"purpose":"polish","source":"a😀b"}"""), mode.request(descriptor, "a😀b"))
        assertEquals("done", mode.result(descriptor, obj("""{"result":"done"}""")))
        assertTrue(runCatching { mode.request(descriptor, "a😀bc") }.isFailure)
        assertTrue(runCatching { mode.request(descriptor, "") }.isFailure)
        assertTrue(runCatching { mode.result(descriptor, obj("""{"result":""}""")) }.isFailure)
        assertTrue(runCatching { mode.result(descriptor, buildJsonObject { put("result", "x".repeat(8193)) }) }.isFailure)
        assertTrue(runCatching { mode.result(descriptor, obj("""{"result":5}""")) }.isFailure)
    }

    @Test fun modesRejectPresetTextMissingParametersAndUndeclaredFields() {
        val descriptor = descriptor(modeInput, modeOutput)
        listOf(
            JsServiceInputMode("polish", "Polish", obj("""{"source":"preset","purpose":"polish"}"""), "source", "result"),
            JsServiceInputMode("polish", "Polish", inputField = "source", outputField = "result"),
            JsServiceInputMode("polish", "Polish", fixed, "missing", "result"),
            JsServiceInputMode("polish", "Polish", fixed, "source", "missing"),
            JsServiceInputMode("polish", "Polish", obj("""{"purpose":true}"""), "source", "result"),
        ).forEach { assertTrue(runCatching { it.validate(descriptor) }.isFailure) }
        val defaultMode = JsServiceInputMode("plain", "Plain")
        val unlimited = descriptor(obj("""{"type":"object","properties":{"text":{"type":"string","maxLength":65536}}}"""))
        assertEquals(8192, defaultMode.inputLimit(unlimited))
    }

    @Test fun modeMetadataDistinguishesAbsentAndExplicitlyDisabledAndRejectsDuplicates() {
        val descriptor = descriptor()
        assertNull(JsServiceInputMode.parse(null, descriptor))
        assertEquals(emptyList<JsServiceInputMode>(), JsServiceInputMode.parse(JsonArray(emptyList()), descriptor))
        val one = obj("""{"id":"plain","label":"Plain"}""")
        assertTrue(runCatching { JsServiceInputMode.parse(JsonArray(listOf(one, one)), descriptor) }.isFailure)
        assertTrue(runCatching { JsServiceInputMode.parse(JsonArray(List(33) { one }), descriptor) }.isFailure)
    }
}
