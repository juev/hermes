package org.evsyukov.hermes.data.server

import android.util.Log
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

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
            val role = when ((failure as? LookupFailure)?.host) {
                null -> "unknown"
                request.url.host -> "request_host"
                else -> "other_host"
            }
            if (!chain.call().isCanceled()) {
                reportDnsFailure("DNS lookup failed operation=${request.dnsOperation()} hostname_role=$role")
            }
            // Even the error shown by callers (or logged by the socket) must not contain a host.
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

private fun Request.dnsOperation(): String {
    val path = url.encodedPath
    return when {
        header("Upgrade").equals("websocket", ignoreCase = true) -> "socket_upgrade"
        path.endsWith("/api/status") -> "status"
        path.endsWith("/api/system/stats") -> "system_stats"
        path.endsWith("/auth/native/refresh") -> "token_refresh"
        path.endsWith("/api/auth/ws-ticket") -> "socket_ticket"
        else -> "http_request"
    }
}
