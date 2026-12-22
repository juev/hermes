package org.evsyukov.hermes.data.server

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.evsyukov.hermes.chat.ObservationTicket
import org.evsyukov.hermes.data.remote.ChatSummary
import org.evsyukov.hermes.data.remote.HistoryPage
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import org.evsyukov.hermes.AppStrings
import org.evsyukov.hermes.R
import org.evsyukov.hermes.data.auth.CallbackPageText
import org.evsyukov.hermes.data.auth.CallbackResult
import org.evsyukov.hermes.data.auth.LoopbackReceiver
import org.evsyukov.hermes.data.auth.PkceRequest
import org.evsyukov.hermes.data.auth.authorizeUrl
import org.evsyukov.hermes.data.cache.ReadingPosition
import org.evsyukov.hermes.data.cache.ResponseCache
import org.evsyukov.hermes.data.remote.AdminApi
import org.evsyukov.hermes.data.remote.CachedReads
import org.evsyukov.hermes.data.remote.ChatApi
import org.evsyukov.hermes.data.remote.HermesException
import org.evsyukov.hermes.data.remote.HermesHttp
import org.evsyukov.hermes.data.remote.HermesJson
import org.evsyukov.hermes.data.remote.NetworkReads
import org.evsyukov.hermes.data.remote.cacheKey
import org.evsyukov.hermes.data.remote.consume
import org.evsyukov.hermes.data.remote.await
import org.evsyukov.hermes.data.remote.bool
import org.evsyukov.hermes.data.remote.errorOf
import org.evsyukov.hermes.data.remote.parseTokens
import org.evsyukov.hermes.data.remote.str
import org.evsyukov.hermes.data.remote.toBody
import java.io.IOException

/** What `/api/status` says about signing in, read before the user signs in. */
data class AuthInfo(val required: Boolean, val nativePkce: Boolean, val providers: List<String>, val version: String?)

/** Legacy workers can still take shared images after their submit replies, including queued text. */
internal class LegacyAdmission {
    val staging = kotlinx.coroutines.sync.Mutex()
    private var waiting = 0
    private var started = false
    private var queued = false
    private var lastBoundary = -1L

    @Synchronized fun awaitingPickup() = waiting > 0
    @Synchronized fun submitting() { waiting++ }
    @Synchronized fun queued() { queued = waiting > 0 }

    @Synchronized fun release() {
        if (waiting > 0) waiting--
        if (waiting == 0) queued = false
    }

    @Synchronized fun boundary(seq: Long?, start: Boolean, failed: Boolean = false) {
        // Multiple screens observing the same live session must count a frame only once.
        if (seq != null && seq <= lastBoundary) return
        if (seq != null) lastBoundary = seq
        if (start || (failed && !started)) release()
        started = start
    }

    @Synchronized fun resumedIdle() {
        // The server can be idle between a completion and draining a queued prompt.
        if (staging.isLocked) return
        if (!queued) waiting = 0
        started = false
    }
}

