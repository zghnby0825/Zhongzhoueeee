/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Real bundled JS through the production QuickJS service host, without an editor session. */
class LlmAssistantServicesTest {
    private val script = File("src/main/assets/bundled/js-apps/llm-assistant.js").readText()
    private val purposes = listOf("short", "polish", "proofread", "tone", "idiom", "classical", "toEnglish", "martian")
    private val settings = mapOf(
        "defaultProvider" to "custom20", "custom20Name" to "终点网关",
        "custom20Url" to "https://twentieth.example/proxy/v1?route=one", "custom20Model" to "model-x",
        "custom20Protocol" to "chat", "custom20MaxTokens" to "2048",
        "custom1Name" to "备用", "custom1Url" to "https://other.example/v1", "custom1Model" to "unused",
    )
    private fun input(text: String = "你好", purpose: String = "polish") = buildJsonObject {
        put("text", text); put("purpose", purpose)
    }
    private fun envelope(body: String, status: Int = 200) = buildJsonObject {
        put("ok", status in 200..299); put("status", status); put("body", body)
    }.toString()
    private fun chatReply(text: String) = buildJsonObject {
        put("choices", buildJsonArray { add(buildJsonObject {
            put("finish_reason", "stop"); put("message", buildJsonObject { put("content", text) })
        }) })
    }.toString()
    private fun responseText(raw: String) = Json.parseToJsonElement(raw).jsonObject.getValue("text").jsonPrimitive.content
    private fun requestBody(request: JsonObject) = Json.parseToJsonElement(request.text("body")).jsonObject
    private suspend fun invoke(
        request: JsonElement = input(),
        configured: Map<String, String> = settings,
        http: suspend (JsonObject) -> String,
    ) = JsVoiceServices.invoke(
        script = script, locale = "zh-CN", serviceId = "text.assist", version = 1,
        input = request, settings = configured, catalogJson = "[]", http = http,
        timeoutMs = JsVoiceRuntime.APP_CALLBACK_MS,
    )

    @Test fun bundledServiceDeclaresSchemasAndEightStableInputModes() = runBlocking {
        val descriptor = JsVoiceServices.discover(script, "js:llm-assistant", "LLM 助手", "zh-CN")
            .single { it.serviceId == "text.assist" }
        assertEquals(1, descriptor.version)
        assertEquals(listOf("network.request"), descriptor.permissions)
        val modes = requireNotNull(descriptor.inputModes)
        assertEquals(purposes.map { it.lowercase(java.util.Locale.ROOT) }, modes.map { it.id })
        assertEquals(purposes, modes.map { it.input.getValue("purpose").jsonPrimitive.content })
        modes.forEach { mode ->
            val input = mode.request(descriptor, "captured")
            assertEquals("captured", input.getValue("text").jsonPrimitive.content)
            assertEquals(mode.input.getValue("purpose"), input.getValue("purpose"))
            assertEquals("result", mode.result(descriptor, buildJsonObject { put("text", "result") }))
        }
        assertEquals(8192, descriptor.input!!.getValue("properties").jsonObject.getValue("text")
            .jsonObject.getValue("maxLength").jsonPrimitive.int)
        assertEquals(8192, descriptor.output!!.getValue("properties").jsonObject.getValue("text")
            .jsonObject.getValue("maxLength").jsonPrimitive.int)
    }

    @Test fun isolatedServiceUsesTheTwentiethSlotsOwnTransportForAllThreeProtocols() = runBlocking {
        val replies = mapOf(
            "chat" to chatReply("Hello world"),
            "anthropic" to """{"stop_reason":"end_turn","content":[{"type":"thinking","thinking":"hidden"},{"type":"text","text":"Hello world"}]}""",
            "responses" to """{"status":"completed","output":[{"type":"reasoning","summary":[{"text":"hidden"}]},{"type":"message","role":"assistant","status":"completed","content":[{"type":"output_text","text":"Hello world"}]}]}""",
        )
        for ((protocol, reply) in replies) {
            val requests = mutableListOf<JsonObject>()
            val result = invoke(configured = settings + ("custom20Protocol" to protocol)) {
                requests += it; envelope(reply)
            }
            assertEquals("Hello world", responseText(result))
            val request = requests.single()
            val suffix = when (protocol) { "anthropic" -> "messages"; "responses" -> "responses"; else -> "chat/completions" }
            assertEquals("https://twentieth.example/proxy/v1/" + suffix + "?route=one", request.text("url"))
            assertEquals("custom20Key", request.text("credential"))
            assertEquals(if (protocol == "anthropic") "x-api-key" else "Authorization", request.text("authHeader"))
            assertEquals(if (protocol == "anthropic") "" else "Bearer ", request.text("authPrefix"))
            assertEquals("model-x", requestBody(request).text("model"))
            assertFalse(requestBody(request).getValue("stream").jsonPrimitive.boolean)
        }
    }

