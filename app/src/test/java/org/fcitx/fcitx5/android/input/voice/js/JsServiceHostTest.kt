/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class JsServiceHostTest {
    private val plugin = "service-host-fixture"
    private val provider = "js:" + plugin
    private val caller = "js:service-caller-fixture"
    private val script = """
        foxy.plugin.register({id:'service-host-fixture',version:'1',hosts:[],features:[],configure:function(ui){
          ui.text('endpoint','Endpoint','https://provider.example/v1');
          ui.text('prefix','Prefix','provider');
          ui.secret('apiKey','API key');
        }});
        foxy.service.register({id:'text.assist',version:1,permissions:['network.request'],
          input:{type:'object',properties:{text:{type:'string'}},required:['text']},
          output:{type:'object',properties:{text:{type:'string'}},required:['text']},
          inputModes:[{id:'plain',label:'Plain'}],
          handle:async function(c){
            if(c.settings.apiKey || c.settings.callerOnly) throw new Error('Settings leaked');
            var response = JSON.parse(await foxy.http.request({url:c.settings.endpoint,credential:'apiKey'}));
            return {text:c.settings.prefix + ':' + response.body + ':' + c.input.text};
          }});
    """.trimIndent()

    private suspend fun fixture(block: suspend (JsServiceDescriptor) -> Unit) {
        val inspected = JsVoiceImporter.inspect(script, "en", JsVoiceProviders.builtInIds()) as JsVoiceImportResult.Success
        assertTrue(JsVoicePluginStore.save(JsVoicePluginRecord(inspected.meta, "fixture.js", 1), script))
        JsVoiceProviders.reload()
        JsVoiceSettingsStore.setValue(caller, "callerOnly", "must-not-cross")
        try {
            block(JsVoiceServices.catalog("en").single { it.pluginId == provider && it.serviceId == "text.assist" })
        } finally {
            JsVoicePluginStore.delete(plugin)
            JsVoiceProviders.reload()
            JsVoiceSettingsStore.setValue(caller, "callerOnly", null)
            JsVoiceSettingsStore.setValue(provider, "endpoint", null)
        }
    }

    private fun client(onSend: () -> Unit = {}) = OkHttpClient.Builder().addInterceptor { chain ->
        onSend()
        assertEquals("Bearer provider-secret", chain.request().header("Authorization"))
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body("response".toResponseBody()).build()
    }.build()

    @Test fun nativeModeUsesProviderDefaultsSecretsAndExactHostApproval() = runBlocking {
        fixture { descriptor ->
            var approvals = 0
            var secrets = 0
            val host = JsServiceHost("en", client(), secretOf = { id, field ->
                assertEquals(provider, id); assertEquals("apiKey", field); secrets++; "provider-secret"
            }, authorizeHost = { id, domain ->
                assertEquals(provider, id); assertEquals("provider.example", domain); approvals++; true
            })
            assertEquals("provider:response:hello", host.callInputMode(descriptor, "plain", "hello"))
            assertEquals(1, approvals)
            assertEquals(1, secrets)
            assertTrue(JsVoiceHostPermissions.isApproved(provider, setOf("provider.example")))
            assertFalse(JsVoiceHostPermissions.isApproved(caller, setOf("provider.example")))
        }
    }

    @Test fun callerApprovalCannotAuthorizeProviderOrExposeItsSecret() = runBlocking {
        fixture { descriptor ->
            JsVoiceHostPermissions.approve(caller, setOf("provider.example"))
            var sends = 0
            var secrets = 0
            val host = JsServiceHost("en", client { sends++ }, secretOf = { _, _ -> secrets++; "provider-secret" })
            assertTrue(runCatching { host.callInputMode(descriptor, "plain", "hello") }.isFailure)
            assertEquals(0, sends)
            assertEquals(0, secrets)
        }
    }

    @Test fun providerCannotUseAnUndeclaredCredential() = runBlocking {
        fixture { _ ->
            val changed = script.replace("credential:'apiKey'", "credential:'callerSecret'")
            val inspected = JsVoiceImporter.inspect(changed, "en", JsVoiceProviders.builtInIds()) as JsVoiceImportResult.Success
            assertTrue(JsVoicePluginStore.save(JsVoicePluginRecord(inspected.meta, "fixture.js", 1), changed))
            JsVoiceProviders.reload()
            JsVoiceHostPermissions.approve(provider, setOf("provider.example"))
            val descriptor = JsVoiceServices.catalog("en").single { it.pluginId == provider }
            var secrets = 0
            var sends = 0
            val host = JsServiceHost("en", client { sends++ }, secretOf = { _, _ -> secrets++; "provider-secret" })
            assertTrue(runCatching { host.callInputMode(descriptor, "plain", "hello") }.isFailure)
            assertEquals(0, secrets)
            assertEquals(0, sends)
        }
    }

    @Test fun removedEndpointIsRecheckedAfterSecretLookupBeforeSending() = runBlocking {
        fixture { descriptor ->
            JsVoiceHostPermissions.approve(provider, setOf("provider.example"))
            var sends = 0
            val host = JsServiceHost("en", client { sends++ }, secretOf = { _, _ ->
                JsVoiceSettingsStore.setValue(provider, "endpoint", "https://changed.example/v1")
                "provider-secret"
            })
            assertTrue(runCatching { host.callInputMode(descriptor, "plain", "hello") }.isFailure)
            assertEquals(0, sends)
        }
    }

    @Test fun approvalThatReturnsAfterSourceInvalidationCannotPersistConsent() = runBlocking {
        fixture { descriptor ->
            var secrets = 0
            var sends = 0
            val host = JsServiceHost("en", client { sends++ }, secretOf = { _, _ -> secrets++; "provider-secret" },
                authorizeHost = { _, _ -> JsVoiceServices.invalidate(); true })
            assertTrue(runCatching { host.callInputMode(descriptor, "plain", "hello") }.isFailure)
            assertFalse(JsVoiceHostPermissions.isApproved(provider, setOf("provider.example")))
            assertEquals(0, secrets)
            assertEquals(0, sends)
        }
    }

    @Test fun staleSourceGuardRejectsMutationBeforeItRuns() {
        val stale = JsVoiceServices.sourceRevision
        JsVoiceServices.invalidate()
        var mutated = false
        assertTrue(runCatching { JsVoiceServices.withSourceRevision(stale) { mutated = true } }.isFailure)
        assertFalse(mutated)
    }

    @Test fun sourceInvalidationCancelsPendingNativeHostApprovalBeforeSecretsOrSend() = runBlocking {
        fixture { descriptor ->
            val waiting = CompletableDeferred<Unit>()
            var secrets = 0
            var sends = 0
            val host = JsServiceHost("en", client { sends++ }, secretOf = { _, _ -> secrets++; "provider-secret" },
                authorizeHost = { _, _ -> waiting.complete(Unit); awaitCancellation() })
            val pending = async { host.callInputMode(descriptor, "plain", "hello") }
            withTimeout(5_000) { waiting.await() }
            JsVoiceServices.invalidate()
            assertTrue(runCatching { pending.await() }.exceptionOrNull() is CancellationException)
            assertEquals(0, secrets)
            assertEquals(0, sends)
        }
    }
}
