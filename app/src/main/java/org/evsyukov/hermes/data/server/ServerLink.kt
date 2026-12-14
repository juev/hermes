package org.evsyukov.hermes.data.server

import java.net.URI
import java.net.URLDecoder
import java.util.UUID

/** Server links only prefill the direct connection form. */
fun parseServerLink(link: String): ServerProfile? {
    val uri = try {
        URI(link)
    } catch (e: Exception) {
        return null
    }
    if (uri.scheme != SCHEME || uri.host != HOST) return null
    val params = uri.rawQuery.orEmpty().split('&').filter { it.contains('=') }.associate { pair ->
        val key = URLDecoder.decode(pair.substringBefore('='), "UTF-8")
        val value = URLDecoder.decode(pair.substringAfter('='), "UTF-8")
        if (key == "route" && !value.equals("direct", ignoreCase = true)) return null
        if (key !in setOf("name", "url", "route")) return null
        key to value
    }
    val url = normalizeBaseUrl(params["url"].orEmpty()) ?: return null
    return ServerProfile(
        id = UUID.randomUUID().toString(),
        name = params["name"]?.takeIf { it.isNotBlank() } ?: "Hermes",
        baseUrl = url,
    )
}

const val SCHEME = "org.evsyukov.hermes"
private const val HOST = "add-server"
