package org.evsyukov.hermes.data.server

import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** A Hermes dashboard the app talks to, as the user entered it. */
@Serializable
data class ServerProfile(
    val id: String,
    val name: String,
    val baseUrl: String,
    val requiresDirectConfirmation: Boolean = false,
) {
    /** A pending address is displayable, but never a network destination. */
    val url: HttpUrl? get() = if (requiresDirectConfirmation) null else normalizeBaseUrl(baseUrl)?.toHttpUrlOrNull()
}

/**
 * Adds https:// to a bare host and drops the trailing slash, so `hermes.example.org/` and
 * `https://hermes.example.org` name the same server. Returns null for anything else than http(s).
 */
fun normalizeBaseUrl(input: String): String? {
    val trimmed = input.trim().trimEnd('/')
    if (trimmed.isEmpty()) return null
    val withScheme = if ("://" in trimmed) trimmed else "https://$trimmed"
    val url = withScheme.toHttpUrlOrNull() ?: return null
    if (url.scheme != "http" && url.scheme != "https") return null
    return url.toString().trimEnd('/')
}
