package org.evsyukov.hermes.data.remote

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.io.IOException
import java.util.UUID

/** A chat as the list in the sidebar shows it; [id] is the stored id the REST routes take. */
@Serializable
data class ChatSummary(
    val id: String,
    val title: String,
    val preview: String,
    val source: String,
    val model: String?,
    val startedAt: Double,
    val lastActive: Double,
    val messageCount: Int,
    val pinned: Boolean,
    val archived: Boolean,
    val active: Boolean,
    /**
     * The surface that created the chat, when the server keeps it apart from [source]: a local row
     * may have been started by a service. Null for a row without that provenance.
     */
    val createdSource: String? = null,
    /** Messages the user has not read yet, as the server's read watermark says. */
    val unread: Boolean = false,
    /**
     * The server's read watermark (`last_read_at`): when the chat was last read, 0 when it was marked
     * unread, null when the server never tracked it.
     */
    val lastReadAt: Double? = null,
    /** What the chat has spent so far; null while it has spent nothing. */
    val usage: SessionUsage? = null,
) {
    /** The title the sidebar shows: the server's, else the start of the first message; blank for an empty chat. */
    val label: String get() = title.ifBlank { preview }
}

/**
 * Tokens and money a chat has spent, as the server totals them after each turn. [input] counts every
 * token the model read, cached ones too; [costUsd] is null when the server knows no price for the
 * model, and [included] says the provider bills by subscription, not per token.
 */
@Serializable
data class SessionUsage(val input: Long, val output: Long, val costUsd: Double?, val included: Boolean)

@Serializable
data class HistoryPage(
    val rows: List<StoredMessage>,
    val session: String?,
    val profile: String?,
    @Transient val receiptRows: List<StoredMessage> = rows,
    /** Whether the server may hold rows older than [rows]. */
    val hasEarlier: Boolean = false,
    /** Last row of a complete saved prefix when more than one new page arrived. */
    val completeThrough: Long? = null,
    @Transient val requestScope: String? = null,
    @Transient val displayComplete: Boolean = false,
) {
    /** Saved rows are display data, never fresh receipts or offsets into a changed server page. */
    internal fun including(saved: HistoryPage?): HistoryPage {
        if (saved == null || session != saved.session || profile != saved.profile || saved.rows.isEmpty()) return this
        if (rows.isEmpty()) return saved.copy(receiptRows = emptyList())
        if (rows.any { it.rowId <= 0 } || saved.rows.any { it.rowId <= 0 }) return this
        if (rows.any { it.uid != null } || saved.rows.any { it.uid != null }) return mergeDisplay(saved)
        // A late snapshot can only prove coverage up to its own end, not a newer saved tail.
        val through = if (saved.hasEarlier) saved.completeThrough else saved.rows.last().rowId
        val connects = through != null && rows.any { row ->
            row.rowId <= through && saved.rows.binarySearchBy(row.rowId) { it.rowId } >= 0
        }
        val prefix = if (!hasEarlier || connects) maxOf(through ?: 0L, rows.last().rowId) else through
        val missing = prefix == null || prefix < maxOf(rows.last().rowId, saved.rows.last().rowId)
        val merged = saved.rows.associateByTo(sortedMapOf()) { it.rowId }
        rows.associateByTo(merged) { it.rowId }
        return copy(rows = merged.values.toList(), hasEarlier = missing, completeThrough = prefix.takeIf { missing })
    }

    // DISPLAY order is logical: copying the very first prompt can give it the largest physical id.
    private fun mergeDisplay(saved: HistoryPage): HistoryPage {
        val fresh = rows.associateBy { it.rowId }
        val legacy = saved.rows.any { it.uid == null }
        val older = rows.maxOf { it.rowId } < saved.rows.maxOf { it.rowId }
        // An old unversioned write must not bring retired physical ids back after migration.
        if (!legacy && !saved.hasEarlier && older && rows.all { it.uid == null }) {
            return saved.copy(receiptRows = receiptRows, requestScope = requestScope)
        }
        // Only an end-to-end DISPLAY read of a compressed chat can retire unidentifiable copies.
        val rebuild = legacy && !older && displayComplete && rows.any { it.compacted } && rows.all { it.uid != null }
        val previous = saved.rows.filterNot { rebuild && it.uid == null }.map { fresh[it.rowId] ?: it }
        val positions = previous.withIndex().associate { it.value.identity to it.index }
        val incoming = rows.mapTo(HashSet()) { it.identity }
        val overlap = incoming.any { it in positions }
        val merged = linkedMapOf<String, StoredMessage>()
        var cursor = 0
        fun keepUntil(end: Int) {
            while (cursor < end) {
                val row = previous[cursor++]
                if (row.identity !in incoming) merged[row.identity] = row
            }
        }
        // Weave missing rows around common anchors. Numeric ids identify rows, not display order.
        if (!overlap && !older) keepUntil(previous.size)
        for (row in rows) {
            val position = positions[row.identity]
            if (position != null) keepUntil(position)
            val prior = position?.let { previous[it] }
            merged[row.identity] = if (prior != null && prior.rowId > row.rowId) prior else row
        }
        keepUntil(previous.size)
        val missing = when {
            rebuild -> false
            older -> saved.hasEarlier && (hasEarlier || !positions.keys.all { it in incoming })
            else -> hasEarlier && (legacy || saved.hasEarlier || !overlap)
        }
        return copy(rows = merged.values.toList(), hasEarlier = missing, completeThrough = null)
    }
}

