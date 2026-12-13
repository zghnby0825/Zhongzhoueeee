/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Real script discovery plus deterministic child/caller cancellation at its aggregation boundary. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class JsServiceCatalogCancellationTest {
    @Before fun installFixtures() {
        install(STALLED, 1, script(STALLED))
        install(HEALTHY, 2, script(HEALTHY))
        JsVoiceProviders.reload()
    }

    @After fun cleanup() {
        listOf(STALLED, HEALTHY).forEach { JsVoicePluginStore.delete(it) }
        JsVoiceProviders.reload()
    }

    @Test fun oneBadQuickJsScriptDoesNotHideOtherServices() = runBlocking {
        install(STALLED, 1, script(STALLED) + "\nthrow new Error('broken catalog fixture');")
        JsVoiceProviders.reload()
        val catalog = withTimeout(15_000) { JsVoiceServices.catalog(LOCALE) }
        assertFalse("The failed provider must not enter the catalog", catalog.any { it.pluginId == "js:" + STALLED })
        assertEquals(listOf(SERVICE), catalog.filter { it.pluginId == "js:" + HEALTHY }.map { it.serviceId })
    }

    @Test fun oneProvidersLocalTimeoutDoesNotHideOtherServices() = runBlocking {
        val specs = fixtureSpecs()
        val attempted = mutableListOf<String>()
        // QuickJS does not await a bare never-settling Promise. Inject the actual coroutine
        // deadline at the discovery boundary instead of claiming that script triggers it.
        val catalog = withTimeout(5_000) {
            JsVoiceServices.collectCatalog(specs) { spec ->
                attempted += spec.id
                if (spec.id == "js:" + STALLED) withTimeout(50) { awaitCancellation() }
                else JsVoiceServices.discover(JsVoiceProviders.readScript(spec), spec.id, spec.label, LOCALE)
            }
        }
        currentCoroutineContext().ensureActive()
        assertEquals(specs.map { it.id }, attempted)
        assertFalse("The timed-out provider must not enter the catalog", catalog.any { it.pluginId == "js:" + STALLED })
        assertEquals(listOf(SERVICE), catalog.filter { it.pluginId == "js:" + HEALTHY }.map { it.serviceId })
    }

    @Test fun cancellingTheCallerDuringDiscoveryDoesNotReturnAPartialCatalog() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val attempted = mutableListOf<String>()
        var returned = false
        val loading = async(start = CoroutineStart.UNDISPATCHED) {
            JsVoiceServices.collectCatalog(fixtureSpecs()) { spec ->
                attempted += spec.id
                entered.complete(Unit)
                awaitCancellation()
            }
            returned = true
        }
        try {
            withTimeout(5_000) {
                entered.await()
                loading.cancelAndJoin()
            }
            assertTrue(loading.isCancelled)
            assertFalse("Caller cancellation must escape discovery instead of returning partial data", returned)
            assertEquals(listOf("js:" + STALLED), attempted)
        } finally {
            loading.cancelAndJoin()
        }
    }

    @Test fun anOuterTimeoutStillStopsDiscovery() = runBlocking {
        val attempted = mutableListOf<String>()
        var returned = false
        val failure = runCatching {
            withTimeout(50) {
                JsVoiceServices.collectCatalog(fixtureSpecs()) { spec ->
                    attempted += spec.id
                    awaitCancellation()
                }
                returned = true
            }
        }.exceptionOrNull()
        currentCoroutineContext().ensureActive()
        assertTrue(failure.toString(), failure is TimeoutCancellationException)
        assertFalse("An outer timeout must not return a partial catalog", returned)
        assertEquals(listOf("js:" + STALLED), attempted)
    }

    @Test fun aPlainCancellationIsNotTreatedAsAProviderTimeout() = runBlocking {
        val cancellation = CancellationException("Provider cancelled discovery")
        val attempted = mutableListOf<String>()
        val failure = runCatching {
            JsVoiceServices.collectCatalog(fixtureSpecs()) { spec ->
                attempted += spec.id
                throw cancellation
            }
        }.exceptionOrNull()
        assertSame(cancellation, failure)
        assertEquals(listOf("js:" + STALLED), attempted)
    }

    private fun fixtureSpecs(): List<JsVoiceProviders.Spec> = listOf(STALLED, HEALTHY).map { rawId ->
        JsVoiceProviders.all().first { it.id == "js:" + rawId }
    }

    private fun install(rawId: String, importedAt: Long, script: String) {
        val meta = JsVoicePluginMeta(rawId, rawId, "1", emptyList(), emptyList(), emptyList())
        assertTrue("Could not install fixture " + rawId,
            JsVoicePluginStore.save(JsVoicePluginRecord(meta, rawId + ".js", importedAt), script))
    }

    private fun script(rawId: String) = """
        foxy.plugin.register({id:'__ID__',name:'Catalog fixture',version:'1',hosts:[],features:[]});
        foxy.service.register({id:'__SERVICE__',version:1,handle:function(){return {text:'ok'};}});
    """.trimIndent().replace("__ID__", rawId).replace("__SERVICE__", SERVICE)

    private companion object {
        const val STALLED = "catalog-cancellation-stalled"
        const val HEALTHY = "catalog-cancellation-healthy"
        const val SERVICE = "test.catalog"
        const val LOCALE = "en"
    }
}