/** The APIs of one server, bound to its HTTP client and its tokens. */
class ServerSession(
    val profile: ServerProfile,
    val client: OkHttpClient,
    private val store: ServerStore,
    private val strings: AppStrings,
    /** Keeps the answers of chats and screens on the phone; a session only tried out has none. */
    private val cache: ResponseCache? = null,
) {
    private val authority = store.authority
    val observations get() = store.observations
    // Legacy image staging belongs to the live session, even if the screen is reopened.
    internal val unconfirmedPictures = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    internal val stagedPictures = java.util.concurrent.ConcurrentHashMap.newKeySet<Pair<String, String>>()
    private val legacyAdmissions = java.util.concurrent.ConcurrentHashMap<Pair<WorkOwner, String>, LegacyAdmission>()
    internal fun legacyAdmission(owner: WorkOwner, live: String) =
        legacyAdmissions.getOrPut(owner to live) { LegacyAdmission() }
    val observationServer: String get() = profile.url.toString()

    /** Suspension gates for actual native/cleanup boundary fixtures; absent in app use. */
    @Volatile
    internal var beforeNativeBootstrap: (suspend () -> Unit)? = null
    @Volatile
    internal var afterNativeCommit: (suspend (WorkOwner) -> Unit)? = null
    internal val localDataEnabled: Boolean get() = keepsLocalData

    val http = HermesHttp(
        base = requireNotNull(profile.url) { "Bad server address ${profile.baseUrl}" },
        client = client,
        tokens = { authority.currentCredentials(profile.id) },
        strings = strings,
        lifetime = authority,
        profileId = profile.id,
        saveTokensAt = { tokens, at, rejectedBearer -> authority.commitRefresh(store, profile.id, at, tokens, rejectedBearer) },
        credentialsAt = { at -> authority.credentials(profile.id, at) },
        holdsAt = { at -> authority.holds(profile.id, at) },
        refreshScope = store.scope,
    )
    /** False once the server left the phone or was signed out, so a late answer is not kept again. */
    @Volatile
    private var keepsLocalData = true

    /** The profile and generation work starting now belongs to. A producer captures it once, early. */
    fun owner(): WorkOwner = authority.owner(profile.id)
    fun holds(owner: WorkOwner): Boolean = owner.profileId == profile.id && authority.holds(profile.id, owner.generation)
    fun <T> publish(owner: WorkOwner, block: () -> T): T? =
        if (owner.profileId != profile.id) null else authority.publish(owner, block)

    private val reads = NetworkReads(http, cache, profile.id, authority) { keepsLocalData }
    private val cachedReads = cache?.let { CachedReads(it, profile.id, authority) }
    val admin = AdminApi(http, reads, cachedReads)
    val chat = ChatApi(http, reads, cachedReads)

    /**
     * The chat routes of a chain that captured [owner] before it started: what it keeps stays bound
     * to that generation, so a later request of the same chain cannot borrow a newer permission.
     */
    fun chatFor(owner: WorkOwner): ChatApi = ChatApi(http, reads.ownedBy(owner), cachedReads?.ownedBy(owner), owner) { historyScope(owner, it) }

    // The process generation fences writes, but is not a stable identity across restarts.
    internal val credentialChanges get() = authority.credentialChanges
    internal fun revoked(owner: WorkOwner) = authority.revoked(owner)

    internal suspend fun awaitHistoryOwnerRetirement(owner: WorkOwner) {
        combine(authority.owners, credentialChanges) { _, _ -> !holds(owner) || revoked(owner) }.first { it }
    }

    internal fun historyPrefix(owner: WorkOwner) = authority.historyPrefix(owner, observationServer)

    internal fun historyDeleted(owner: WorkOwner, id: String) = authority.historyDeleted(profile.id, historyPrefix(owner) + id)

    internal fun historyScope(owner: WorkOwner, id: String): String {
        val key = historyPrefix(owner) + id
        return "${authority.historyVersion(profile.id, key)}:$key"
    }

    internal fun currentHistory(owner: WorkOwner, id: String, page: HistoryPage) =
        page.requestScope == null || page.requestScope == historyScope(owner, id)

    // A failed final write must outlive its controller. Only retry under the same history gate and scope.
    private val pendingPositions = mutableMapOf<String, Pair<String, ReadingPosition?>>()

    internal inner class ReadingPlace(val owner: WorkOwner, val id: String) {
        val scope = historyScope(owner, id)
        private val key = scope.substringAfter(':')
        fun current() = keepsLocalData && holds(owner) && !revoked(owner) && scope == historyScope(owner, id)

        suspend fun read(): ReadingPosition? = authority.withHistory {
            if (!current()) return@withHistory null
            val pending = pendingPositions[key]
            if (pending?.first != scope) return@withHistory cache?.position(profile.id, key)
            write(pending.second)
            pending.second
        }

        suspend fun save(position: ReadingPosition?) = authority.withHistory {
            if (current()) write(position)
        }

        private suspend fun write(position: ReadingPosition?) {
            pendingPositions[key] = scope to position
            cache?.savePosition(profile.id, key, position)
            pendingPositions.remove(key)
        }
    }

    internal suspend fun undoHistory(
        owner: WorkOwner, id: String, rowId: Long?, anchor: Long?, localPrompts: List<String>, scope: String,
        onInvalidated: (ReadingPlace) -> Unit,
    ) {
        if (cache == null || owner.profileId != profile.id) return
        // A stalled observation journal holds the auth gate. Undo only needs the history lock.
        authority.withHistory {
            if (!holds(owner) || scope != historyScope(owner, id)) return@withHistory
            val key = historyPrefix(owner) + id
            authority.invalidateHistory(profile.id, key)
            pendingPositions.remove(key)
            onInvalidated(ReadingPlace(owner, id))
            val (header, saved) = cache.saved(profile.id, key) ?: return@withHistory
            val at = saved.rows.indexOfLast { it.role == "user" && !it.hidden }
            val user = saved.rows.getOrNull(at) ?: return@withHistory
            if (rowId != null) {
                if (user.rowId != rowId) return@withHistory
            } else {
                // Without an ACK require the entire local sequence, not just a matching last prompt.
                val start = if (anchor == null) 0 else saved.rows.indexOfLast { it.rowId == anchor } + 1
                if (start == 0 && (anchor != null || saved.hasEarlier)) return@withHistory
                val prompts = saved.rows.subList(start, at + 1).filter { it.role == "user" && !it.hidden }
                if (prompts.map { it.text } != localPrompts) return@withHistory
            }
            if (at == 0) cache.drop(profile.id, key) else {
                val kept = saved.rows.take(at)
                val complete = !saved.hasEarlier || kept.last().rowId <= (saved.completeThrough ?: 0L)
                cache.save(profile.id, key, header.copy(messageCount = at, lastActive = kept.last().timestamp),
                    saved.copy(rows = kept, hasEarlier = !complete, completeThrough = saved.completeThrough.takeUnless { complete }))
            }
        }
    }

    internal suspend fun savedChats(owner: WorkOwner): List<ChatSummary> = withContext(Dispatchers.IO) {
        authority.withOwner(owner) {
            if (keepsLocalData && owner.profileId == profile.id) cache?.savedChats(profile.id, historyPrefix(owner)) else null
        }.orEmpty()
    }

    internal suspend fun savedHistory(owner: WorkOwner, id: String) = withContext(Dispatchers.IO) {
        authority.withOwner(owner) {
            if (keepsLocalData && owner.profileId == profile.id) cache?.saved(profile.id, historyPrefix(owner) + id) else null
        }
    }

    /** Serialize the merge with deletion, late close/turn responses and other controllers. */
    internal suspend fun retainHistory(
        owner: WorkOwner, ticket: ObservationTicket, id: String, page: HistoryPage,
        summary: ChatSummary? = null, wanted: () -> Boolean = { true },
    ): HistoryPage = withContext(Dispatchers.IO) {
        if (cache == null || owner.profileId != profile.id || page.session != null && page.session != id) return@withContext page
        authority.withHistory {
            if (!holds(owner) || !keepsLocalData || !currentHistory(owner, id, page) || !observations.valid(ticket, id) || !wanted()) return@withHistory page
            val key = historyPrefix(owner) + id
            val old = cache.saved(profile.id, key)
            val merged = page.including(old?.second)
            if (merged.rows.isEmpty()) return@withHistory merged
            val detail = summary?.takeIf { it.id == id } ?: old?.first ?: ChatSummary(
                id, "", merged.rows.firstOrNull { !it.hidden && it.role == "user" }?.text.orEmpty().take(100),
                "", null, merged.rows.first().timestamp, merged.rows.last().timestamp, merged.rows.size,
                pinned = false, archived = false, active = false,
            )
            val header = detail.copy(title = detail.title.take(1024), preview = detail.preview.take(1024), active = false)
            if (holds(owner) && currentHistory(owner, id, page) && wanted() &&
                (old == null || old.first != header || old.second != merged.copy(receiptRows = emptyList(), requestScope = null))) {
                cache.save(profile.id, key, header, merged)
            }
            merged
        }
    }

    /** Stops this session from writing to the phone's cache: its server is leaving. */
    fun retireLocalData() {
        keepsLocalData = false
    }

    /** The server stayed on the phone; this session may keep its answers again. */
    fun resumeLocalData(owner: WorkOwner) {
        publish(owner) { keepsLocalData = true }
    }

    // An acknowledged DELETE still owns the old snapshot even after a same-account login.
    internal suspend fun forgetHistory(owner: WorkOwner, scope: String) = authority.withHistory {
        val key = scope.substringAfter(':')
        val version = scope.substringBefore(':').toLong()
        if (owner.profileId == profile.id && authority.invalidateHistory(profile.id, key, deleting = version)) {
            pendingPositions.remove(key)
            cache?.dropHistory(profile.id, key)
        }
    }

    /** Drops what the phone keeps of a deleted chat. */
    suspend fun forgetChat(id: String, owner: WorkOwner = owner(), clearSaved: Boolean = true, wanted: () -> Boolean = { true }) {
        if (owner.profileId != profile.id) return
        authority.withOwner(owner) {
            var failure: Exception? = null
            suspend fun obligation(block: suspend () -> Unit) {
                try { block() }
                catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (error: Exception) { val first = failure; if (first == null) failure = error else if (first !== error) first.addSuppressed(error) }
            }
            if (clearSaved) obligation { if (wanted()) forgetHistory(owner, historyScope(owner, id)) }
            obligation { cache?.drop(profile.id, cacheKey("api/sessions/$id", emptyMap()), wanted) }
            obligation { cache?.forget(profile.id, "api/sessions/$id/", wanted) }
            obligation { if (wanted()) observations.clearAdmitted(profile.id, observationServer, id) }
            failure?.let { throw it }
        }
    }

    suspend fun authInfo(expected: WorkOwner? = null): AuthInfo {
        val request = Request.Builder().url(http.endpoint("api/status").build()).build()
        val status = client.newCall(request).await(bufferBody = true) { enqueue ->
            if (expected == null) { enqueue(); true } else publish(expected) { enqueue(); true } == true
        }.consume { response ->
            if (!response.isSuccessful) throw errorOf(response)
            HermesJson.parseToJsonElement(response.body.string()).jsonObject
        }
        return AuthInfo(
            required = status.bool("auth_required") ?: false,
            nativePkce = (status["auth_flows"] as? JsonArray)?.any { it.str() == "native_pkce" } ?: false,
            providers = (status["auth_providers"] as? JsonArray)?.mapNotNull { it.str() }.orEmpty(),
            version = status["version"].str(),
        )
    }

    /**
     * Runs the native sign-in: [openBrowser] shows the dashboard's authorize page in a Custom Tab,
     * the dashboard sends the browser back to the loopback address with a one-time code, and the
     * code is traded for tokens within its two minutes.
     */
    suspend fun signIn(
        provider: String?,
        returnUrl: String,
        page: CallbackPageText,
        expected: WorkOwner = owner(),
        openBrowser: (String) -> Unit,
    ): NativeResult {
        beforeNativeBootstrap?.invoke()
        authority.bootstrap(store)
        // A session of a removed profile has no authority to renew. It must not even open the
        // browser: a profile that is not on the phone cannot authorize anything again.
        if (!holds(expected)) return NativeResult.Rejected
        // The intent of this attempt, captured before the browser opens; a competing auth or a
        // retirement that wins while the browser is open makes this attempt stale.
        val pkce = PkceRequest()
        LoopbackReceiver().use { receiver ->
            if (publish(expected) { openBrowser(authorizeUrl(http.base, pkce, receiver.redirectUri, provider).toString()); true } != true) return NativeResult.Rejected
            when (val result = receiver.await(returnUrl, page)) {
                is CallbackResult.Error -> throw IOException(result.description ?: result.error)
                is CallbackResult.Code -> {
                    if (result.state != pkce.state) throw IOException(strings.get(R.string.error_sign_in_state))
                    val body = JsonObject(mapOf("code" to JsonPrimitive(result.code), "code_verifier" to JsonPrimitive(pkce.verifier)))
                    val request = Request.Builder().url(http.endpoint("auth/native/token").build()).post(body.toBody()).build()
                    val tokens = client.awaitTokenExchange(request) { enqueue -> publish(expected) { enqueue(); true } == true }.consume { response ->
                        if (!response.isSuccessful) throw errorOf(response)
                        parseTokens(response.body.string())
                    }
                    return when (val committed = authority.commitNative(store, profile.id, expected.generation, tokens)) {
                        is NativeResult.Applied -> {
                            afterNativeCommit?.invoke(committed.owner)
                            resumeLocalData(committed.owner)
                            committed
                        }
                        is NativeResult.Failed -> throw committed.error
                        NativeResult.Rejected -> committed
                    }
                }
            }
        }
        error("The sign-in returned without a callback")
    }

    /**
     * Signs out and drops what the phone keeps of this server. [profileId] is the server the user
     * confirmed; a session that now belongs to another server does nothing. The authority clears
     * and retires under its gate; only an applied retirement may clean local data, and only while
     * its exact generation still stands, so a later authorization is not erased by this cleanup.
     */
    suspend fun signOut(profileId: String, expected: WorkOwner = owner(), clearDrafts: () -> Unit = {}, clearReads: suspend () -> Unit = {}): NativeResult {
        if (profileId != profile.id || expected.profileId != profileId) return NativeResult.Rejected
        return store.signOutLocal(expected, cache, clearDrafts, clearReads, ::retireLocalData)
    }

    /** True when the server answers an authenticated call; a 401 means the sign-in is needed. */
    suspend fun probe(): Boolean = probe(owner())

    suspend fun probe(owner: WorkOwner): Boolean = try {
        http.getJson(owner, "api/system/stats")
        true
    } catch (e: HermesException) {
        if (e.status == 401) false else throw e
    }
}

