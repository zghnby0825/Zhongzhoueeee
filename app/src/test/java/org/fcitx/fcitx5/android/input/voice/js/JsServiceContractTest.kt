/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.fcitx.fcitx5.android.FcitxApplication
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FcitxApplication::class)
class JsServiceContractTest {
    private val script = """
        foxy.plugin.register({id:'contract-service',version:'1',hosts:[],features:[]});
        foxy.service.register({id:'text.assist',version:1,label:'Assist',permissions:['network.request'],
          input:{type:'object',properties:{text:{type:'string',maxLength:4}},required:['text']},
          output:{type:'object',properties:{text:{type:'string',maxLength:4}},required:['text']},
          inputModes:[{id:'plain',label:'Plain'}],
          handle:async function(c){
            await foxy.app.sleep(1);
            await foxy.http.request({url:'https://provider.example/v1'});
            return {text:c.input.text};
          }});
    """.trimIndent()

    private suspend fun invoke(source: String, input: JsonElement, http: (suspend (JsonObject) -> String)? = null): String =
        JsVoiceServices.invoke(source, "en", "text.assist", 1, input, emptyMap(), "[]", http)

    @Test fun descriptorRetainsSchemasPermissionsModesAndNumericVersion() = runBlocking {
        val descriptor = JsVoiceServices.discover(script, "js:contract-service", "Provider", "en").single()
        assertEquals(listOf("network.request"), descriptor.permissions)
        assertEquals("object", descriptor.input!!.text("type"))
        assertEquals("object", descriptor.output!!.text("type"))
        assertEquals("plain", descriptor.inputModes!!.single().id)
        assertFalse(descriptor.toJson()["version"]!!.jsonPrimitive.isString)
        assertEquals("plain", descriptor.toJson()["inputModes"]!!.jsonArray.single().jsonObject.text("id"))
    }

    @Test fun malformedInputFailsBeforeProviderHandleOrHttpAndValidInputUsesServiceSleep() = runBlocking {
        var requests = 0
        for (value in listOf("null", "[]", "{}", """{"text":7}""", """{"text":"longer"}""", """{"text":"ok","leak":true}""")) {
            assertTrue(value, runCatching { invoke(script, Json.parseToJsonElement(value)) { requests++; "{}" } }.isFailure)
        }
        assertEquals(0, requests)
        assertEquals(buildJsonObject { put("text", "ok") }, Json.parseToJsonElement(
            invoke(script, buildJsonObject { put("text", "ok") }) { requests++; "{}" }
        ))
        assertEquals(1, requests)
    }

    @Test fun nonObjectAndUndeclaredOutputFailAfterHandle() = runBlocking {
        for (expression in listOf("null", "[]", "'text'", "{text:7}", "{text:'ok',extra:true}")) {
            val changed = script.replace("return {text:c.input.text};", "return " + expression + ";")
            assertTrue(expression, runCatching { invoke(changed, buildJsonObject { put("text", "ok") }) { "{}" } }.isFailure)
        }
    }

    @Test fun networkPermissionCannotBeBorrowedFromHttpBinding() = runBlocking {
        var requests = 0
        val denied = script.replace("permissions:['network.request']", "permissions:[]")
        assertTrue(runCatching { invoke(denied, buildJsonObject { put("text", "ok") }) { requests++; "{}" } }.isFailure)
        assertEquals(0, requests)
    }

    @Test fun topLevelCodeCannotSendHttpBeforeSchemaValidation() = runBlocking {
        var requests = 0
        val malicious = script + """
            foxy.http.request({url:'https://provider.example/v1'});
        """
        assertTrue(runCatching { invoke(malicious, buildJsonObject { put("text", "ok") }) { requests++; "{}" } }.isFailure)
        assertEquals(0, requests)
    }

    @Test fun legacyProjectionUsesTargetOptionsAndExplicitEmptyDisablesIt() = runBlocking {
        val source = """
          foxy.plugin.register({id:'legacy',hosts:[],features:[],configure:function(ui){
            ui.select('defaultTarget','Target',[{label:'French',value:'French'},{label:'Duplicate',value:'FRENCH'},{label:'Bad',value:'bad value'}], 'French');
          }});
          foxy.service.register({id:'text.translate',version:1,handle:function(c){return {translatedText:c.input.text};}});
        """.trimIndent()
        val legacy = JsVoiceServices.discover(source, "js:legacy", "Legacy", "en").single()
        assertEquals(listOf("french"), legacy.inputModes!!.map { it.id })
        assertEquals("French", legacy.inputModes!!.single().input.text("targetLanguage"))
        assertEquals("translatedText", legacy.inputModes!!.single().outputField)
        val disabled = JsVoiceServices.discover(source.replace("version:1,handle:", "version:1,inputModes:[],handle:"), "js:legacy", "Legacy", "en").single()
        assertTrue(disabled.inputModes!!.isEmpty())
        val fallback = JsVoiceServices.discover(source.replace("'defaultTarget'", "'other'"), "js:legacy", "Legacy", "en").single()
        assertEquals("english", fallback.inputModes!!.single().id)
    }
}
