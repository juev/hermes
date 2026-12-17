package org.evsyukov.hermes.data.server

import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.Response
import org.evsyukov.hermes.data.remote.await
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HttpClientsTest {
    private val lookupHost = "private-dashboard.invalid"
    private val secret = "diagnostic-secret"
    private val reports = mutableListOf<String>()
    private val lookups = mutableListOf<String>()
    private val client = baseClient(Dns { hostname ->
        lookups += hostname
        throw UnknownHostException("$hostname $secret")
    }, reports::add).newBuilder().proxy(Proxy.NO_PROXY).build()

    @Test
    fun `HTTP DNS failures report only a fixed operation and hostname role`() {
        val paths = mapOf(
            "api/status" to "status",
            "api/system/stats" to "system_stats",
            "auth/native/refresh" to "token_refresh",
            "api/auth/ws-ticket" to "socket_ticket",
            "api/sessions/$secret" to "http_request",
        )
        for ((path, _) in paths) {
            val builder = request(path)
            if (path in setOf("auth/native/refresh", "api/auth/ws-ticket")) builder.post(secret.toRequestBody())
            assertThrows(UnknownHostException::class.java) { client.newCall(builder.build()).execute() }
        }
        assertEquals(paths.keys.map { lookupHost }, lookups)
        assertEquals(paths.values.map { "DNS lookup failed operation=$it hostname_role=request_host" }, reports)
    }

    @Test
    fun `WebSocket DNS diagnostics and surfaced failures omit tickets and hostnames`() {
        val failure = CompletableFuture<Throwable>()
        val socket = client.newWebSocket(request("api/ws").build(), object : WebSocketListener() {
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                failure.complete(t)
            }
        })
        try {
            val error = failure.get(5, TimeUnit.SECONDS)
            assertEquals(listOf(lookupHost), lookups)
            assertEquals(listOf("DNS lookup failed operation=socket_upgrade hostname_role=request_host"), reports)
            assertEquals(UnknownHostException::class.java, error.javaClass)
            assertEquals("DNS lookup failed", error.message)
            assertEquals(null, error.cause)
            assertEquals(0, error.suppressed.size)
        } finally {
            socket.cancel()
            client.dispatcher.executorService.shutdownNow()
        }
    }

    @Test
    fun `a proxy lookup is not misreported as a dashboard lookup`() {
        val proxyHost = "private-proxy.invalid"
        val proxied = client.newBuilder().proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(proxyHost, 8080))).build()
        val error = assertThrows(UnknownHostException::class.java) { proxied.newCall(request("api/status").build()).execute() }
        assertEquals(listOf(proxyHost), lookups)
        assertEquals(listOf("DNS lookup failed operation=status hostname_role=other_host"), reports)
        assertEquals("DNS lookup failed", error.message)
    }

    @Test
    fun `non-DNS failures do not produce a DNS diagnostic`() {
        val timeout = SocketTimeoutException("synthetic timeout")
        val failing = client.newBuilder().addInterceptor { throw timeout }.build()
        assertEquals(timeout, assertThrows(SocketTimeoutException::class.java) { failing.newCall(request("api/status").build()).execute() })
        assertEquals(emptyList<String>(), lookups)
        assertEquals(emptyList<String>(), reports)
    }

    @Test
    fun `cancellation inside admission does not enqueue the call`() = runBlocking<Unit> {
        val calls = AtomicInteger()
        val tracked = client.newBuilder().eventListener(object : EventListener() {
            override fun callStart(call: Call) { calls.incrementAndGet() }
        }).build()
        val attempt = launch {
            tracked.newCall(request("auth/native/token").post(secret.toRequestBody()).build()).await { enqueue ->
                cancel()
                enqueue()
                true
            }.close()
        }
        attempt.join()

        assertEquals(true, attempt.isCancelled)
        assertEquals(0, calls.get())
    }

    private fun request(path: String) = Request.Builder()
        .url("http://$lookupHost/base/$path?ticket=$secret")
        .header("Authorization", "Bearer $secret")
}