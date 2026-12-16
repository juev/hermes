package org.evsyukov.hermes.data.remote

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.evsyukov.hermes.data.server.WorkOwner
import java.security.MessageDigest

private fun JsonObject.field(key: String): String =
    requireNotNull((get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content)

// Hermes identifies a memory by the first 12 hex digits of the full entry, never by its preview.
private fun fingerprint(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).toHexString(0, 6)

internal class ProfileDocuments(private val http: HermesHttp, private val owner: WorkOwner) {
    suspend fun current(): String = http.getJson(owner, "api/profiles/active").jsonObject.field("current").also {
        require(it != "custom" && it.matches(Regex("[a-z0-9][a-z0-9_-]{0,63}")))
    }

    suspend fun soul(profile: String): String? {
        val response = http.getJson(owner, "api/profiles/$profile/soul").jsonObject
        return when (response["exists"]) {
            JsonPrimitive(true) -> response.field("content")
            JsonPrimitive(false) -> null
            else -> error("Missing SOUL file status")
        }
    }

    suspend fun graph(profile: String) = http.getJson(owner, "api/learning/graph", mapOf("profile" to profile))
        .jsonObject.getValue("nodes").jsonArray.map { it.jsonObject }.filter { it.field("kind") == "memory" }
        .groupBy({ it.field("memorySource") }, { it.field("id") })

    suspend fun entries(profile: String, source: String, ids: List<String>): List<String> = ids.map { id ->
        require(id.matches(Regex("memory:$source:[0-9]+:[0-9a-f]{12}")))
        val node = http.getJson(owner, "api/learning/node", mapOf("profile" to profile, "id" to id)).jsonObject
        require(node.field("id") == id && node.field("kind") == "memory" && node["ok"] == JsonPrimitive(true))
        node.field("content").also { require(it.isNotBlank() && id.endsWith(":" + fingerprint(it))) }
    }

    suspend fun saveSoul(profile: String, original: String, content: String) {
        // The native SOUL endpoint has no conditional PUT. Check immediately before the write.
        if (soul(profile) != original) throw HermesException(409, "Instructions changed")
        put("api/profiles/$profile/soul", buildJsonObject { put("content", content) })
    }

    suspend fun saveEntries(profile: String, source: String, edits: Map<String, String>, saved: (String) -> Unit) {
        // Re-resolve fingerprints on every save: positions can move and an edit changes its ID.
        val ids = graph(profile)[source].orEmpty()
        val byHash = ids.associateBy { it.substringAfterLast(':') }
        val changes = edits.map { (original, text) ->
            val id = byHash[fingerprint(original)]
            if (ids.size != byHash.size || id == null || !id.matches(Regex("memory:$source:[0-9]+:[0-9a-f]{12}")) ||
                fingerprint(text) in byHash) throw HermesException(409, "Memory changed or duplicated")
            Triple(id, original, text)
        }
        // Shrink first so an edit that frees space counts toward the server budget.
        for ((id, original, text) in changes.sortedBy { it.third.length - it.second.length }) {
            put("api/learning/node", buildJsonObject {
                put("profile", profile)
                put("id", id)
                put("content", text)
            })
            saved(original)
        }
    }

    private suspend fun put(path: String, body: JsonObject) {
        check(http.putJsonOnce(owner, path, body).jsonObject["ok"] == JsonPrimitive(true))
    }
}
