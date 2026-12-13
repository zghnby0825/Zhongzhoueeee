/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import kotlinx.coroutines.runBlocking
import org.fcitx.fcitx5.android.FcitxApplication
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FcitxApplication::class)
class JsServiceImportTest {
    private val meta = "foxy.plugin.register({id:'service-only',version:'1',hosts:[],features:[]});"
    private val valid = """
        foxy.service.register({id:'text.assist',version:1,
          input:{type:'object',properties:{text:{type:'string'}},required:['text']},
          output:{type:'object',properties:{text:{type:'string'}},required:['text']},
          inputModes:[{id:'plain',label:'Plain'}],handle:function(c){return {text:c.input.text};}});
    """.trimIndent()

    @Test fun actualServiceOnlySourceImportsAndRemainsDiscoverableAfterStoredMetaReload() = runBlocking {
        val result = JsVoiceImporter.inspect(meta + valid, "en", emptySet()) as JsVoiceImportResult.Success
        assertTrue(result.meta.apps.isEmpty())
        assertNull(result.meta.voiceAsr)
        assertTrue(JsVoicePluginStore.save(JsVoicePluginRecord(result.meta, "service-only.js", 1), meta + valid))
        try {
            JsVoiceProviders.reload()
            val spec = JsVoiceProviders.specOf("js:service-only")!!
            assertFalse(spec.hasVoice)
            assertTrue(spec.apps.isEmpty())
            assertEquals(listOf("text.assist"), JsVoiceServices.catalog("en").filter { it.pluginId == spec.id }.map { it.serviceId })
        } finally {
            JsVoicePluginStore.delete("service-only")
            JsVoiceProviders.reload()
        }
    }

    @Test fun absentEmptyInvalidOrOnlySelfReportedServicesDoNotGrantImportCapability() = runBlocking {
        val sources = listOf(
            meta,
            meta + "foxy.service.register({id:'bad',version:1,input:{type:'array'},handle:function(){return {};}});",
            meta + valid.replace("id:'plain'", "id:'invalid mode'"),
            "foxy.plugin.register({id:'service-only',version:'1',hasServices:true,services:[{id:'fake'}],features:[],hosts:[]});",
        )
        for (source in sources) {
            val result = JsVoiceImporter.inspect(source, "en", emptySet()) as JsVoiceImportResult.Failure
            assertEquals(JsVoiceImportResult.Failure.Reason.NO_VOICE_FEATURE, result.reason)
        }
    }
}
