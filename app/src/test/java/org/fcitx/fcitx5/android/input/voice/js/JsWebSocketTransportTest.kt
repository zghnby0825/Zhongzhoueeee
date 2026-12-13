/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 固定住 App 会话的 WebSocket 传输与 foxy.websocket 回调分派。
 *
 * 为什么要有：语音会话与 App 会话共用同一段传输，但入站语义不同——语音走 plugin.onMessage 单入口，
 * App 走 onMessage/onBinary/onError/onClose 四个回调。分派错了插件会收不到帧，而这类错误在真机上
 * 只表现为「插件没反应」，很难定位，所以在这里钉住。
 */
class JsWebSocketTransportTest {

    private fun tlsServer(): Pair<MockWebServer, OkHttpClient> {
        val certificate = okhttp3.tls.HeldCertificate.Builder().commonName("localhost")
            .addSubjectAlternativeName("localhost").addSubjectAlternativeName("127.0.0.1").build()
        val serverTls = okhttp3.tls.HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val trust = okhttp3.tls.HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val server = MockWebServer()
        server.useHttps(serverTls.sslSocketFactory(), false)
        server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        return server to OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY)
            .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).build()
    }

    private class SecretSocket : WebSocket {
        val messages = mutableListOf<String>()
        var failure: Throwable? = null
        override fun request() = Request.Builder().url("https://example.test/socket").build()
        override fun queueSize() = 0L
        override fun send(text: String): Boolean {
            failure?.let { throw it }
            messages += text
            return true
        }
        override fun send(bytes: ByteString) = error("This fixture only accepts text frames")
        override fun close(code: Int, reason: String?) = true
        override fun cancel() = Unit
    }

    private class SecretSession(private val session: JsHostSession = JsHostSession.APP) {
        val js = JsVoiceRuntime.create()
        val socket = SecretSocket()
        val destination = "https://example.test/socket".toHttpUrl()
        val secretFields = mutableListOf<String>()
        var allowed = true
        var stored: String? = "host-only-credential"
        var resolve: () -> String? = { stored }
        var checks = 0
        val transport = JsWebSocketTransport(
            http = OkHttpClient(),
            authorizeUrl = { destination },
            authorizeSend = {
                check(it == destination)
                checks++
                check(allowed) { "Network permission revoked" }
            },
            headers = { _, _, _, _ -> emptyMap() },
            secret = { field ->
                secretFields += field
                require(field == "apiKey") { "Undeclared credential" }
                resolve()
            },
            receive = { event -> check(event is WsInbound.Closed); true },
        )

        suspend fun initialize() {
            // Reuse the existing close-race fixture technique without making a network request.
            val connection = Class.forName(JsWebSocketTransport::class.java.name + "\$Connection")
                .getDeclaredConstructor(HttpUrl::class.java).apply { isAccessible = true }
                .newInstance(destination)
            connection.javaClass.getDeclaredMethod("attach", WebSocket::class.java)
                .apply { isAccessible = true }.invoke(connection, socket)
            JsWebSocketTransport::class.java.getDeclaredField("connections").apply { isAccessible = true }
                .set(transport, ConcurrentHashMap<String, Any>().apply { put("owned", connection) })
            JsVoiceStubNatives.install(js, "zh-CN", session)
            transport.install(js)
            JsVoiceRuntime.initialize(js, JsVoicePrelude.SOURCE)
        }

        fun call(json: String, marker: String = "__API_KEY__", field: String = "apiKey", id: String = "owned") =
            "foxy.websocket.sendWithSecret(" + listOf(id, field, marker, json).joinToString(",") { JsonPrimitive(it).toString() } + ")"

        suspend fun send(json: String, marker: String = "__API_KEY__", field: String = "apiKey", id: String = "owned") =
            js.evaluate<String>("String(" + call(json, marker, field, id) + ")")

        suspend fun reject(json: String, marker: String = "__API_KEY__", field: String = "apiKey", id: String = "owned") {
            val call = call(json, marker, field, id)
            val failure = runCatching { js.evaluate<String>("String(" + call + ")") }.exceptionOrNull()
            assertNotNull("Expected this frame to be rejected", failure)
            assertTrue(failure!!.message.orEmpty().contains("WebSocket secret send failed"))
            assertFalse(failure.stackTraceToString().contains("host-only-credential"))
            // Plugins often log a caught Error; neither its text nor stack may contain a secret.
            val scriptError = js.evaluate<String>(
                "(function(){try{" + call + ";return 'sent';}catch(e){return String(e)+'\\n'+String(e.stack);}})()"
            )
            assertTrue(scriptError.contains("WebSocket secret send failed"))
            assertFalse(scriptError.contains("host-only-credential"))
            assertTrue(socket.messages.isEmpty())
        }

        fun close() {
            transport.closeAll()
            js.close()
        }
    }

    @Test fun secretFrameSubstitutesOnlyOneStringValueWithoutReturningIt() = runBlocking {
        for (session in listOf(JsHostSession.APP, JsHostSession.VOICE)) {
            val fixture = SecretSession(session)
            try {
                fixture.initialize()
                fixture.stored = "host-only-credential\"\\\n中😀"
                val template = """ { "key" : "__API_KEY__", "n":1e+03, "nested":[true,null,"plain"] } """
                assertEquals("null", fixture.send(template))
                assertEquals(
                    template.replace("\"__API_KEY__\"", JsonPrimitive(fixture.stored).toString()),
                    fixture.socket.messages.single(),
                )
                assertEquals(listOf("apiKey"), fixture.secretFields)
                assertEquals(2, fixture.checks)
                assertEquals("null", fixture.send(JsonPrimitive("__API_KEY__").toString()))
                assertEquals(JsonPrimitive(fixture.stored).toString(), fixture.socket.messages.last())
                assertEquals(
                    fixture.stored,
                    (Json.parseToJsonElement(fixture.socket.messages.first()).jsonObject["key"] as JsonPrimitive).content,
                )
            } finally { fixture.close() }
        }
    }

    @Test fun secretFrameRejectsMissingDuplicateEmbeddedOrNonValueMarkersBeforeReadingCredentials() = runBlocking {
        val fixture = SecretSession()
        try {
            fixture.initialize()
            val invalid = listOf(
                "{}" to "__API_KEY__",
                "\n[\"\\n\"]" to "\n",
                """["\u005f_API_KEY__"]""" to "__API_KEY__",
                """{"key":":"}""" to ":",
                """{"key":"__API_KEY__"}""" to "",
                """{"key":"prefix__API_KEY__suffix"}""" to "__API_KEY__",
                """{"__API_KEY__":"value"}""" to "__API_KEY__",
                """{"key":"__API_KEY__","other":"__API_KEY__"}""" to "__API_KEY__",
                """{"key":"__API_KEY__","key":"__API_KEY__"}""" to "__API_KEY__",
                """{"key":"__API_KEY__","\u005f_API_KEY__":0}""" to "__API_KEY__",
                """{"key":"__API_KEY__","other":"prefix\u005f_API_KEY__"}""" to "__API_KEY__",
                """{"key":"__API_KEY__","other":"__API_KEY____API_KEY__"}""" to "__API_KEY__",
                """{"key":__API_KEY__}""" to "__API_KEY__",
                """{"key":"__API_KEY__",}""" to "__API_KEY__",
                """{"key":"__API_KEY__"} trailing""" to "__API_KEY__",
                """{"key":"__API_KEY__","n":01}""" to "__API_KEY__",
                """{"key":"__API_KEY__","b":truthy}""" to "__API_KEY__",
                """{123:"__API_KEY__"}""" to "__API_KEY__",
                """{"key":1234}""" to "1234",
                """{"key":true}""" to "true",
                """["aba", "ababa"]""" to "aba",
            )
            invalid.forEach { (json, marker) -> fixture.reject(json, marker) }
            assertTrue(fixture.secretFields.isEmpty())
        } finally { fixture.close() }
    }

    @Test fun secretFrameRejectsUnknownClosedAndUnauthorizedSocketsBeforeReadingCredentials() = runBlocking {
        val fixture = SecretSession()
        try {
            fixture.initialize()
            val json = """{"key":"__API_KEY__"}"""
            fixture.reject(json, id = "foreign")
            assertEquals(0, fixture.checks)
            fixture.allowed = false
            fixture.reject(json)
            fixture.allowed = true
            fixture.js.evaluate<String>("String(foxy.websocket.close('owned'))")
            fixture.reject(json)
            assertTrue(fixture.secretFields.isEmpty())
        } finally { fixture.close() }
    }

    @Test fun secretFrameRejectsBlankUndeclaredAndUnavailableCredentials() = runBlocking {
        val fixture = SecretSession()
        try {
            fixture.initialize()
            val json = """{"key":"__API_KEY__"}"""
            fixture.reject(json, field = "")
            assertTrue(fixture.secretFields.isEmpty())
            fixture.reject(json, field = "password")
            assertEquals(listOf("password", "password"), fixture.secretFields)
            fixture.stored = null
            fixture.reject(json)
            fixture.stored = " \r\n\t"
            fixture.reject(json)
        } finally { fixture.close() }
    }

    @Test fun secretFrameRechecksAuthorizationAndSessionAfterResolvingTheSecret() = runBlocking {
        for (close in listOf(false, true)) {
            val fixture = SecretSession()
            try {
                fixture.initialize()
                fixture.resolve = {
                    if (close) fixture.transport.closeAll() else fixture.allowed = false
                    fixture.stored
                }
                fixture.reject("""{"key":"__API_KEY__"}""")
                assertEquals(listOf("apiKey"), fixture.secretFields)
            } finally { fixture.close() }
        }
    }

    @Test fun secretFrameChecksOriginalAndEscapedUtf8FrameLimits() = runBlocking {
        val fixture = SecretSession()
        try {
            fixture.initialize()
            val limit = JsVoiceRuntime.WEBSOCKET_BYTES.toInt()
            fixture.reject("""{"key":"__API_KEY__","padding":"""" + "x".repeat(limit) + "\"}")
            assertTrue(fixture.secretFields.isEmpty())
            fixture.stored = "中".repeat(limit / 3 + 1)
            fixture.reject("""{"key":"__API_KEY__"}""")
            fixture.stored = "\n".repeat(limit / 2 + 1)
            fixture.reject("""{"key":"__API_KEY__"}""")
            // The exact limit is accepted after replacing a short marker, including JSON quotes.
            fixture.stored = "x".repeat(limit - """{"key":""}""".length)
            assertEquals("null", fixture.send("""{"key":"__API_KEY__"}"""))
            assertEquals(limit, fixture.socket.messages.single().toByteArray(Charsets.UTF_8).size)
        } finally { fixture.close() }
    }

    @Test fun secretFrameSanitizesStorageAndSocketExceptionsIncludingCauseAndScriptError() = runBlocking {
        for ((storage, error) in listOf(
            false to IllegalArgumentException("host-only-credential", IllegalStateException("host-only-credential")),
            true to IllegalArgumentException("host-only-credential", IllegalStateException("host-only-credential")),
            false to AssertionError("host-only-credential"),
            true to AssertionError("host-only-credential"),
        )) {
            val fixture = SecretSession()
            try {
                fixture.initialize()
                if (storage) fixture.resolve = { throw error } else fixture.socket.failure = error
                fixture.reject("""{"key":"__API_KEY__"}""")
            } finally { fixture.close() }
        }
    }

    @Test fun callbacksAreRegisteredByKindAndDispatchThroughInvoke() = runBlocking {
        val js = JsVoiceRuntime.create()
        try {
            JsVoiceStubNatives.install(js, "zh-CN")
            JsVoiceRuntime.initialize(js, JsVoicePrelude.SOURCE)
            js.evaluate<String>(
                """(function () {
                    foxy.websocket.onMessage(function (socket, message) { return 'message:' + socket + ':' + message; });
                    foxy.websocket.onBinary(function (socket, base64) { return 'binary:' + socket + ':' + base64; });
                    foxy.websocket.onError(function (socket, message) { return 'error:' + socket + ':' + message; });
                    foxy.websocket.onClose(function (socket, wasClean) { return 'close:' + socket + ':' + wasClean; });
                    return 'ok';
                })()"""
            )
            suspend fun invoke(kind: String, payload: String) = js.evaluate<String>(
                "String(__invoke('ws', {kind:'" + kind + "',socket:'s1',payload:" + payload + "}))"
            )
            assertEquals("message:s1:hi", invoke("message", "'hi'"))
            assertEquals("binary:s1:AAEC", invoke("binary", "'AAEC'"))
            assertEquals("error:s1:boom", invoke("error", "'boom'"))
            assertEquals("close:s1:true", invoke("close", "true"))
        } finally { js.close() }
    }

    @Test fun unregisteredCallbacksAreSilentlyDropped() = runBlocking {
        val js = JsVoiceRuntime.create()
        try {
            JsVoiceStubNatives.install(js, "zh-CN")
            JsVoiceRuntime.initialize(js, JsVoicePrelude.SOURCE)
            assertEquals(
                "null",
                js.evaluate<String>("String(__invoke('ws', {kind:'message',socket:'s1',payload:'hi'}))")
            )
        } finally { js.close() }
    }

    @Test fun framesReachTheTransportAsInboundEvents() = runBlocking {
        val (server, client) = tlsServer()
        val received = LinkedBlockingQueue<WsInbound>()
        val serverMessages = LinkedBlockingQueue<String>()
        val opened = CountDownLatch(1)
        var serverSocket: WebSocket? = null
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                serverSocket = webSocket
                opened.countDown()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                serverMessages += text
            }
        }))
        val headerArgs = mutableListOf<List<String>>()
        var sendAllowed = true
        val transport = JsWebSocketTransport(
            http = client,
            authorizeUrl = { server.url("/ws") },
            authorizeSend = { check(sendAllowed) { "Network permission revoked" } },
            headers = { secretField, authHeader, authPrefix, headersJson ->
                headerArgs += listOf(secretField, authHeader, authPrefix, headersJson)
                emptyMap()
            },
            secret = { field -> check(field == "apiKey"); "host-only-credential" },
            receive = { received += it; true },
        )
        val js = JsVoiceRuntime.create()
        try {
            JsVoiceStubNatives.install(js, "zh-CN")
            transport.install(js)
            JsVoiceRuntime.initialize(js, JsVoicePrelude.SOURCE)
            val socket = js.evaluate<String>(
                "foxy.websocket.connect('wss://example.test/ws','','','','{}')"
            )
            assertTrue(opened.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(listOf("", "", "", "{}")), headerArgs)

            serverSocket!!.send("hello")
            val text = received.poll(5, TimeUnit.SECONDS) as? WsInbound.Text
            assertNotNull(text)
            assertEquals(socket, text!!.socketId)
            assertEquals("hello", text.text)

            serverSocket!!.send("abc".encodeUtf8())
            val binary = received.poll(5, TimeUnit.SECONDS) as? WsInbound.Binary
            assertNotNull(binary)
            assertEquals(socket, binary!!.socketId)
            assertEquals("YWJj", binary.base64)

            js.evaluate<String>("foxy.websocket.send('" + socket + "','ping')")
            assertEquals("ping", serverMessages.poll(5, TimeUnit.SECONDS))
            js.evaluate<String>(
                "String(foxy.websocket.sendWithSecret(" + JsonPrimitive(socket) + ",'apiKey','__API_KEY__'," +
                    JsonPrimitive("""{"key":"__API_KEY__"}""") + "))"
            )
            assertEquals("""{"key":"host-only-credential"}""", serverMessages.poll(5, TimeUnit.SECONDS))

            sendAllowed = false
            val revoked = runCatching {
                js.evaluate<String>("foxy.websocket.send('" + socket + "','after-revoke')")
            }.exceptionOrNull()
            assertTrue(revoked?.message.orEmpty().contains("revoked"))
            sendAllowed = true

            // 服务端主动关闭：客户端应当收到 Closed，并把关闭码带给插件。
            serverSocket!!.close(1000, null)
            val last = received.poll(5, TimeUnit.SECONDS)
            val closed = last as? WsInbound.Closed
            assertNotNull("got " + last, closed)
            assertEquals(1000, closed!!.code)

            // 插件自己关掉之后，这个 socket 就不该再能发送。
            js.evaluate<String>("foxy.websocket.close('" + socket + "')")
            val failure = runCatching {
                js.evaluate<String>("foxy.websocket.send('" + socket + "','after-close')")
            }.exceptionOrNull()
            assertNotNull(failure)
            assertTrue(failure!!.message.orEmpty().contains("socket closed"))
        } finally {
            // 先关服务端那条连接再收服务器：MockWebServer 的 shutdown 会等队列排空。
            runCatching { serverSocket?.close(1000, null) }
            transport.closeAll()
            js.close()
            runCatching { server.shutdown() }
        }
    }

    @Test fun connectRefusesHostsThePluginHasNotAuthorized() = runBlocking {
        val transport = JsWebSocketTransport(
            http = OkHttpClient(),
            authorizeUrl = { throw IllegalStateException("Host is not authorized; call foxy.websocket.authorize first") },
            authorizeSend = { },
            headers = { _, _, _, _ -> emptyMap() },
            receive = { true },
        )
        val js = JsVoiceRuntime.create()
        try {
            JsVoiceStubNatives.install(js, "zh-CN")
            transport.install(js)
            JsVoiceRuntime.initialize(js, JsVoicePrelude.SOURCE)
            val failure = runCatching {
                js.evaluate<String>("foxy.websocket.connect('wss://example.test/ws','','','','{}')")
            }.exceptionOrNull()
            assertNotNull(failure)
            assertTrue(failure!!.message.orEmpty().contains("not authorized"))
        } finally {
            transport.closeAll()
            js.close()
        }
    }

    @Test fun failedConnectionsReleaseTheirSlotForAReplacement() = runBlocking {
        val (server, client) = tlsServer()
        val received = LinkedBlockingQueue<WsInbound>()
        server.enqueue(MockResponse().setResponseCode(503))
        val opened = CountDownLatch(1)
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { opened.countDown() }
        }))
        val transport = JsWebSocketTransport(
            http = client,
            authorizeUrl = { server.url("/ws") },
            authorizeSend = { },
            headers = { _, _, _, _ -> emptyMap() },
            receive = { received += it; true },
            maxConnections = 1,
        )
        val js = JsVoiceRuntime.create()
        try {
            JsVoiceStubNatives.install(js, "zh-CN", JsHostSession.APP)
            transport.install(js)
            JsVoiceRuntime.initialize(js, JsVoicePrelude.SOURCE)
            js.evaluate<String>("foxy.websocket.connect('wss://example.test/first','','','','{}')")
            assertTrue(received.poll(5, TimeUnit.SECONDS) is WsInbound.Failed)
            val replacement = js.evaluate<String>(
                "foxy.websocket.connect('wss://example.test/replacement','','','','{}')",
            )
            assertTrue(opened.await(5, TimeUnit.SECONDS))
            js.evaluate<String>("foxy.websocket.close('" + replacement + "')")
            Unit
        } finally {
            transport.closeAll()
            js.close()
            runCatching { server.shutdown() }
        }
    }

    @Test fun authorizationIsRecheckedAfterHeadersBeforeConnecting() = runBlocking {
        val (server, client) = tlsServer()
        var allowed = true
        var revokeDuringHeaders = true
        val opened = CountDownLatch(1)
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { opened.countDown() }
        }))
        val transport = JsWebSocketTransport(
            http = client,
            authorizeUrl = {
                check(allowed) { "Network permission revoked" }
                server.url("/ws")
            },
            authorizeSend = { },
            headers = { _, _, _, _ ->
                if (revokeDuringHeaders) allowed = false
                emptyMap()
            },
            receive = { true },
            maxConnections = 1,
        )
        val js = JsVoiceRuntime.create()
        try {
            JsVoiceStubNatives.install(js, "zh-CN", JsHostSession.APP)
            transport.install(js)
            JsVoiceRuntime.initialize(js, JsVoicePrelude.SOURCE)
            val rejected = runCatching {
                js.evaluate<String>("foxy.websocket.connect('wss://example.test/ws','','','','{}')")
            }.exceptionOrNull()
            assertTrue(rejected?.message.orEmpty().contains("revoked"))
            assertEquals(0, server.requestCount)

            allowed = true
            revokeDuringHeaders = false
            val socket = js.evaluate<String>("foxy.websocket.connect('wss://example.test/ws','','','','{}')")
            assertTrue(opened.await(5, TimeUnit.SECONDS))
            js.evaluate<String>("foxy.websocket.close('" + socket + "')")
            Unit
        } finally {
            transport.closeAll()
            js.close()
            runCatching { server.shutdown() }
        }
    }

    @Test fun invalidRequestHeadersDoNotConsumeAConnectionSlot() = runBlocking {
        val (server, client) = tlsServer()
        val opened = CountDownLatch(1)
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { opened.countDown() }
        }))
        val transport = JsWebSocketTransport(
            http = client,
            authorizeUrl = { server.url("/ws") },
            authorizeSend = { },
            headers = { field, header, prefix, json -> JsVoiceHeaders.build(field, null, header, prefix, json) },
            receive = { true },
            maxConnections = 1,
        )
        val js = JsVoiceRuntime.create()
        try {
            JsVoiceStubNatives.install(js, "zh-CN", JsHostSession.APP)
            transport.install(js)
            JsVoiceRuntime.initialize(js, JsVoicePrelude.SOURCE)
            val rejected = runCatching {
                js.evaluate<String>("""foxy.websocket.connect('wss://example.test/ws','','','','{"X-Plugin":"中"}')""")
            }.exceptionOrNull()
            assertNotNull(rejected)
            assertEquals(0, server.requestCount)

            val socket = js.evaluate<String>("foxy.websocket.connect('wss://example.test/ws','','','','{}')")
            assertTrue(opened.await(5, TimeUnit.SECONDS))
            js.evaluate<String>("foxy.websocket.close('" + socket + "')")
            Unit
        } finally {
            transport.closeAll()
            js.close()
            runCatching { server.shutdown() }
        }
    }

    @Test fun rejectedInboundEventClosesAndReleasesTheConnection() = runBlocking {
        val (server, client) = tlsServer()
        val opened = CountDownLatch(1)
        var serverSocket: WebSocket? = null
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                serverSocket = webSocket
                opened.countDown()
            }
        }))
        val transport = JsWebSocketTransport(
            http = client,
            authorizeUrl = { server.url("/ws") },
            authorizeSend = { },
            headers = { _, _, _, _ -> emptyMap() },
            receive = { false },
            maxConnections = 1,
        )
        val js = JsVoiceRuntime.create()
        try {
            JsVoiceStubNatives.install(js, "zh-CN", JsHostSession.APP)
            transport.install(js)
            JsVoiceRuntime.initialize(js, JsVoicePrelude.SOURCE)
            val socket = js.evaluate<String>("foxy.websocket.connect('wss://example.test/ws','','','','{}')")
            assertTrue(opened.await(5, TimeUnit.SECONDS))
            serverSocket!!.send("overflow")
            var released = false
            repeat(100) {
                if (runCatching {
                    js.evaluate<String>("foxy.websocket.send('" + socket + "','probe')")
                }.exceptionOrNull()?.message.orEmpty().contains("socket closed")) {
                    released = true
                    return@repeat
                }
                Thread.sleep(10)
            }
            assertTrue(released)
        } finally {
            transport.closeAll()
            js.close()
            runCatching { serverSocket?.cancel() }
            runCatching { server.shutdown() }
        }
    }
}