    @Test fun invalidInputsAndUnavailableDefaultFailBeforeAnyNetwork() = runBlocking {
        val inputs = listOf(
            input(text = " "), input(text = "x".repeat(8193)), input(purpose = "润色"),
            buildJsonObject { put("text", 5); put("purpose", "polish") },
        )
        for (request in inputs) {
            var calls = 0
            val failure = runCatching { invoke(request = request) { calls++; envelope(chatReply("unused")) } }.exceptionOrNull()
            assertNotNull(failure)
            assertEquals(0, calls)
        }
        for (configured in listOf(
            settings + ("custom20Name" to ""), settings + ("custom20Url" to ""),
            settings + ("custom20Url" to "http://unsafe.example/v1"),
            settings + ("defaultProvider" to "missing"),
        )) {
            var calls = 0
            assertNotNull(runCatching { invoke(configured = configured) { calls++; envelope(chatReply("unused")) } }.exceptionOrNull())
            assertEquals(0, calls)
        }
    }

    @Test fun outputLimitIsEnforcedByTheActualService() = runBlocking {
        var calls = 0
        val failure = runCatching { invoke { calls++; envelope(chatReply("x".repeat(8193))) } }.exceptionOrNull()
        assertNotNull(failure)
        assertTrue(failure!!.message.orEmpty().contains("8192"))
        assertEquals(1, calls)
    }

    @Test fun modelCaseCorrectionAndDiscoveryShareTheGenerationBudget() = runBlocking {
        val requests = mutableListOf<JsonObject>()
        val result = invoke {
            requests += it
            when (requests.size) {
                1 -> envelope("model_not_found", 400)
                2 -> envelope("""{"data":[{"id":"Model-X"}]}""")
                3 -> envelope(chatReply("fixed"))
                else -> error("The shared budget must prevent a fourth request")
            }
        }
        assertEquals("fixed", responseText(result))
        assertEquals(listOf("POST", "GET", "POST"), requests.map { it.text("method") })
        assertEquals("https://twentieth.example/proxy/v1/models?route=one", requests[1].text("url"))
        assertEquals("Model-X", requestBody(requests[2]).text("model"))
        assertTrue(requests.all { it.text("credential") == "custom20Key" })
        assertTrue(requests.all { it.getValue("timeoutMs").jsonPrimitive.long in 1L..60_000L })
    }

    @Test fun openCodeSseReturnsVisibleTextAndRejectsTruncatedStreams() = runBlocking {
        val configured = settings + ("custom20OpenCodeCompat" to "true")
        val complete = "data: {\"choices\":[{\"delta\":{\"content\":\"Hello \"}}]}\n\n" +
            "data: {\"choices\":[{\"delta\":{\"content\":\"world\"},\"finish_reason\":\"stop\"}]}\n\n"
        var request: JsonObject? = null
        val result = invoke(configured = configured) { request = it; envelope(complete) }
        assertEquals("Hello world", responseText(result))
        assertTrue(request!!.getValue("aiEventStream").jsonPrimitive.boolean)
        assertEquals("opencode/2.3.2", request!!.getValue("headers").jsonObject.text("User-Agent"))
        val truncated = "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n"
        var calls = 0
        assertNotNull(runCatching { invoke(configured = configured) { calls++; envelope(truncated) } }.exceptionOrNull())
        assertEquals(1, calls)
    }
}
