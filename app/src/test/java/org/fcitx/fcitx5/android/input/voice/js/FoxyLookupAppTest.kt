/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import com.dokar.quickjs.binding.function
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** The real bundled lookup scripts run against the production prelude, without live networking. */
class FoxyLookupAppTest {
    @Test fun metadataMatchesAndOpeningOnlySendsASelectionWhenEnabled() = runBlocking {
        for (app in FoxyLookupFixtures.apps) {
            val inspected = JsVoiceImporter.inspect(FoxyLookupFixtures.script(app), "zh-CN", emptySet())
                as JsVoiceImportResult.Success
            val manifest = requireNotNull(JsVoicePluginMeta.parse(FoxyLookupFixtures.manifest(app)))
            assertEquals(manifest, inspected.meta)
            assertEquals(app.pluginId, inspected.meta.id)
            assertEquals(app.version, inspected.meta.version)
            assertEquals(listOf(app.host), inspected.meta.hosts)
            assertEquals(app.appId, inspected.meta.apps.single().id)
            assertEquals(setOf("editor.read_selection", "network.request"), inspected.meta.apps.single().permissions)
            assertEquals(1, inspected.fieldCount)

            FoxyLookupHarness(app).use { harness ->
                val query = harness.invoke("open")
                assertFalse(query["scrollable"]!!.jsonPrimitive.boolean)
                assertEquals("", FoxyLookupFixtures.nodes(query).single { it.text("id") == "query" }.text("value"))
                assertTrue(FoxyLookupFixtures.nodes(query).any { it.text("type") == "scroll" })
                assertTrue(harness.httpRequests.isEmpty())
                assertEquals(listOf("getSelection"), harness.editorCalls)
            }
            FoxyLookupHarness(app, selection = app.word).use { harness ->
                val query = harness.invoke("open", autoLookup = false)
                assertEquals(app.word, FoxyLookupFixtures.nodes(query).single { it.text("id") == "query" }.text("value"))
                assertTrue("Disabled autoLookup must not send selected text", harness.httpRequests.isEmpty())
                harness.invoke("search", query = app.word, autoLookup = false)
                assertEquals("An explicit search still sends the prefilled word", 1, harness.httpRequests.size)
            }
        }
    }

    @Test fun selectedLookupErrorsAndChangingWordsStayReadOnly() = runBlocking {
        for (app in FoxyLookupFixtures.apps) {
            FoxyLookupHarness(app, selection = app.word).use { harness ->
                val result = harness.invoke("open")
                assertEquals(1, harness.httpRequests.size)
                val request = harness.httpRequests.single()
                assertEquals("GET", request.text("method"))
                assertTrue(request.text("url").startsWith("https://" + app.host + "/"))
                assertTrue(FoxyLookupFixtures.nodes(result).any { it.text("text").startsWith(app.title + " · ") })
                assertFalse(FoxyLookupFixtures.nodes(result).any { it.text("id") == "query" })

                val changed = harness.invoke("change")
                assertEquals("", FoxyLookupFixtures.nodes(changed).single { it.text("id") == "query" }.text("value"))
                assertEquals("Changing words must not repeat the previous request", 1, harness.httpRequests.size)

                harness.httpResponse = FoxyLookupFixtures.response("rate limited", 429)
                val limited = harness.invoke("search", query = app.word)
                assertTrue(limited.toString().contains("频率"))
                assertEquals(app.word, FoxyLookupFixtures.nodes(limited).single { it.text("id") == "query" }.text("value"))

                harness.httpResponse = "{"
                assertTrue(harness.invoke("search", query = app.word).toString().contains("无法识别的数据"))
                harness.rejectNetwork = true
                assertTrue(harness.invoke("search", query = app.word).toString().contains("联网授权"))
                assertEquals(listOf("getSelection"), harness.editorCalls)
                assertTrue(harness.invoke("close")["close"]!!.jsonPrimitive.boolean)
            }
        }
    }
}