internal fun ProfileLifetime.historyPrefix(owner: WorkOwner, address: String): String {
    val account = credentials(owner.profileId, owner.generation)
    return "history:${historyId(owner.profileId)}:" + kotlinx.serialization.json.buildJsonArray {
        add(JsonPrimitive(account != null))
        add(JsonPrimitive(address))
        add(JsonPrimitive(account?.provider))
        add(JsonPrimitive(account?.userId))
    } + ":"
}

/** Pending profiles have no network session but still own credentials and local data. */
internal suspend fun ServerStore.signOutLocal(
    expected: WorkOwner, cache: ResponseCache?, clearDrafts: () -> Unit, clearReads: suspend () -> Unit,
    retireLocalData: () -> Unit = {},
): NativeResult {
    val profileId = expected.profileId
    val historyId = authority.historyId(profileId)
    val result = authority.retireAndClear(this, profileId, expected)
    if (result !is NativeResult.Applied) return result
    var failure: Exception? = result.cleanupError
    suspend fun obligation(block: suspend () -> Unit) {
        try { block() }
        catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (error: Exception) {
            val first = failure
            if (first == null) failure = error else if (first !== error) first.addSuppressed(error)
        }
    }
    val cleaned = authority.withRetirement(profileId, result.owner.generation) {
        retireLocalData()
        obligation { authority.withHistory { cache?.forget(profileId) } }
        obligation { observations.clearAdmitted(profileId) }
        obligation(clearReads)
        obligation { clearDrafts() }
        true
    }
    if (cleaned == null) obligation {
        authority.withHistory { cache?.forgetRetiredHistory(profileId, historyId) }
    }
    return result.copy(cleanupError = failure, cleanupSuperseded = cleaned == null)
}
