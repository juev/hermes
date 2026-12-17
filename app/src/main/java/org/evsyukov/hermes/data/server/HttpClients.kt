package org.evsyukov.hermes.data.server

import android.util.Log
import kotlinx.coroutines.delay
import okhttp3.Authenticator
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import org.evsyukov.hermes.data.remote.await
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

fun baseClient(): OkHttpClient = baseClient(Dns.SYSTEM) { Log.w("HermesNetwork", it) }

internal fun baseClient(dns: Dns, reportDnsFailure: (String) -> Unit): OkHttpClient = OkHttpClient.Builder()
    .dns { hostname ->
        try {
            dns.lookup(hostname)
        } catch (_: UnknownHostException) {
            throw LookupFailure(hostname)
        }
    }
    .addInterceptor { chain ->
        val request = chain.request()
        try {
            chain.proceed(request)
        } catch (failure: UnknownHostException) {
            val role = when (failure) {
                is TokenLookupFailure -> failure.hostnameRole
                is LookupFailure -> hostnameRole(failure.host, request.url.host)
                else -> "unknown"
            }
            if (!chain.call().isCanceled()) {
                reportDnsFailure("DNS lookup failed operation=${request.dnsOperation()} hostname_role=$role")
            }
            // Even the error shown by callers (or logged by the socket) must not contain a host.
            // OkHttp attaches later route failures to the first one. A mixed failure is not DNS-only.
            if (failure is TokenLookupFailure && failure.suppressed.isEmpty()) throw TokenLookupFailure(role)
            throw UnknownHostException("DNS lookup failed")
        }
    }
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(120, TimeUnit.SECONDS)
    .writeTimeout(120, TimeUnit.SECONDS)
    // The chat socket stays open for hours; pings notice a dead network before the user does.
    .pingInterval(20, TimeUnit.SECONDS)
    .build()

private class LookupFailure(val host: String) : UnknownHostException()
private class TokenLookupFailure(val hostnameRole: String) : UnknownHostException("DNS lookup failed")

private fun hostnameRole(lookup: String, request: String) = if (lookup == request) "request_host" else "other_host"

internal suspend fun OkHttpClient.awaitTokenExchange(request: Request, admit: (() -> Unit) -> Boolean): Response {
    val transmissionPossible = AtomicBoolean(false)
    val exchangeClient = newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .authenticator(Authenticator.NONE)
        .proxyAuthenticator(Authenticator.NONE)
        .dns { host ->
            try {
                dns.lookup(host).ifEmpty { throw UnknownHostException() }
            } catch (_: UnknownHostException) {
                throw TokenLookupFailure(hostnameRole(host, request.url.host))
            }
        }
        .addNetworkInterceptor { chain ->
            transmissionPossible.set(true)
            chain.proceed(chain.request())
        }
        .build()
    val delegate = checkNotNull(request.body)
    val body = object : RequestBody() {
        override fun contentType() = delegate.contentType()
        override fun contentLength() = delegate.contentLength()
        override fun writeTo(sink: BufferedSink) = delegate.writeTo(sink)
        // This also blocks OkHttp's remaining body-bearing follow-ups, such as HTTP 503 Retry-After: 0.
        override fun isOneShot() = true
    }
    val exchange = request.newBuilder().post(body).build()
    val delays = longArrayOf(500, 1_000, 2_000, 2_500).iterator()
    while (true) {
        try {
            return exchangeClient.newCall(exchange).await(bufferBody = true, admit = admit)
        } catch (failure: TokenLookupFailure) {
            // Only the resolver can mark a failure. Never repeat a possibly transmitted code.
            if (transmissionPossible.get() || !delays.hasNext()) throw failure
            delay(delays.nextLong())
        }
    }
}

private fun Request.dnsOperation(): String {
    val path = url.encodedPath
    return when {
        header("Upgrade").equals("websocket", ignoreCase = true) -> "socket_upgrade"
        path.endsWith("/api/status") -> "status"
        path.endsWith("/api/system/stats") -> "system_stats"
        path.endsWith("/auth/native/refresh") -> "token_refresh"
        path.endsWith("/auth/native/token") -> "token_exchange"
        path.endsWith("/api/auth/ws-ticket") -> "socket_ticket"
        else -> "http_request"
    }
}
