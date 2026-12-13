/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import android.content.Context
import com.dokar.quickjs.QuickJs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.fcitx.fcitx5.android.utils.appContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.MessageDigest

/** Exercises the real App bridge, durable grants, plugin store and isolated QuickJS providers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class JsAppServiceBindingTest {
    private val callers = listOf("app-service-caller-a", "app-service-caller-b")
    private val providers = listOf("app-service-provider-a", "app-service-provider-b")
    private val harnesses = mutableListOf<Harness>()
    private val scripts = mutableMapOf<String, String>()

    @Before fun installFixtures() {
        callers.forEach { install(it, callerScript(it)) }
        providers.forEach { install(it, providerScript(it)) }
        JsVoiceProviders.reload()
        callers.forEach { raw ->
            listOf("main", "other").forEach { app ->
                JsAppPermissions.grant("js:" + raw, app, setOf(INVOKE))
            }
        }
    }

    @After fun cleanup() = runBlocking {
        harnesses.forEach { it.owner.cancelAndJoin() }
        (callers + providers).forEach { raw ->
            JsVoicePluginStore.delete(raw)
            val id = "js:" + raw
            JsVoiceSettingsStore.values(id).keys.forEach { JsVoiceSettingsStore.setValue(id, it, null) }
            JsVoiceSettingsStore.setSecret(id, "token", null)
        }
        JsVoiceProviders.reload()
    }

    @Test fun publicCatalogExcludesTheCallerButCallingRequiresDeclaredAndGrantedInvokePermission() = runBlocking {
        val h = harness(appId = "discovery")
        h.withRuntime { js ->
            val catalog = Json.parseToJsonElement(js.evaluate<String>("JSON.stringify(foxy.services.list())")).jsonArray
            assertTrue(catalog.any { it.jsonObject.text("pluginId") == providerId })
            assertFalse(catalog.any { it.jsonObject.text("pluginId") == callerId })
            val descriptor = catalog.single {
                val item = it.jsonObject
                item.text("pluginId") == providerId && item.text("serviceId") == ECHO && item["version"] == JsonPrimitive(1)
            }.jsonObject
            assertEquals("object", descriptor["input"]!!.jsonObject.text("type"))
            assertFalse(descriptor.containsKey("settings"))
            assertFalse(descriptor.containsKey("credentials"))
        }
        assertRejected("Permission denied: services.invoke") { h.call() }
        // A stale stored grant cannot add a permission absent from the App declaration.
        JsAppPermissions.grant(callerId, "discovery", setOf(INVOKE))
        assertRejected("Permission denied: services.invoke") { h.call() }
        JsAppPermissions.revoke(callerId)
        val declared = harness()
        assertRejected("Permission denied: services.invoke") { declared.call() }
        assertTrue(h.prompts.isEmpty())
        assertTrue(declared.prompts.isEmpty())
    }

    @Test fun deniedServiceApprovalNeverExecutesTheProviderOrPersistsAGrant() = runBlocking {
        val h = harness(promptService = { false })
        assertRejected("Service permission denied") { h.call(service = TRAP) }
        assertRejected("Service permission denied") { h.call(service = TRAP) }
        assertEquals(listOf(TRAP, TRAP), h.prompts.map { it.serviceId })
        val descriptor = descriptor(TRAP)
        assertFalse(JsAppServicePermissions.approved(key(descriptor), stamp()))
    }

    @Test fun unavailableVersionsAndInvalidInputFailBeforeApprovalAndProviderExecution() = runBlocking {
        val h = harness()
        assertRejected("not available") { h.call(provider = callerId) }
        assertRejected("not available") { h.call(provider = "js:missing") }
        assertRejected("not available") { h.call(service = "test.missing") }
        assertRejected("not available") { h.call(version = "3") }
        assertRejected("not available") { h.call(service = "test.invalid-schema") }
        assertRejected { h.call(service = TRAP, input = "{") }
        assertRejected("JSON object") { h.call(service = TRAP, input = "[]") }
        assertRejected("missing required field") { h.call(service = TRAP, input = "{}") }
        assertRejected("wrong type") { h.call(service = TRAP, input = """{"text":1}""") }
        assertRejected("undeclared field") { h.call(service = TRAP, input = """{"text":"ok","extra":true}""") }
        assertRejected("maxLength") { h.call(service = TRAP, input = JsonObject(mapOf("text" to JsonPrimitive("x".repeat(65)))).toString()) }
        assertRejected("input exceeds its limit") {
            h.call(service = TRAP, input = JsonObject(mapOf("text" to JsonPrimitive("x".repeat(256 * 1024)))).toString())
        }
        assertTrue("Invalid requests must not prompt or reach the trap handler", h.prompts.isEmpty())
    }

    @Test fun grantsAuthorizeOnlyTheExactCallerAppProviderServiceAndVersion() = runBlocking {
        val approved = harness()
        assertEquals("hello", approved.call().text("text"))
        assertEquals("hello", approved.call().text("text"))
        assertEquals(1, approved.prompts.size)
        val original = descriptor(ECHO)
        assertEquals(
            JsonArray(listOf(callerId, "main", providerId, ECHO, "1").map(::JsonPrimitive)).toString(),
            key(original),
        )
        assertTrue(JsAppServicePermissions.approved(key(original), stamp()))
        val otherCaller = harness(caller = "js:" + callers[1], promptService = { false })
        val otherApp = harness(appId = "other", promptService = { false })
        val otherProvider = harness(promptService = { false })
        val otherService = harness(promptService = { false })
        val otherVersion = harness(promptService = { false })
        assertRejected("Service permission denied") { otherCaller.call() }
        assertRejected("Service permission denied") { otherApp.call() }
        assertRejected("Service permission denied") { otherProvider.call(provider = "js:" + providers[1]) }
        assertRejected("Service permission denied") { otherService.call(service = "test.other") }
        assertRejected("Service permission denied") { otherVersion.call(version = "2") }
        listOf(otherCaller, otherApp, otherProvider, otherService, otherVersion).forEach { assertEquals(1, it.prompts.size) }
        assertTrue(JsAppServicePermissions.approved(key(original), stamp()))
    }

    @Test fun changingOnlyTheProviderScriptInvalidatesTheOldHashEvenIfAStoredGrantIsReplayed() = runBlocking {
        assertOldHashCannotAuthorizeChangedScript(providers[0])
    }

    @Test fun changingOnlyTheCallerScriptInvalidatesTheOldHashEvenIfAStoredGrantIsReplayed() = runBlocking {
        assertOldHashCannotAuthorizeChangedScript(callers[0])
    }

    @Test fun appCallsUseTheProvidersSettingsAndASeparateJavaScriptHeap() = runBlocking {
        JsVoiceSettingsStore.setValue(callerId, "owner", "caller-setting")
        JsVoiceSettingsStore.setValue(callerId, "callerOnly", "caller-private-value")
        JsVoiceSettingsStore.setValue(providerId, "owner", "provider-setting")
        appContext.getSharedPreferences("js_voice_plugins", Context.MODE_PRIVATE).edit()
            .putString(JsVoiceSettingsStore.secretKey(providerId, "token"), "fixture-encrypted-secret").commit()
        val h = harness()
        h.withRuntime { js ->
            val outcome = JsVoiceRuntime.withAppExecution(js) {
                JsVoiceInvoker.call(
                    evaluate = { js.evaluate<String>(it) }, name = "app",
                    argJson = """{"appId":"main"}""", timeoutMs = 5_000,
                )
            }
            assertNull(outcome.error)
            val result = outcome.result!!.jsonObject
            assertEquals("provider-setting", result.text("owner"))
            assertEquals("provider-heap", result.text("marker"))
            assertFalse(result["hasCallerGlobal"]!!.jsonPrimitive.boolean)
            assertFalse(result["hasCallerSetting"]!!.jsonPrimitive.boolean)
            assertFalse(result["hasSecret"]!!.jsonPrimitive.boolean)
            assertEquals("caller-heap", js.evaluate<String>("globalThis.sessionMarker"))
            assertEquals("caller-private-value", js.evaluate<String>("globalThis.callerOnly"))
        }
        assertEquals(listOf("test.context"), h.prompts.map { it.serviceId })
    }

    @Test fun invalidProviderOutputCannotBecomeAnAppResult() = runBlocking {
        val h = harness()
        assertRejected("output contains an undeclared field") { h.call(service = "test.bad-output") }
        assertEquals(listOf("test.bad-output"), h.prompts.map { it.serviceId })
    }

    @Test fun cancellingTheOnlyCallDoesNotPersistAnUncancellableLateApproval() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var acceptLate = true
        val h = harness(promptService = {
            if (acceptLate) {
                entered.complete(Unit)
                withContext(NonCancellable) { release.await() }
            }
            acceptLate
        })
        val call = async { h.call() }
        try {
            withTimeout(5_000) { entered.await() }
            call.cancelAndJoin()
        } finally {
            release.complete(Unit)
            h.awaitApprovals()
        }
        assertTrue(call.isCancelled)
        assertFalse(JsAppServicePermissions.approved(key(descriptor(ECHO)), stamp()))
        acceptLate = false
        assertRejected("Service permission denied") { h.call() }
        assertEquals(2, h.prompts.size)
    }

    @Test fun endingTheEditorSessionRejectsALateApprovalAndRegrantCannotReviveIt() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val h = harness(promptService = {
            entered.complete(Unit)
            withContext(NonCancellable) { release.await() }
            true
        })
        val call = async { runCatching { h.call() } }
        try {
            withTimeout(5_000) { entered.await() }
            h.current = false
        } finally { release.complete(Unit) }
        val result = withTimeout(5_000) { call.await() }
        assertTrue(result.isFailure)
        assertFalse(JsAppServicePermissions.approved(key(descriptor(ECHO)), stamp()))
        JsAppPermissions.grant(callerId, "main", setOf(INVOKE))
        assertRejected("Editor session ended") { h.call() }
        assertEquals(1, h.prompts.size)
    }

    @Test fun replacingProviderSourceWhileApprovalIsPendingCannotPersistALateGrant() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val oldDescriptor = descriptor(ECHO)
        val oldStamp = stamp()
        val h = harness(promptService = {
            entered.complete(Unit)
            withContext(NonCancellable) { release.await() }
            true
        })
        val call = async { runCatching { h.call() } }
        try {
            withTimeout(5_000) { entered.await() }
            install(providers[0], scripts.getValue(providers[0]) + System.lineSeparator() + "// replaced during approval")
            JsVoiceProviders.reload()
        } finally {
            release.complete(Unit)
            h.awaitApprovals()
        }
        assertTrue(withTimeout(5_000) { call.await() }.isFailure)
        assertFalse(JsAppServicePermissions.approved(key(oldDescriptor), oldStamp))
        JsAppPermissions.grant(callerId, "main", setOf(INVOKE))
        assertRejected("source changed") { h.call() }
        val fresh = harness(promptService = { false })
        assertRejected("Service permission denied") { fresh.call() }
        assertEquals(1, fresh.prompts.size)
    }

    @Test fun revokingTheCallerWhileItsProviderAwaitsAHostRejectsLateNetworkConsent() = runBlocking {
        assertLateHostApprovalRejected {
            JsApps.onPluginAuthorizationChanging(callerId)
            JsAppPermissions.revoke(callerId)
        }
    }

    @Test fun revokingTheProviderWhileItAwaitsAHostRejectsLateNetworkConsent() = runBlocking {
        assertLateHostApprovalRejected {
            JsApps.onPluginAuthorizationChanging(providerId)
            JsVoiceHostPermissions.revoke(providerId)
        }
    }

    @Test fun aGrantGuardFailureNeverWritesPermissionAndRevocationPreservesUnrelatedGrants() = runBlocking {
        val service = descriptor(ECHO)
        val originalKey = key(service)
        assertRejected("source guard rejected") {
            JsAppServicePermissions.grant(originalKey, stamp(), JsVoiceServices.sourceRevision) { error("source guard rejected") }
        }
        assertFalse(JsAppServicePermissions.approved(originalKey, stamp()))
        val unrelatedKey = JsAppServicePermissions.key("js:" + callers[1], "main", service.copy(pluginId = "js:" + providers[1]))
        JsAppServicePermissions.grant(originalKey, stamp(), JsVoiceServices.sourceRevision) {}
        JsAppServicePermissions.grant(unrelatedKey, "unrelated-script-pair", JsVoiceServices.sourceRevision) {}
        JsApps.onPluginAuthorizationChanging(providerId)
        assertFalse(JsAppServicePermissions.approved(originalKey, stamp()))
        assertTrue(JsAppServicePermissions.approved(unrelatedKey, "unrelated-script-pair"))
    }

    @Test fun aRevokedSourceRevisionCannotBeRegrantedEvenWhenTheSessionGuardStillPasses() = runBlocking {
        val service = descriptor(ECHO)
        val previousRevision = JsVoiceServices.sourceRevision
        val previousStamp = stamp()
        JsApps.onPluginAuthorizationChanging(providerId)
        var guardRan = false
        assertRejected("source changed") {
            JsAppServicePermissions.grant(key(service), previousStamp, previousRevision) { guardRan = true }
        }
        assertFalse(guardRan)
        assertFalse(JsAppServicePermissions.approved(key(service), previousStamp))
    }

    private suspend fun assertOldHashCannotAuthorizeChangedScript(rawId: String) {
        val original = harness()
        original.call()
        val service = descriptor(ECHO)
        val previousStamp = stamp()
        assertTrue(JsAppServicePermissions.approved(key(service), previousStamp))
        install(rawId, scripts.getValue(rawId) + System.lineSeparator() + "// same metadata; changed script bytes")
        JsVoiceProviders.reload()
        JsAppPermissions.grant(callerId, "main", setOf(INVOKE))
        assertFalse(JsAppServicePermissions.approved(key(service), previousStamp))
        // Replay the old persisted record to verify the digest check independently of revocation.
        JsAppServicePermissions.grant(key(service), previousStamp, JsVoiceServices.sourceRevision) {}
        assertFalse(previousStamp == stamp())
        assertRejected("source changed") { original.call() }
        val changed = harness(promptService = { false })
        assertRejected("Service permission denied") { changed.call() }
        assertEquals(1, changed.prompts.size)
        assertFalse(JsAppServicePermissions.approved(key(service), stamp()))
    }

    private suspend fun assertLateHostApprovalRejected(revoke: () -> Unit) = kotlinx.coroutines.coroutineScope {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val h = harness(promptHost = { provider, host ->
            assertEquals(providerId, provider)
            assertEquals("provider.example", host)
            entered.complete(Unit)
            withContext(NonCancellable) { release.await() }
            true
        })
        val service = descriptor("test.network")
        val serviceKey = key(service)
        val serviceStamp = stamp()
        val call = async { runCatching { h.call(service = "test.network") } }
        try {
            withTimeout(5_000) { entered.await() }
            assertTrue(JsAppServicePermissions.approved(serviceKey, serviceStamp))
            revoke()
        } finally {
            release.complete(Unit)
            h.awaitApprovals()
        }
        assertTrue(withTimeout(5_000) { call.await() }.isFailure)
        assertFalse(JsVoiceHostPermissions.isApproved(providerId, setOf("provider.example")))
        assertFalse(JsAppServicePermissions.approved(serviceKey, serviceStamp))
        JsAppPermissions.grant(callerId, "main", setOf(INVOKE))
        JsAppServicePermissions.grant(serviceKey, serviceStamp, JsVoiceServices.sourceRevision) {}
        assertRejected("source changed") { h.call(service = "test.network") }
    }

    private suspend fun harness(
        caller: String = callerId,
        appId: String = "main",
        promptService: suspend (JsServiceDescriptor) -> Boolean = { true },
        promptHost: suspend (String, String) -> Boolean = { _, _ -> error("Unexpected network request") },
    ): Harness = Harness(caller, appId, promptService, promptHost).also {
        harnesses += it
        it.binding.initialize()
    }

    private inner class Harness(
        val caller: String,
        appId: String,
        promptService: suspend (JsServiceDescriptor) -> Boolean,
        promptHost: suspend (String, String) -> Boolean,
    ) {
        val owner = SupervisorJob()
        val prompts = mutableListOf<JsServiceDescriptor>()
        var current = true
        private val app = requireNotNull(JsVoiceProviders.specOf(caller)).apps.single { it.id == appId }
        val binding = JsAppServiceBinding(
            callerId = caller, appId = appId, locale = LOCALE,
            approvals = JsHostApprovalCoordinator(CoroutineScope(owner + Dispatchers.Unconfined)),
            requirePermission = {
                check(INVOKE in app.permissions && INVOKE in JsAppPermissions.granted(caller, appId)) {
                    "Permission denied: services.invoke"
                }
            },
            ensureCurrent = { check(current) { "Editor session ended" } },
            promptService = { prompts += it; promptService(it) }, promptHost = promptHost,
        )

        suspend fun call(provider: String = providerId, service: String = ECHO, version: String = "1", input: String = """{"text":"hello"}"""): JsonObject =
            Json.parseToJsonElement(binding.call(provider, service, version, input)).jsonObject

        suspend fun awaitApprovals() = withTimeout(5_000) { owner.children.toList().joinAll() }

        suspend fun withRuntime(block: suspend (QuickJs) -> Unit) {
            val js = JsVoiceRuntime.create()
            try {
                JsVoiceStubNatives.install(js, LOCALE, JsHostSession.APP)
                binding.install(js)
                JsVoiceRuntime.initialize(js, JsVoicePrelude.SOURCE + System.lineSeparator() + JsVoiceProviders.readScript(requireNotNull(JsVoiceProviders.specOf(caller))))
                JsVoiceRuntime.prepareAppCallbacks(js)
                block(js)
            } finally { js.close() }
        }
    }

    private fun install(rawId: String, script: String) {
        val apps = if (rawId in callers) listOf(
            JsPluginApp("main", "Main", setOf(INVOKE)),
            JsPluginApp("other", "Other", setOf(INVOKE)),
            JsPluginApp("discovery", "Discovery", emptySet()),
        ) else emptyList()
        val meta = JsVoicePluginMeta(rawId, rawId, "1", listOf("provider.example"), emptyList(), emptyList(), apps)
        assertTrue("Could not install fixture " + rawId, JsVoicePluginStore.save(JsVoicePluginRecord(meta, rawId + ".js", 1), script))
        scripts[rawId] = script
    }

    private suspend fun descriptor(service: String, version: Int = 1) =
        JsVoiceServices.catalog(LOCALE).single { it.pluginId == providerId && it.serviceId == service && it.version == version }

    private fun key(service: JsServiceDescriptor) = JsAppServicePermissions.key(callerId, "main", service)
    private fun stamp(): String = digest(scripts.getValue(callers[0])) + "/" + digest(scripts.getValue(providers[0]))
    private fun digest(script: String) = MessageDigest.getInstance("SHA-256").digest(script.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private suspend fun assertRejected(expected: String? = null, operation: suspend () -> Any?) {
        val failure = runCatching { operation() }.exceptionOrNull()
        assertNotNull("Expected rejection" + expected?.let { ": " + it }.orEmpty(), failure)
        if (expected != null) assertTrue("Expected " + expected + ", got " + failure, failure!!.message.orEmpty().contains(expected))
        assertFalse("Rejected request reached the provider handler", failure!!.message.orEmpty().contains("PROVIDER_EXECUTED"))
    }

    private fun callerScript(rawId: String) = """
        foxy.plugin.register({id:'__ID__',hosts:[],features:[],configure:function(ui){
          ui.text('owner','Owner','caller-default'); ui.text('callerOnly','Private','');
        }});
        globalThis.sessionMarker = 'caller-heap'; globalThis.callerOnly = 'caller-private-value';
        foxy.app.register({id:'main',permissions:['services.invoke'],onOpen:async function(){
          return await foxy.services.call('__PROVIDER__','test.context',1,{text:'hello'});
        }});
        foxy.app.register({id:'other',permissions:['services.invoke'],onOpen:function(){return {};}});
        foxy.app.register({id:'discovery',permissions:[],onOpen:function(){return {};}});
        foxy.service.register({id:'test.echo',version:1,handle:function(){throw new Error('PROVIDER_EXECUTED');}});
    """.trimIndent().replace("__ID__", rawId).replace("__PROVIDER__", providerId)

    private fun providerScript(rawId: String) = """
        foxy.plugin.register({id:'__ID__',hosts:['provider.example'],features:[],configure:function(ui){
          ui.text('owner','Owner','provider-default'); ui.secret('token','Token');
        }});
        var inputSchema = {type:'object',properties:{text:{type:'string',maxLength:64}},required:['text']};
        var outputSchema = {type:'object',properties:{text:{type:'string'}},required:['text']};
        function echo(context) { return {text:context.input.text}; }
        foxy.service.register({id:'test.echo',version:1,input:inputSchema,output:outputSchema,handle:echo});
        foxy.service.register({id:'test.echo',version:2,input:inputSchema,output:outputSchema,handle:echo});
        foxy.service.register({id:'test.other',version:1,input:inputSchema,output:outputSchema,handle:echo});
        foxy.service.register({id:'test.trap',version:1,input:inputSchema,handle:function(){throw new Error('PROVIDER_EXECUTED');}});
        foxy.service.register({id:'test.invalid-schema',version:1,input:{type:'string'},handle:function(){throw new Error('PROVIDER_EXECUTED');}});
        foxy.service.register({id:'test.bad-output',version:1,input:inputSchema,output:outputSchema,handle:function(){return {text:'ok',extra:true};}});
        foxy.service.register({id:'test.context',version:1,input:inputSchema,handle:function(context){
          var hasCallerGlobal = typeof globalThis.callerOnly !== 'undefined';
          globalThis.sessionMarker = 'provider-heap';
          return {owner:context.settings.owner,marker:globalThis.sessionMarker,hasCallerGlobal:hasCallerGlobal,
            hasCallerSetting:Object.prototype.hasOwnProperty.call(context.settings,'callerOnly'),
            hasSecret:Object.prototype.hasOwnProperty.call(context.settings,'token')};
        }});
        foxy.service.register({id:'test.network',version:1,permissions:['network.request'],input:inputSchema,output:outputSchema,
          handle:async function(context){await foxy.http.request({url:'https://provider.example/request'});return echo(context);}});
    """.trimIndent().replace("__ID__", rawId)

    private val callerId get() = "js:" + callers[0]
    private val providerId get() = "js:" + providers[0]

    private companion object {
        const val LOCALE = "zh-CN"
        const val INVOKE = "services.invoke"
        const val ECHO = "test.echo"
        const val TRAP = "test.trap"
    }
}