/** A hit of the full-text search with the matching piece of text. */
data class SearchHit(val chat: ChatSummary, val snippet: String, val role: String?)

/** A message of the history as `GET /api/sessions/{id}/messages` stores it. */
@Serializable
data class StoredMessage(
    val rowId: Long,
    val role: String,
    val text: String,
    val reasoning: String?,
    val toolCalls: List<ToolCallInfo>,
    val toolName: String?,
    val toolCallId: String?,
    val timestamp: Double,
    val hidden: Boolean,
    val images: List<String>,
    val displayKind: String? = null,
    val commentary: List<String> = emptyList(),
    val uid: String? = null,
    val compacted: Boolean = false,
    val submissionId: String? = null,
) {
    internal val identity: String get() = if (uid == null) "row:$rowId" else "$role:$uid"

    internal val isProcessBatch: Boolean get() = role == "user" && submissionId.isNullOrBlank() &&
        images.isEmpty() && processBatchHeader.matchesAt(text, 0) && notificationFooter.containsMatchIn(text)

    /** Untyped copies of notices and task snapshots also survive in older saved pages. */
    internal fun withoutModelNotices(): StoredMessage {
        if (role != "user" || hidden || displayKind != null) return this
        if (OLD_NOTICES.any { text.startsWith(it) } || isProcessBatch) return copy(hidden = true)
        if (TASK_HEADER !in text) return this
        val block = taskSnapshot() ?: return this
        val before = text.substring(0, block.first)
        val after = text.substring(block.last + 1).removePrefix("\n\n")
        val prompt = when {
            before.isEmpty() -> after
            after.isEmpty() -> before
            else -> "$before\n\n$after"
        }
        return copy(text = prompt, hidden = prompt.isBlank() && images.isEmpty())
    }

    // Both boundaries must be outside code examples, including examples in a later user turn.
    private fun taskSnapshot(): IntRange? {
        var start: Int? = null
        var fence: String? = null
        for (match in taskOrFence.findAll(text)) {
            val marker = match.groups[1]?.value
            if (marker != null) {
                if (fence == null) fence = marker
                else if (marker.startsWith(fence) && match.groupValues[2].isBlank()) fence = null
                continue
            }
            if (fence != null) continue
            if (match.value == TASK_FOOTER) {
                if (start != null) return start..match.range.last
                continue
            }
            if (start != null) continue
            // Plain prompts use a blank line. Image and text parts may be joined with one newline or none.
            val at = match.range.first
            start = when {
                at == 0 || text.startsWith("[image]", at - "[image]".length) -> at
                text.startsWith("\n\n", at - 2) -> at - 2
                text[at - 1] == '\n' && (images.isNotEmpty() || imageEnd.containsMatchIn(text.substring(0, at))) -> at - 1
                else -> null
            }
        }
        // shortcut: legacy continuations can be real replies, prefer keeping them until a footer is available.
        val from = start ?: return null
        val end = legacyTaskEnd.find(text, from) ?: return null
        return from..end.range.last
    }
}

private val OLD_NOTICES = listOf("[IMPORTANT: Background process ", "[ASYNC DELEGATION BATCH COMPLETE", "[System: ")
private val notificationFooter = Regex("""\n\n\[INTERNAL NOTIFICATION [^\]\n]*]\z""")
private val processBatchHeader = Regex(
    """\[IMPORTANT: \d+ background process results arrived while this session was busy\.[^\]\n]*]\n\n\[IMPORTANT: Background process """,
)

