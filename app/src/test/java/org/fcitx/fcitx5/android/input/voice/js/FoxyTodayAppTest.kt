/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import com.dokar.quickjs.binding.function
import java.io.File
import java.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Run the original bundled Today script through the production QuickJS prelude. */
class FoxyTodayAppTest {
    @Test fun manifestAndSettingsMatchTheOriginalNetworkOnlyApp() = runBlocking {
        val directory = File("src/main/assets/bundled/js-apps")
        val script = File(directory, "today-foxy.js").readText()
        val inspected = JsVoiceImporter.inspect(script, "zh-CN", emptySet()) as JsVoiceImportResult.Success
        assertEquals(JsVoicePluginMeta.parse(File(directory, "today-foxy.json").readText()), inspected.meta)
        assertEquals(listOf("api.ankio.net"), inspected.meta.hosts)
        assertEquals(setOf("network.request"), inspected.meta.apps.single().permissions)
        assertNull(inspected.meta.voiceAsr)
        val fields = JsVoiceScript.describe(script, "zh-CN")
        assertEquals(6, fields.size)
        val cache = fields.single { it.key == "cacheHours" }
        assertEquals(JsVoiceField.KIND_NUMBER, cache.kind)
        assertEquals("3", cache.defaultValue)
        assertTrue(fields.none { it.isSecret })
        for (field in fields.filter { it.key.startsWith("daily") }) {
            assertEquals("cacheHours", field.visibleWhen!!.getValue("key").jsonPrimitive.content)
            assertEquals("hidden", field.visibleWhen.getValue("value").jsonPrimitive.content)
        }
    }

    @Test fun openingLoadsBothTabsAndAFreshSessionRestoresTheSameDayCache() = runBlocking {
        val settings = mutableMapOf("salutation" to "小主")
        Harness(settings).use { harness ->
            val news = harness.invoke("open")
            assertFalse(news.getValue("scrollable").jsonPrimitive.boolean)
            assertTrue(FoxyLookupFixtures.nodes(news).any { it.text("type") == "scroll" })
            assertTrue(news.toString().contains("小主，今天是2026-12-12"))
            assertTrue(news.toString().contains("今日新闻 & 摘要"))
            assertFalse(news.toString().contains("<b>"))
            val history = harness.invoke("history")
            assertTrue(history.toString().contains("历史事件"))
            assertEquals(1, harness.requests.size)
            assertEquals("https://api.ankio.net/myrl?type=json", harness.requests.single().text("url"))
            assertEquals("GET", harness.requests.single().text("method"))
            assertTrue(settings.containsKey("dailyManifest"))
            assertTrue(harness.invoke("close").getValue("close").jsonPrimitive.boolean)
        }
        Harness(settings).use { harness ->
            harness.rejectNetwork = true
            assertTrue(harness.invoke("open").toString().contains("今日新闻 & 摘要"))
            assertTrue(harness.invoke("history").toString().contains("历史事件"))
            assertTrue(harness.requests.isEmpty())
        }
    }

    @Test fun failedRequestsCanBeRetriedAndDoNotPersistAnErrorAsCache() = runBlocking {
        Harness().use { harness ->
            val success = harness.response
            harness.response = FoxyLookupFixtures.response("rate limited", 429)
            assertTrue(harness.invoke("open").toString().contains("频率"))
            assertTrue(harness.settingsWrites.isEmpty())
            harness.response = success
            assertTrue(harness.invoke("retry").toString().contains("今日新闻 & 摘要"))
            assertEquals(2, harness.requests.size)
            assertTrue(harness.settingsWrites.isNotEmpty())
        }
    }

    @Test fun expiredDisabledAndCorruptedCachesFetchAgainAndMidnightStartsANewDay() = runBlocking {
        val settings = mutableMapOf<String, String>()
        Harness(settings).use { it.invoke("open") }
        Harness(settings.toMutableMap()).use { harness ->
            harness.now += 4 * 60 * 60 * 1000L
            harness.invoke("open")
            assertEquals(1, harness.requests.size)
        }
        Harness(settings.toMutableMap().apply { put("cacheHours", "0") }).use { harness ->
            harness.invoke("open")
            assertEquals(1, harness.requests.size)
            assertTrue(harness.settingsWrites.isEmpty())
        }
        Harness(settings.toMutableMap().apply { put("dailyChunk0", "broken") }).use { harness ->
            assertTrue(harness.invoke("open").toString().contains("今日新闻 & 摘要"))
            assertEquals(1, harness.requests.size)
        }
        Harness(settings.toMutableMap()).use { harness ->
            harness.invoke("open")
            assertTrue(harness.requests.isEmpty())
            harness.now += 24 * 60 * 60 * 1000L
            harness.response = harness.response.replace("2026-12-12", "2026-12-13")
            val history = harness.invoke("history")
            assertTrue(history.toString().contains("今天是2026-12-13"))
            assertTrue(history.toString().contains("历史事件"))
            assertEquals(1, harness.requests.size)
        }
    }

    private class Harness(val settings: MutableMap<String, String> = mutableMapOf()) : AutoCloseable {
        private val js = JsVoiceRuntime.create()
        val requests = mutableListOf<JsonObject>()
        val settingsWrites = mutableListOf<Pair<String, String>>()
        var rejectNetwork = false
        var now = Instant.parse("2026-12-12T04:00:00Z").toEpochMilli()
        var response = FoxyLookupFixtures.response("""
            {"code":200,"data":{"date":{"ymd":"2026-12-12"},
            "news":["<b>今日新闻</b> &amp; 摘要","第二则热点"],
            "history":[{"year":2008,"title":"历史事件"}]}}
        """.trimIndent())

        init {
            JsVoiceStubNatives.install(js, "zh-CN")
            js.function("__todayNow") { _ -> now.toDouble() }
            js.function("__n_appEditor") { _ -> error("Today must not access the editor") }
            js.function("__n_appHttp") { args ->
                requests += Json.parseToJsonElement(args[0].toString()).jsonObject
                check(!rejectNetwork) { "Fixture denies network access" }
                response
            }
            js.function("__n_appSettings") { args ->
                val key = args[0].toString()
                val value = args[1].toString()
                settingsWrites += key to value
                settings[key] = value
                null
            }
            val clock = """
                const NativeDate = Date;
                globalThis.Date = class extends NativeDate {
                    constructor(...args) { super(...(args.length ? args : [__todayNow()])); }
                    static now() { return __todayNow(); }
                };
            """.trimIndent()
            val script = File("src/main/assets/bundled/js-apps/today-foxy.js").readText()
            runBlocking { JsVoiceRuntime.initialize(js, clock + "\n" + JsVoicePrelude.SOURCE + "\n" + script) }
            JsVoiceRuntime.prepareAppCallbacks(js)
        }

        suspend fun invoke(event: String): JsonObject {
            val context = buildJsonObject {
                put("appId", "today")
                put("event", event)
                put("settings", buildJsonObject { settings.forEach { (key, value) -> put(key, value) } })
            }
            val outcome = JsVoiceInvoker.call({ js.evaluate<String>(it) }, "app", context.toString(), 5_000)
            assertNull(outcome.error)
            return requireNotNull(outcome.result).jsonObject
        }

        override fun close() { js.close() }
    }
}