/** Shared by QuickJS and floating-panel tests so native rendering receives the actual script output. */
internal object FoxyLookupFixtures {
    data class App(val pluginId: String, val appId: String, val title: String,
        val host: String, val version: String, val word: String)

    val apps = listOf(
        App("zdic-foxy", "zdic_lookup", "汉典", "zdic.net", "1.1.7", "行"),
        App("baidu-baike-foxy", "baidu_baike", "百度百科", "baike.baidu.com", "1.1.4", "黑洞"),
    )
    val definition = "完整释义".repeat(150) + "释义末尾"
    val abstractText = "百科摘要".repeat(150) + "摘要末尾"
    private val assetDir = File("src/main/assets/bundled/js-apps")

    fun script(app: App): String = File(assetDir, app.pluginId + ".js").readText()
    fun manifest(app: App): String = File(assetDir, app.pluginId + ".json").readText()

    fun body(app: App): String = if (app.appId == "zdic_lookup") {
        buildString {
            append("<section id=\"jbjs\" data-section=\"基本解释\">")
            for (index in 1..80) {
                append("<p class=\"jbjs-reading__py\">pinyin-$index</p>")
                append("<p class=\"jbjs-item__def\">")
                append(if (index == 1) definition else "第$index 条完整释义")
                append("</p>")
            }
            append("</section>")
        }
    } else buildJsonObject {
        put("title", app.word)
        put("desc", "百科词条副标题")
        put("abstract", abstractText)
        put("card", buildJsonArray {
            for (index in 1..12) add(buildJsonObject {
                put("name", "资料$index")
                put("value", "完整资料".repeat(40) + "第$index 项末尾")
            })
        })
    }.toString()

    fun response(body: String, status: Int = 200): String = buildJsonObject {
        put("ok", status in 200..299)
        put("status", status)
        put("body", body)
    }.toString()

    fun nodes(spec: JsonObject): List<JsonObject> {
        fun visit(node: JsonObject): List<JsonObject> = listOf(node) +
            ((node["children"] as? JsonArray)?.flatMap { visit(it.jsonObject) } ?: emptyList())
        return visit(spec["layout"]!!.jsonObject)
    }
}

internal class FoxyLookupHarness(
    private val app: FoxyLookupFixtures.App,
    private val selection: String = "",
) : AutoCloseable {
    private val js = JsVoiceRuntime.create()
    val editorCalls = mutableListOf<String>()
    val httpRequests = mutableListOf<JsonObject>()
    var httpResponse = FoxyLookupFixtures.response(FoxyLookupFixtures.body(app))
    var rejectNetwork = false

    init {
        JsVoiceStubNatives.install(js, "zh-CN")
        js.function("__n_appEditor") { args ->
            val method = args[0].toString()
            editorCalls += method
            check(method == "getSelection") { "Lookup Apps must not modify the editor" }
            selection
        }
        js.function("__n_appHttp") { args ->
            httpRequests += Json.parseToJsonElement(args[0].toString()).jsonObject
            check(!rejectNetwork) { "Fixture denies network access" }
            httpResponse
        }
        runBlocking { JsVoiceRuntime.initialize(js, JsVoicePrelude.SOURCE + "\n" + FoxyLookupFixtures.script(app)) }
        JsVoiceRuntime.prepareAppCallbacks(js)
    }

    suspend fun invoke(event: String, query: String = "", autoLookup: Boolean = true): JsonObject {
        val context = buildJsonObject {
            put("appId", app.appId)
            put("event", event)
            put("settings", buildJsonObject { put("autoLookup", autoLookup.toString()) })
            put("values", buildJsonObject { put("query", query) })
        }
        val outcome = JsVoiceInvoker.call({ js.evaluate<String>(it) }, "app", context.toString(), 5_000)
        assertNull(outcome.error)
        return requireNotNull(outcome.result).jsonObject
    }

    override fun close() { js.close() }
}