private const val TASK_HEADER = "[Your active task list was preserved across context compression]"
private const val TASK_FOOTER = "[End of preserved task list]"
private val taskOrFence = Regex(
    """^[ \t]*(`{3,}|~{3,})(.*)|\Q$TASK_HEADER\E\n- \[[>x ~?]\] |^\Q$TASK_FOOTER\E$""", RegexOption.MULTILINE,
)
private val imageEnd = Regex("""\[(?:image|screenshot(?: detail=(?:low|high|auto))?)]\n\z""")
private val legacyTaskEnd = Regex(
    """\((?:pending|in_progress|completed|cancelled)\)(?:\n\n\[Skills pruned during compression — reload before acting on these tasks]\n[^\n]+)?(?=\n\n|\n?\z)""",
)

@Serializable
data class ToolCallInfo(val id: String, val name: String, val arguments: String)

class ChatPage(val chats: List<ChatSummary>, val total: Int)

/** The chat routes of the dashboard that work over plain HTTP; the live chat goes through [GatewaySocket]. */
class ChatApi(
    private val http: HermesHttp,
    reads: Reads = NetworkReads(http, null, ""),
    cachedReads: Reads? = null,
    private val owner: org.evsyukov.hermes.data.server.WorkOwner? = null,
    private val scopeFor: ((String) -> String)? = null,
) {
    private val rawReads = reads
    /** Whether the answers of this API are the network's, so their rows may serve as receipts. */
    private val networkReceipts = rawReads !is CachedReads
    private val reads = object : Reads {
        override suspend fun kept(path: String, query: Map<String, Any?>): JsonElement = rawReads.kept(path, query)
        override suspend fun fresh(path: String, query: Map<String, Any?>): JsonElement = rawReads.fresh(path, query)
    }
    /** The same reads answered from the phone's cache alone; null without a cache. Not for changes. */
    val cached: ChatApi? = cachedReads?.let { ChatApi(http, it, owner = owner) }

    private suspend fun request(build: okhttp3.Request.Builder.() -> Unit): JsonElement =
        if (owner == null) http.json(build) else http.json(owner, build)

    /** A page of chats, newest activity first; [sources] keeps only those sources, [excludeSources] drops them. */
    suspend fun list(offset: Int = 0, limit: Int = 50, archived: Boolean = false, sources: String? = null, excludeSources: String? = null): ChatPage {
        val root = reads.kept(
            "api/sessions",
            mapOf(
                "limit" to limit,
                "offset" to offset,
                "order" to "recent",
                "archived" to if (archived) "only" else "exclude",
                "min_messages" to 1,
                "sources" to sources,
                "exclude_sources" to excludeSources,
            ),
        ).jsonObject
        val chats = (root["sessions"] as? JsonArray ?: root["data"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.let(::summary) }.orEmpty()
        return ChatPage(chats, root.long("total")?.toInt() ?: chats.size)
    }

    suspend fun get(id: String): ChatSummary? {
        val root = reads.kept("api/sessions/$id") as? JsonObject ?: return null
        return summary((root["session"] as? JsonObject) ?: root)
    }

    /** A saved task needs current existence, not a cached detail left by the last visit. */
    internal suspend fun exists(id: String): Boolean {
        val root = reads.fresh("api/sessions/$id") as? JsonObject ?: return false
        return ((root["session"] as? JsonObject) ?: root).string("id") == id
    }

    suspend fun search(query: String, limit: Int = 50): List<SearchHit> {
        if (query.isBlank()) return emptyList()
        val root = reads.fresh("api/sessions/search", mapOf("q" to query, "limit" to limit)).jsonObject
        return (root["results"] as? JsonArray)?.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val chat = summary(obj, idKey = "session_id") ?: return@mapNotNull null
            SearchHit(chat, obj.string("snippet").orEmpty(), obj.string("role"))
        }.orEmpty()
    }

    suspend fun messages(id: String, limit: Int = 500): List<StoredMessage> = history(id, limit).rows

    suspend fun history(id: String, limit: Int = 500): HistoryPage {
        val root = reads.kept("api/sessions/$id/messages", mapOf("limit" to limit, "order" to "oldest", "inline_images" to false)).jsonObject
        val rows = (root["messages"] as? JsonArray ?: root["data"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.let(::message) }.orEmpty()
        return HistoryPage(rows, root.string("session_id"), root.string("profile"), rows)
    }

    /**
     * The newest [HISTORY_PAGE] rows of the chat, oldest first, read through the kept route so an
     * open can show them offline. On the network API the rows also double as
     * [HistoryPage.receiptRows]; a page read from the phone's cache carries none.
     */
    suspend fun recentHistory(id: String): HistoryPage {
        val scope = scopeFor?.invoke(id)
        val root = reads.kept(
            "api/sessions/$id/messages",
            mapOf("limit" to HISTORY_PAGE, "order" to "latest", "inline_images" to false, "include_compacted" to true),
        ).jsonObject
        val rows = parseRows(root)
        return HistoryPage(
            rows, root.string("session_id"), root.string("profile"),
            if (networkReceipts) rows else emptyList(),
            hasEarlier = more(root) ?: (rows.size >= HISTORY_PAGE),
            displayComplete = networkReceipts && more(root) == false,
            requestScope = scope,
        )
    }

    /**
     * The rows just before [current], oldest first. The request starts one row inside [current] and
     * carries that oldest row as an anchor, so rows added above the page since it was read do not
     * shift it: only rows answered before the anchor are appended, never a duplicate. A page whose
     * session, profile or anchor no longer matches [current] throws instead of joining another
     * lineage, and the rows of this fresh answer alone join [current]'s receipts.
     */
    suspend fun earlierHistory(id: String, current: HistoryPage): HistoryPage {
        if (!current.hasEarlier) return current
        val anchor = current.rows.firstOrNull() ?: return current.copy(hasEarlier = false)
        if (anchor.rowId <= 0) throw IOException("History of $id cannot page: the oldest row has no stable id")
        val limit = HISTORY_PAGE + EARLIER_OVERLAP
        val offset = (current.rows.size - EARLIER_OVERLAP).coerceAtLeast(0)
        val root = reads.fresh(
            "api/sessions/$id/messages",
            mapOf("limit" to limit, "offset" to offset, "order" to "latest", "inline_images" to false, "include_compacted" to true),
        ).jsonObject
        val page = HistoryPage(parseRows(root), root.string("session_id"), root.string("profile"))
        if (!sameLineage(current, page)) throw IOException("History of $id changed while paging")
        val at = page.rows.indexOfFirst { it.rowId == anchor.rowId }
        if (at < 0) throw IOException("History of $id moved while paging: row ${anchor.rowId} is not in the previous page")
        if (at == 0) {
            // Older servers omit has_more, so only a short page proves the end there.
            if (!(more(root) ?: (page.rows.size == limit))) {
                return current.copy(hasEarlier = false, displayComplete = more(root) == false)
            }
            throw IOException("History of $id moved while paging: no row older than ${anchor.rowId}")
        }
        val older = page.rows.subList(0, at)
        return HistoryPage(
            rows = older + current.rows,
            session = current.session,
            profile = current.profile,
            receiptRows = older + current.receiptRows,
            hasEarlier = more(root) ?: (page.rows.size == limit),
            displayComplete = more(root) == false,
            requestScope = current.requestScope,
        )
    }

    private fun more(root: JsonObject): Boolean? = (root["pagination"] as? JsonObject)?.bool("has_more")

    private fun parseRows(root: JsonObject): List<StoredMessage> =
        (root["messages"] as? JsonArray ?: root["data"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.let(::message) }.orEmpty()

    private fun sameLineage(current: HistoryPage, page: HistoryPage): Boolean =
        current.session == page.session && current.profile == page.profile

    /**
     * The newest answer of the chat written after [after]: text the assistant showed, not its reasoning,
     * its tool calls or the user's words. The history is read back page by page as far as [after],
     * however many tool runs came since; null when no answer is newer.
     */
    suspend fun lastReply(id: String, after: Double): StoredMessage? = lastReply(id, after) { it }

    /** Skip rows with no [select] result without losing an earlier answer on this or another page. */
    internal suspend fun <T : Any> lastReply(id: String, after: Double, select: (StoredMessage) -> T?): T? {
        var offset = 0
        while (true) {
            val root = reads.fresh("api/sessions/$id/messages", mapOf("limit" to REPLY_PAGE, "offset" to offset, "order" to "latest", "inline_images" to false)).jsonObject
            val page = (root["messages"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.let(::message) }.orEmpty()
            val newer = page.filter { it.timestamp > after }
            newer.filter { it.readAnswer() }.sortedByDescending { it.timestamp }.firstNotNullOfOrNull(select)?.let { return it }
            if (page.isEmpty() || newer.size < page.size) return null
            offset += REPLY_PAGE
        }
    }

    /** Renames, pins, archives or marks read; the dashboard takes such a change only with the revision it was made on. */
    suspend fun mutate(id: String, title: String? = null, pinned: Boolean? = null, archived: Boolean? = null, unread: Boolean? = null) {
        val fence = fence(id)
        val body = buildJsonObject {
            put("request_id", fence.requestId)
            fence.revision?.let { put("expected_revision", it) }
            fence.generation?.let { put("expected_generation", it) }
            title?.let { put("title", it) }
            pinned?.let { put("pinned", it) }
            archived?.let { put("archived", it) }
            unread?.let { put("unread", it) }
        }
        val path = "api/sessions/$id"
        if (owner == null) http.patchJson(path, body) else http.patchJson(owner, path, body)
    }

    suspend fun delete(id: String) {
        val fence = fence(id)
        val path = buildString {
            append("api/sessions/$id?request_id=${fence.requestId}")
            fence.revision?.let { append("&expected_revision=$it") }
            fence.generation?.let { append("&expected_generation=$it") }
        }
        if (owner == null) http.delete(path) else http.delete(owner, path)
    }

    /**
     * Streams a file to [target], an absolute path on the server (`/api/files/upload-stream`);
     * returns the path the server wrote, for the prompt to point the agent at.
     */
    suspend fun upload(file: File, name: String, mime: String?, target: String): UploadedFile {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("path", target)
            .addFormDataPart("overwrite", "true")
            .addFormDataPart("file", name, file.asRequestBody(mime?.toMediaTypeOrNull()))
            .build()
        val answer = request { url(http.endpoint("api/files/upload-stream").build()).post(body) }.jsonObject
        return UploadedFile(path = answer.string("path") ?: target, name = name, mime = mime)
    }

    /** Speech to text by the provider configured on the server; silence gives an empty string. */
    suspend fun transcribe(audio: ByteArray, mime: String): String {
        val dataUrl = "data:$mime;base64," + java.util.Base64.getEncoder().encodeToString(audio)
        val body = buildJsonObject { put("data_url", dataUrl); put("mime_type", mime) }
        val answer = (if (owner == null) http.postJson("api/audio/transcribe", body) else http.postJson(owner, "api/audio/transcribe", body)).jsonObject
        return answer.string("transcript").orEmpty()
    }

    /** A URL that downloads a file the agent wrote or got; the token rides in the query string. */
    suspend fun downloadUrl(path: String): String {
        val token = if (owner == null) http.accessToken() else http.accessToken(owner)
        val url = http.endpoint("api/files/download").addQueryParameter("path", path)
        if (token != null) url.addQueryParameter("token", token)
        return url.build().toString()
    }

    private data class Fence(val requestId: String, val revision: Long?, val generation: Long?)

    private suspend fun fence(id: String): Fence {
        val snapshot = reads.fresh("api/sessions/$id/mutation-snapshot").jsonObject
        return Fence(UUID.randomUUID().toString(), snapshot.long("runtime_revision"), snapshot.long("runtime_generation"))
    }

    companion object {
        /** Rows of one history page: the recent open and each earlier page. */
        private const val HISTORY_PAGE = 50

        /** The one row of the page already shown that an earlier page asks again, to anchor it. */
        private const val EARLIER_OVERLAP = 1

        /** Rows of the history read at a time when looking for the newest answer. */
        private const val REPLY_PAGE = 50

        /** A message the user sent while the agent worked; `display_content` holds their words. */
        private const val STEER = "steer"

        fun summary(obj: JsonObject, idKey: String = "id"): ChatSummary? {
            val id = obj.string(idKey) ?: obj.string("id") ?: return null
            val started = obj.double("started_at") ?: obj.double("session_started") ?: 0.0
            return ChatSummary(
                id = id,
                title = obj.string("title").orEmpty(),
                preview = obj.string("preview").orEmpty(),
                source = obj.string("source").orEmpty(),
                model = obj.string("model"),
                startedAt = started,
                lastActive = obj.double("last_active") ?: obj.double("last_activity_at") ?: started,
                messageCount = obj.long("message_count")?.toInt() ?: 0,
                pinned = obj.flag("pinned"),
                archived = obj.flag("archived"),
                active = obj.flag("is_active"),
                createdSource = obj.string("created_source")?.takeIf { it.isNotBlank() },
                unread = obj.flag("unread"),
                lastReadAt = obj.double("last_read_at"),
                usage = usage(obj),
            )
        }

        fun usage(obj: JsonObject): SessionUsage? {
            val input = (obj.long("input_tokens") ?: 0) + (obj.long("cache_read_tokens") ?: 0) + (obj.long("cache_write_tokens") ?: 0)
            val output = obj.long("output_tokens") ?: 0
            if (input == 0L && output == 0L) return null
            // The billed amount when the provider reported one, else the server's estimate by its price list.
            val cost = obj.double("actual_cost_usd")?.takeIf { it > 0 } ?: obj.double("estimated_cost_usd")?.takeIf { it > 0 }
            return SessionUsage(input, output, cost, included = cost == null && obj.string("cost_status") == "included")
        }

        fun message(obj: JsonObject): StoredMessage {
            val content = obj["content"]
            val images = mutableListOf<String>()
            val text = when (content) {
                is JsonPrimitive -> content.content
                is JsonArray -> content.mapNotNull { part ->
                    val p = part as? JsonObject ?: return@mapNotNull null
                    when (p.string("type")) {
                        "text", "input_text" -> p.string("text")
                        "image_url" -> {
                            (p["image_url"] as? JsonObject)?.string("url")?.let(images::add)
                            null
                        }
                        else -> null
                    }
                }.joinToString("\n")
                else -> ""
            }
            val calls = (obj["tool_calls"] as? JsonArray)?.mapNotNull { call ->
                val c = call as? JsonObject ?: return@mapNotNull null
                val function = c["function"] as? JsonObject
                ToolCallInfo(
                    id = c.string("id").orEmpty(),
                    name = function?.string("name") ?: c.string("name").orEmpty(),
                    arguments = function?.get("arguments")?.let { if (it is JsonPrimitive) it.content else it.toString() }.orEmpty(),
                )
            }.orEmpty()
            val role = obj.string("role") ?: "assistant"
            // Redirects carry the checkpoint in model-only text, not in display_kind.
            val kind = obj.string("display_kind") ?: if (role == "user" &&
                obj.string("api_content")?.startsWith("[Context from the interrupted assistant response]\n" +
                    "[This response was interrupted by a user correction.]") == true) STEER else null
            // A user row of another kind is what the server told the model on its own: a finished
            // background process, results of subagents, a notice. The user did not write it.
            val toModel = role == "user" && kind != null && kind != STEER
            val summary = obj.flag("_compressed_summary")
            val projection = (obj["display_content"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val shown = projection ?: if (summary) "" else text
            return StoredMessage(
                rowId = obj.long("id") ?: 0,
                role = role,
                text = shown,
                reasoning = if (summary || "display_reasoning" in obj) obj.string("display_reasoning")
                    else obj.string("reasoning") ?: obj.string("reasoning_content"),
                commentary = (obj["display_commentary"] as? JsonArray)?.mapNotNull {
                    (it as? JsonPrimitive)?.takeIf { part -> part.isString }?.content?.takeIf(String::isNotBlank)
                }.orEmpty(),
                toolCalls = if (summary) emptyList() else calls,
                toolName = obj.string("tool_name"),
                toolCallId = obj.string("tool_call_id"),
                timestamp = obj.double("timestamp") ?: 0.0,
                hidden = kind == "hidden" || toModel || summary && shown.isBlank(),
                images = if (summary) emptyList() else images,
                displayKind = kind,
                uid = (obj["message_uid"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(String::isNotBlank),
                compacted = obj.flag("compacted"),
                submissionId = (obj["display_metadata"] as? JsonObject)?.string("submission_id"),
            ).withoutModelNotices()
        }

        /** SQLite keeps flags as 0 and 1; the router turns some of them into booleans. */
        private fun JsonObject.flag(key: String): Boolean = when (val v = this[key]) {
            is JsonPrimitive -> v.content == "true" || v.content == "1"
            else -> false
        }
    }
}

data class UploadedFile(val path: String, val name: String, val mime: String?)

/**
 * A stored row the transcript draws as an answer: the assistant's own words, never its reasoning,
 * tool calls or a row the server hid. It is the only evidence a read watermark may take a time from,
 * and the same row [ChatApi.lastReply] looks for after a mark.
 */
internal fun StoredMessage.readAnswer(): Boolean = role == "assistant" && text.isNotBlank() && !hidden

internal fun JsonElement.objectOrNull(): JsonObject? = this as? JsonObject