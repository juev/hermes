package org.evsyukov.hermes.chat

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.evsyukov.hermes.AppStrings
import org.evsyukov.hermes.data.auth.TokenCipher
import org.evsyukov.hermes.data.cache.CacheDatabase
import org.evsyukov.hermes.data.cache.ReadingPosition
import org.evsyukov.hermes.data.cache.ResponseCache
import org.evsyukov.hermes.data.remote.GatewayChannel
import org.evsyukov.hermes.data.remote.GatewayEvent
import org.evsyukov.hermes.data.remote.ServerRequest
import org.evsyukov.hermes.data.remote.SocketState
import org.evsyukov.hermes.data.remote.cacheKey
import org.evsyukov.hermes.data.server.ServerProfile
import org.evsyukov.hermes.data.server.ServerSession
import org.evsyukov.hermes.data.server.WorkOwner
import org.evsyukov.hermes.testing.ChatTestResources
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The stored-history routes of the dashboard over real HTTP, paged the way
 * `hermes_state_messages.get_messages` pages them: `order=latest` counts offset and limit back from
 * the newest row and answers the page oldest first.
 */
internal class PagedChat(val total: Int, private val id: String = "s1") : Dispatcher() {
    /** Row ids 1..[total], oldest first; the user writes odd rows and the agent the even ones. */
    @Volatile
    var rows: List<String> = (1..total).map(::row)

    var displayRows: List<String>? = null

    /** Every history request as it came, path and query. */
    val requests = CopyOnWriteArrayList<String>()

    /** Held for the next earlier-page request: [Gate.arrived] opens when it comes, the answer waits for [Gate.release]. */
    private val gate = AtomicReference<Gate?>()

    class Gate {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
    }

    fun holdEarlier() = Gate().also { gate.set(it) }

    /** Answers the next history request with a server error from now on, until cleared. */
    @Volatile
    var failure: Int? = null

    /** What the detail route of the chat answers; null serves a plain summary. */
    @Volatile
    var summary: String? = null
    @Volatile var detailGate: Gate? = null

    fun row(rowId: Int): String {
        val text = when {
            rowId == total && rowId % 2 == 0 -> "the late answer"
            rowId % 2 == 1 -> "m$rowId"
            else -> "a$rowId"
        }
        val role = if (rowId % 2 == 1) "user" else "assistant"
        return """{"id": $rowId, "role": "$role", "content": "$text", "timestamp": ${rowId.toDouble()}}"""
    }

    /** The chat's rows numbered again from [from]: a history that moved while a page was asked for. */
    fun renumber(from: Int) {
        rows = rows.mapIndexed { index, _ -> row(from + index) }
    }

    override fun dispatch(request: RecordedRequest): MockResponse {
        val url = request.url
        val path = url.encodedPath
        if (path == "/api/sessions/$id/mutation-snapshot") return json("{}")
        if (path == "/api/sessions/$id") {
            detailGate?.let { it.arrived.countDown(); check(it.release.await(10, TimeUnit.SECONDS)) }
            return json(summary ?: """{"id": "$id", "title": "Long chat", "last_active": ${total.toDouble()}}""")
        }
        if (path != "/api/sessions/$id/messages") return MockResponse.Builder().code(404).build()
        requests += "$path?${url.encodedQuery}"
        if (url.queryParameter("offset") != null) gate.getAndSet(null)?.let { held ->
            held.arrived.countDown()
            held.release.await(10, TimeUnit.SECONDS)
        }
        failure?.let { code -> return MockResponse.Builder().code(code).body("""{"detail": "boom"}""").build() }
        val limit = url.queryParameter("limit")?.toInt() ?: 500
        val offset = url.queryParameter("offset")?.toInt() ?: 0
        val display = displayRows?.takeIf { url.queryParameter("include_compacted") == "true" }
        val latest = display ?: rows
        val page = if (url.queryParameter("order") == "latest") latest.reversed().drop(offset).take(limit).reversed() else latest.drop(offset).take(limit)
        val paging = if (display == null) "" else """, "pagination":{"has_more":${offset + page.size < latest.size}}"""
        return json("""{"session_id": "$id", "profile": "synthetic", "messages": [${page.joinToString(",")}]$paging}""")
    }

    private fun json(body: String) = MockResponse.Builder().addHeader("Content-Type", "application/json").body(body).build()
}

/**
 * A gateway that is connected and answers no session: a chat opened over it reads its stored history
 * over HTTP and joins nothing, so what a test sees is the transcript the HTTP route gave.
 */
internal class RestGateway : GatewayChannel {
    override val state: StateFlow<SocketState> = MutableStateFlow(SocketState.READY)
    override val events: SharedFlow<GatewayEvent> = MutableSharedFlow(extraBufferCapacity = 16)
    override val requests: SharedFlow<ServerRequest> = MutableSharedFlow(extraBufferCapacity = 16)
    override val ready: SharedFlow<String?> = MutableSharedFlow<String?>(replay = 1, extraBufferCapacity = 4).also { it.tryEmit("epoch1") }
    override val connections: StateFlow<Int> = MutableStateFlow(1)
    override val transport: StateFlow<Long> = MutableStateFlow(1L)

    var holdLookup: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    var holdResume: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    /** Every method the chat asked for, in order. */
    val methods = CopyOnWriteArrayList<String>()

    override suspend fun call(method: String, params: JsonObject, timeoutMillis: Long): JsonElement {
        methods += method
        if (method == "session.active_list") holdLookup?.await()
        if (method == "session.resume") holdResume?.await()
        if (method == "session.resume") return JsonObject(mapOf("session_id" to kotlinx.serialization.json.JsonPrimitive("live")))
        return JsonObject(emptyMap())
    }

    override suspend fun awaitReady() = Unit

    override fun respond(id: String, result: JsonElement?, error: String?) = Unit
}

/** Opening shows the newest page first and fills in missing rows without a tap. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class FastHistoryTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val db = Room.inMemoryDatabaseBuilder(context, CacheDatabase::class.java).allowMainThreadQueries().build()
    private val resources = ChatTestResources()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val strings = AppStrings(context.resources)
    private val chats = mutableListOf<ChatController>()
    private var wire: MockWebServer? = null
    private val cache = ResponseCache(db.responses(), scope, { Long.MAX_VALUE })
    private var lastSession: ServerSession? = null
    private var lastStore: org.evsyukov.hermes.data.server.ServerStore? = null

    @After
    fun tearDown() {
        try { chats.forEach { it.close() } } catch (failure: Throwable) {
            resources.finish(scope.coroutineContext.job, listOfNotNull(wire?.let { "close server" to { it.close() } }, "close database" to { db.close() }))
            throw failure
        }
        resources.finish(scope.coroutineContext.job, listOfNotNull(wire?.let { "close server" to { it.close() } }, "close database" to { db.close() }))
    }

    private fun serve(backend: Dispatcher): MockWebServer =
        MockWebServer().also { wire = it; it.dispatcher = backend; it.start() }

    private fun session(server: MockWebServer?): ServerSession {
        val url = server?.url("/")?.toString() ?: "http://127.0.0.1:9"
        val profile = ServerProfile(PROFILE, PROFILE, url)
        val store = resources.store(context, PlainCipher, scope, profile)
        lastStore = store
        return ServerSession(profile, OkHttpClient(), store, strings, cache).also { lastSession = it }
    }

    /** The query an open reads the newest page with, and the cache key it is kept under. */
    private val pageKey get() = cacheKey("api/sessions/s1/messages", mapOf("limit" to 50, "order" to "latest", "inline_images" to false, "include_compacted" to true))

    private fun open(server: MockWebServer?, gateway: GatewayChannel = RestGateway(), onRead: (String, Double, WorkOwner) -> Unit = { _, _, _ -> }): ChatController =
        ChatController(session(server), gateway, scope, strings, "s1", onRead = onRead).also { chats += it }

    private suspend fun ChatController.settled() = withTimeout(10_000) {
        state.first { !it.loading && (it.items.isNotEmpty() || it.error != null) }
    }

    private suspend fun awaitRequests(server: MockWebServer, count: Int, backend: PagedChat) = withTimeout(10_000) {
        while (backend.requests.size < count) kotlinx.coroutines.delay(5)
    }

    @Test
    fun `a long chat is filled automatically and remains complete offline without the response cache`() = runBlocking<Unit> {
        val backend = PagedChat(total = 120)
        val server = serve(backend)
        val chat = open(server)
        chat.settled()
        kotlinx.coroutines.withTimeoutOrNull(10_000) { chat.state.first { !it.hasEarlier && it.items.size == 120 } }
        val keys = (1..120).map { if (it % 2 == 1) "u$it" else "a$it" }
        assertThat(chat.state.value.items.map { it.key }).containsExactlyElementsIn(keys).inOrder()

        backend.failure = 503
        chats.remove(chat)
        chat.close()
        cache.clear()
        val reopened = open(server)
        val offline = withTimeout(10_000) { reopened.state.first { !it.loading && it.error != null } }
        assertThat(offline.items.map { it.key }).containsExactlyElementsIn(keys).inOrder()
    }

    @Test
    fun `a saved pre UID thread recovers the display order and images after two compressions even offline`() = runBlocking<Unit> {
        val backend = PagedChat(60)
        val server = serve(backend)
        val session = session(server)
        val owner = session.owner()
        val api = session.chatFor(owner)
        fun prompt(id: Int) = """{"id":$id,"role":"user","content":"photo\n@image:sample.png","timestamp":1}"""
        fun reply(id: Int) = """{"id":$id,"role":"assistant","content":"done","timestamp":$id}"""
        val summary = """{"id":63,"role":"assistant","display_kind":"hidden","_compressed_summary":true,"content":"summary"}"""
        backend.rows = listOf(prompt(1)) + (2..59).map(backend::row) + listOf(reply(60), prompt(61), reply(62), summary, prompt(64), reply(65))
        val ticket = session.observations.capture(PROFILE, session.observationServer, "s1")
        session.retainHistory(owner, ticket, "s1", api.history("s1"))
        fun String.identified(uid: Int, compacted: Int) = dropLast(1) + ""","message_uid":"msg-$uid","compacted":$compacted}"""
        backend.rows = listOf(prompt(64).identified(1, 0), summary.identified(63, 0), reply(65).identified(60, 0))
        backend.displayRows = backend.rows.take(1) + (2..59).map { backend.row(it).identified(it, 1) } + backend.rows.drop(1)
        val chat = open(server)
        chat.settled()
        val state = withTimeout(10_000) { chat.state.first { !it.loading && !it.earlierLoading } }
        val expected = listOf("u64") + (2..59).map { if (it % 2 == 1) "u$it" else "a$it" } + "a65"
        assertThat(state.items.map { it.key }).containsExactlyElementsIn(expected).inOrder()
        assertThat((state.items.first() as ChatItem.User).attachments.single().path).isEqualTo("sample.png")
        val saved = checkNotNull(session.savedHistory(owner, "s1")).second
        assertThat(saved.rows.map { it.rowId }).containsExactlyElementsIn(listOf(64L) + (2L..59L) + listOf(63L, 65L)).inOrder()
        assertThat(saved.receiptRows).isEmpty()
        chats.remove(chat)
        chat.close()
        backend.failure = 503
        cache.clear()
        val offline = open(server).settled()
        assertThat(offline.items).isEqualTo(state.items)
    }

    @Test
    fun `public progress outside the latest page is restored from the server and retained offline`() = runBlocking<Unit> {
        val backend = PagedChat(60)
        val server = serve(backend)
        val session = session(server)
        val owner = session.owner()
        val ticket = session.observations.capture(PROFILE, session.observationServer, "s1")
        backend.rows = backend.rows.toMutableList().apply {
            this[1] = """{"id":2,"role":"assistant","content":"","timestamp":2}"""
        }
        session.retainHistory(owner, ticket, "s1", session.chatFor(owner).history("s1"))
        backend.displayRows = backend.rows.mapIndexed { index, row ->
            val body = when (index) {
                1 -> """{"id":2,"role":"assistant","content":"","display_commentary":["start","working"],"reasoning":"raw","display_reasoning":"","timestamp":2}"""
                3 -> """{"id":4,"role":"assistant","content":"answer","display_commentary":["checking"],"timestamp":4}"""
                5 -> """{"id":6,"timestamp":6,"role":"assistant","content":"","display_kind":"hidden","display_commentary":["hidden"]}"""
                7 -> """{"id":8,"timestamp":8,"role":"assistant","content":"ok","display_commentary":[],"codex_message_items":[{"text":"private"}]}"""
                else -> row
            }
            body.dropLast(1) + ""","message_uid":"m-$index","compacted":0}"""
        }
        backend.rows = checkNotNull(backend.displayRows)
        val chat = open(server)
        chat.settled()
        val state = withTimeout(10_000) { chat.state.first { !it.loading && !it.earlierLoading } }
        val answers = state.items.filterIsInstance<ChatItem.Assistant>()
        val parts = answers.take(3).flatMap { it.parts }
        assertThat(parts.filterIsInstance<Part.Text>().map { it.text }).containsExactly("start", "working", "checking", "answer", "ok").inOrder()
        assertThat(parts.filterIsInstance<Part.Reasoning>()).isEmpty()
        assertThat(answers.take(3).map { it.text }).containsExactly("", "answer", "ok").inOrder()
        assertThat(session.chatFor(owner).lastReply("s1", 1.0) { it.takeIf { row -> row.rowId == 2L } }).isNull()
        chats.remove(chat)
        chat.close()
        backend.failure = 503
        cache.clear()
        assertThat(open(server).settled().items).isEqualTo(state.items)
    }

    @Test
    fun `a late complete snapshot cannot certify a disconnected newer tail`() = runBlocking<Unit> {
        val backend = PagedChat(250)
        val session = session(serve(backend))
        val owner = session.owner()
        val ticket = session.observations.capture(PROFILE, session.observationServer, "s1")
        val api = session.chatFor(owner)
        val all = api.history("s1")
        val tail = api.recentHistory("s1")
        session.retainHistory(owner, ticket, "s1", tail)
        val late = session.retainHistory(owner, ticket, "s1", all.copy(rows = all.rows.take(120)))
        assertThat(late.hasEarlier).isTrue()
        assertThat(tail.including(late).hasEarlier).isTrue()
        val chat = open(wire)
        chat.settled() // The initial empty state also has loading and hasEarlier both false.
        val filled = withTimeout(10_000) { chat.state.first { !it.loading && !it.hasEarlier } }
        assertThat(filled.items).hasSize(250)
    }

    @Test
    fun `a held live lookup does not delay local history or automatic backfill`() = runBlocking<Unit> {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val gateway = RestGateway().apply { holdLookup = gate }
        val chat = open(serve(PagedChat(120)), gateway)
        try {
            withTimeout(10_000) {
                chat.state.first { it.items.isNotEmpty() }
                while ("session.active_list" !in gateway.methods) kotlinx.coroutines.delay(5)
            }
            kotlinx.coroutines.withTimeoutOrNull(3000) { chat.state.first { it.items.size == 120 } }
            assertThat(chat.state.value.items).hasSize(120)
            val session = checkNotNull(lastSession)
            assertThat(session.savedHistory(session.owner(), "s1")?.second?.rows).hasSize(120)
        } finally { gate.complete(Unit) }
    }

    @Test
    fun `deletion retires the reading anchor even if undo finished while DELETE was in flight`() = runBlocking<Unit> {
        val session = session(serve(PagedChat(4)))
        val owner = session.owner()
        val before = session.ReadingPlace(owner, "s1")
        val position = ReadingPosition("u1", 37)
        before.save(position)
        val ticket = session.observations.capture(PROFILE, session.observationServer, "s1")
        session.retainHistory(owner, ticket, "s1", session.chatFor(owner).recentHistory("s1"))
        session.undoHistory(owner, "s1", 3L, null, emptyList(), before.scope) {}
        val after = session.ReadingPlace(owner, "s1")
        assertThat(before.current()).isFalse()
        assertThat(after.read()).isEqualTo(position)
        assertThat(session.savedHistory(owner, "s1")?.second?.rows).hasSize(2)

        session.forgetHistory(owner, before.scope)
        after.save(position)
        val reopened = session.ReadingPlace(owner, "s1")
        assertThat(reopened.read()).isNull()
        assertThat(session.savedHistory(owner, "s1")).isNull()
        reopened.save(position)
        session.forgetHistory(owner, before.scope)
        assertThat(reopened.read()).isEqualTo(position)
    }

    @Test
    fun `a failed reading anchor write is retried on reopen instead of restoring stale data`() = runBlocking<Unit> {
        val session = session(null)
        val owner = session.owner()
        val place = session.ReadingPlace(owner, "s1")
        val latest = ReadingPosition("u21", 37)
        place.save(ReadingPosition("u3", 5))
        val sql = db.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER fail_write BEFORE INSERT ON parts BEGIN SELECT RAISE(ABORT, 'test failure'); END")
        try {
            assertThat(runCatching { place.save(latest) }.exceptionOrNull()).isNotNull()
        } finally { sql.execSQL("DROP TRIGGER fail_write") }
        assertThat(session.ReadingPlace(owner, "s1").read()).isEqualTo(latest)
        assertThat(cache.position(PROFILE, place.scope.substringAfter(':'))).isEqualTo(latest)
    }

    @Test
    fun `a successful edit retires only the undone turn on disk`() = runBlocking<Unit> {
        val gateway = RestGateway()
        val chat = open(serve(PagedChat(4)), gateway)
        chat.settled()
        chat.editLast("revision")
        withTimeout(10_000) { while ("prompt.submit" !in gateway.methods) kotlinx.coroutines.delay(5) }
        val session = checkNotNull(lastSession)
        val saved = session.savedHistory(session.owner(), "s1")
        assertThat(saved?.second?.rows?.map { it.rowId }).containsExactly(1L, 2L).inOrder()
    }

    @Test
    fun `authorization loss cannot rebind a pending history to anonymous storage`() = runBlocking<Unit> {
        val server = serve(PagedChat(4))
        val session = session(server)
        val store = checkNotNull(lastStore)
        store.setTokens(PROFILE, org.evsyukov.hermes.data.auth.Tokens("synthetic", userId = "first"))
        val owner = session.owner()
        val ticket = session.observations.capture(PROFILE, session.observationServer, "s1")
        val page = session.chatFor(owner).recentHistory("s1")
        store.authority.commitRefresh(store, PROFILE, owner.generation, null)
        session.retainHistory(owner, ticket, "s1", page)
        assertThat(session.savedChats(owner)).isEmpty()
    }

    @Test
    fun `a replacement endpoint cannot display the old cached transcript`() = runBlocking<Unit> {
        val session = session(serve(PagedChat(4)))
        val producers = cache.producers
        session.chatFor(session.owner()).recentHistory("s1")
        producers.toList().forEach { it.join() }
        assertThat(cache.read(PROFILE, pageKey)).isNotNull()
        val other = session(null)
        checkNotNull(lastStore).save(other.profile)
        val failed = open(null).settled()
        assertThat(failed.error).isNotNull()
        assertThat(failed.items).isEmpty()
    }

    @Test
    fun `sign out removes history before a new login can supersede cleanup`() = runBlocking<Unit> {
        val server = serve(PagedChat(3))
        val session = session(server)
        val store = checkNotNull(lastStore)
        val tokens = org.evsyukov.hermes.data.auth.Tokens("synthetic", userId = "same")
        store.setTokens(PROFILE, tokens)
        val owner = session.owner()
        val ticket = session.observations.capture(PROFILE, session.observationServer, "s1")
        session.retainHistory(owner, ticket, "s1", session.chatFor(owner).recentHistory("s1"))
        assertThat(session.savedChats(owner)).hasSize(1)
        val oldKey = session.historyPrefix(owner) + "s1"
        assertThat(db.responses().parts(PROFILE, oldKey)).isNotEmpty()
        store.authority.beforeCleanupAdmission = { _, _ -> store.setTokens(PROFILE, tokens) }
        try {
            session.signOut(PROFILE, owner)
            val fresh = session(server)
            assertThat(fresh.savedChats(fresh.owner())).isEmpty()
            assertThat(db.responses().parts(PROFILE, oldKey)).isEmpty()
        } finally { store.authority.beforeCleanupAdmission = null }
    }

    @Test
    fun `a hidden transcript cannot reappear after credentials are revoked`() = runBlocking<Unit> {
        val server = serve(PagedChat(4))
        val session = session(server)
        val store = checkNotNull(lastStore)
        store.setTokens(PROFILE, org.evsyukov.hermes.data.auth.Tokens("synthetic", userId = "first"))
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val chat = open(server, RestGateway().apply { holdLookup = gate })
        try {
            withTimeout(10_000) { chat.state.first { it.items.size == 4 } }
            chat.setVisible(false)
            store.authority.commitRefresh(store, PROFILE, session.owner().generation, null)
        } finally { gate.complete(Unit) }
        withTimeout(10_000) { chat.loadCompletion!!.await() }
        assertThat(chat.working.items).isEmpty()
        chat.setVisible(true)
        assertThat(chat.state.value.items).isEmpty()
        assertThat(chat.state.value.title).isEmpty()
    }

    @Test
    fun `a renewed owner cannot bind a resume after its credentials were revoked`() = runBlocking<Unit> {
        val backend = PagedChat(4)
        val gateway = RestGateway()
        val chat = open(serve(backend), gateway)
        chat.settled()
        val session = checkNotNull(lastSession)
        val store = checkNotNull(lastStore)
        val old = session.owner()
        store.setTokens(PROFILE, org.evsyukov.hermes.data.auth.Tokens("synthetic", userId = "second"))
        assertThat(session.owner()).isNotEqualTo(old)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        gateway.holdResume = gate
        backend.summary = """{"id":"s1","is_active":true}"""
        val bound = kotlinx.coroutines.CompletableDeferred<Unit>()
        chat.afterLiveBound = { bound.complete(Unit) }
        chat.reload()
        try {
            withTimeout(10_000) { while ("session.resume" !in gateway.methods) kotlinx.coroutines.delay(5) }
            store.authority.commitRefresh(store, PROFILE, session.owner().generation, null)
        } finally { gate.complete(Unit) }
        withTimeout(10_000) { chat.loadCompletion!!.await() }
        assertThat(bound.isCompleted).isFalse()
        assertThat(chat.state.value.items).isEmpty()
    }

    @Test
    fun `undo of an unsaved identical prompt preserves the previous saved turn`() = runBlocking<Unit> {
        val backend = PagedChat(2)
        val gateway = RestGateway()
        val chat = open(serve(backend), gateway)
        chat.settled()
        val session = checkNotNull(lastSession)
        val owner = session.owner()
        val ticket = session.observations.capture(PROFILE, session.observationServer, "s1")
        suspend fun sendAndAwait(count: Int) {
            chat.send("m3", emptyList())
            withTimeout(10_000) { while (gateway.methods.count { it == "prompt.submit" } < count) kotlinx.coroutines.delay(5) }
        }
        sendAndAwait(1)
        backend.rows += listOf(backend.row(3), backend.row(4))
        session.retainHistory(owner, ticket, "s1", session.chatFor(owner).recentHistory("s1"))
        val saved = checkNotNull(session.savedHistory(owner, "s1")).second.rows
        assertThat(saved).hasSize(4)
        sendAndAwait(2)
        chat.editLast("edited second prompt")
        withTimeout(10_000) { while (gateway.methods.count { it == "prompt.submit" } < 3) kotlinx.coroutines.delay(5) }
        assertThat(session.savedHistory(owner, "s1")?.second?.rows).isEqualTo(saved)
    }

    @Test
    fun `a late detail updates offline metadata without delaying backfill`() = runBlocking<Unit> {
        val gate = PagedChat.Gate()
        val backend = PagedChat(120).apply { detailGate = gate }
        val chat = open(serve(backend))
        try {
            assertThat(gate.arrived.await(5, TimeUnit.SECONDS)).isTrue()
            withTimeout(5_000) { chat.state.first { it.items.size == 120 } }
        } finally { gate.release.countDown() }
        withTimeout(10_000) { chat.loadCompletion!!.await() }
        val session = checkNotNull(lastSession)
        val saved = checkNotNull(session.savedHistory(session.owner(), "s1"))
        assertThat(saved.second.rows).hasSize(120)
        assertThat(saved.first.title).isEqualTo("Long chat")
    }

    @Test
    fun `a revoked account cannot bind a delayed live response`() = runBlocking<Unit> {
        val server = serve(PagedChat(4).apply { summary = """{"id":"s1","is_active":true}""" })
        val session = session(server)
        val store = checkNotNull(lastStore)
        store.setTokens(PROFILE, org.evsyukov.hermes.data.auth.Tokens("synthetic", userId = "first"))
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val gateway = RestGateway().apply { holdResume = gate }
        val chat = open(server, gateway)
        val bound = kotlinx.coroutines.CompletableDeferred<Unit>()
        chat.afterLiveBound = { bound.complete(Unit) }
        try {
            withTimeout(10_000) {
                chat.state.first { it.items.size == 4 }
                while ("session.resume" !in gateway.methods) kotlinx.coroutines.delay(5)
            }
            store.authority.commitRefresh(store, PROFILE, session.owner().generation, null)
        } finally { gate.complete(Unit) }
        withTimeout(10_000) { chat.loadCompletion!!.await() }
        assertThat(bound.isCompleted).isFalse()
        assertThat(chat.state.value.items).isEmpty()
    }

    @Test
    fun `undo ignores a rejected prompt before the saved local turn`() = runBlocking<Unit> {
        val backend = PagedChat(2)
        val gateway = RestGateway()
        val chat = open(serve(backend), object : GatewayChannel by gateway {
            override suspend fun callOn(owner: WorkOwner, transport: Long, method: String, params: JsonObject, timeoutMillis: Long): JsonElement {
                if (method == "prompt.submit" && params["text"] == kotlinx.serialization.json.JsonPrimitive("rejected")) {
                    throw org.evsyukov.hermes.data.remote.RpcException(400, "refused", null)
                }
                return gateway.callOn(owner, transport, method, params, timeoutMillis)
            }
        })
        chat.settled()
        chat.send("rejected", emptyList())
        withTimeout(10_000) { chat.state.first { (it.items.lastOrNull() as? ChatItem.User)?.delivery == Delivery.FAILED } }
        chat.send("m3", emptyList())
        withTimeout(10_000) { chat.state.first { state ->
            val last = state.items.lastOrNull() as? ChatItem.User
            last?.sent == "m3" && last.delivery == Delivery.SENT
        } }
        val session = checkNotNull(lastSession)
        val owner = session.owner()
        val ticket = session.observations.capture(PROFILE, session.observationServer, "s1")
        backend.rows += listOf(backend.row(3), backend.row(4))
        session.retainHistory(owner, ticket, "s1", session.chatFor(owner).recentHistory("s1"))
        assertThat(session.savedHistory(owner, "s1")?.second?.rows).hasSize(4)
        chat.editLast("edited")
        withTimeout(10_000) { while (gateway.methods.count { it == "prompt.submit" } < 2) kotlinx.coroutines.delay(5) }
        assertThat(gateway.methods).contains("session.undo")
        assertThat(session.savedHistory(owner, "s1")?.second?.rows?.map { it.rowId }).containsExactly(1L, 2L).inOrder()
    }

    @Test
    fun `undo removes a locally submitted turn after it reached disk`() = runBlocking<Unit> {
        val backend = PagedChat(2)
        val gateway = RestGateway()
        val chat = open(serve(backend), gateway)
        chat.settled()
        chat.send("m3", emptyList())
        withTimeout(10_000) { while ("prompt.submit" !in gateway.methods) kotlinx.coroutines.delay(5) }
        val session = checkNotNull(lastSession)
        val owner = session.owner()
        val ticket = session.observations.capture(PROFILE, session.observationServer, "s1")
        backend.rows += listOf(backend.row(3), backend.row(4))
        session.retainHistory(owner, ticket, "s1", session.chatFor(owner).recentHistory("s1"))
        assertThat(session.savedHistory(owner, "s1")?.second?.rows).hasSize(4)
        chat.editLast("edited")
        withTimeout(10_000) { while (gateway.methods.count { it == "prompt.submit" } < 2) kotlinx.coroutines.delay(5) }
        assertThat(session.savedHistory(owner, "s1")?.second?.rows?.map { it.rowId }).containsExactly(1L, 2L).inOrder()
    }

    @Test
    fun `a second edit retires the newly stored turn not its predecessor`() = runBlocking<Unit> {
        val backend = PagedChat(4)
        val gateway = RestGateway()
        val chat = open(serve(backend), gateway)
        chat.settled()
        chat.editLast("m5")
        withTimeout(10_000) { while ("prompt.submit" !in gateway.methods) kotlinx.coroutines.delay(5) }
        val session = checkNotNull(lastSession)
        val owner = session.owner()
        val ticket = session.observations.capture(PROFILE, session.observationServer, "s1")
        backend.rows = listOf(1, 2, 5, 6).map(backend::row)
        session.retainHistory(owner, ticket, "s1", session.chatFor(owner).recentHistory("s1"))
        assertThat(session.savedHistory(owner, "s1")?.second?.rows).hasSize(4)
        chat.editLast("m7")
        withTimeout(10_000) { while (gateway.methods.count { it == "prompt.submit" } < 2) kotlinx.coroutines.delay(5) }
        assertThat(session.savedHistory(owner, "s1")?.second?.rows?.map { it.rowId }).containsExactly(1L, 2L).inOrder()
    }

    @Test
    fun `lost credentials remove the already visible stored page`() = runBlocking<Unit> {
        val server = serve(PagedChat(4))
        val session = session(server)
        val store = checkNotNull(lastStore)
        store.setTokens(PROFILE, org.evsyukov.hermes.data.auth.Tokens("synthetic", userId = "first"))
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val chat = open(server, RestGateway().apply { holdLookup = gate })
        try {
            withTimeout(10_000) { chat.state.first { it.items.size == 4 } }
            store.authority.commitRefresh(store, PROFILE, session.owner().generation, null)
        } finally { gate.complete(Unit) }
        withTimeout(10_000) { chat.loadCompletion!!.await() }
        assertThat(chat.state.value.items).isEmpty()
        assertThat(chat.state.value.storedHistory).isNull()
        assertThat(chat.state.value.title).isEmpty()
    }

    @Test
    fun `incomplete offline history is marked before live lookup finishes`() = runBlocking<Unit> {
        val backend = PagedChat(120)
        val server = serve(backend)
        val session = session(server)
        val owner = session.owner()
        val ticket = session.observations.capture(PROFILE, session.observationServer, "s1")
        session.retainHistory(owner, ticket, "s1", session.chatFor(owner).recentHistory("s1"))
        backend.failure = 503
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val chat = open(server, RestGateway().apply { holdLookup = gate })
        try {
            awaitRequests(server, 2, backend)
            withTimeout(10_000) { chat.state.first { it.hasEarlier && it.items.size == 50 } }
            kotlinx.coroutines.withTimeoutOrNull(3000) { chat.state.first { it.earlierError != null } }
            assertThat(chat.state.value.earlierError).isNotNull()
        } finally { gate.complete(Unit) }
    }

    @Test
    fun `disk history survives a restart and eviction but not sign out`() = runBlocking<Unit> {
        val backend = PagedChat(total = 3)
        val server = serve(backend)
        val first = session(server)
        val profile = first.profile
        val store = checkNotNull(lastStore)
        val owner = first.owner()
        val ticket = first.observations.capture(PROFILE, first.observationServer, "s1")
        val page = first.chatFor(owner).recentHistory("s1")
        val name = "saved-history-test.db"
        fun database() = Room.databaseBuilder(context, CacheDatabase::class.java, name).build()
        fun onDisk(db: CacheDatabase, target: ServerProfile = profile) =
            ServerSession(target, first.client, store, strings, ResponseCache(db.responses(), scope, { 0L }))
        try {
            val initial = database()
            try {
                onDisk(initial).retainHistory(owner, ticket, "s1", page)
                val responses = ResponseCache(initial.responses(), scope, { 0L })
                responses.write(PROFILE, "discard", "temporary")
                assertThat(responses.read(PROFILE, "discard")).isNull()
                responses.clear()
            } finally { initial.close() }
            val reopened = database()
            try {
                val session = onDisk(reopened)
                assertThat(session.savedHistory(owner, "s1")?.second?.rows).isEqualTo(page.rows)
                val other = onDisk(reopened, profile.copy(baseUrl = "https://other.example.org"))
                assertThat(other.savedChats(owner)).isEmpty()
                assertThat(other.savedHistory(owner, "s1")).isNull()
                assertThat(session.signOut(PROFILE, owner)).isInstanceOf(org.evsyukov.hermes.data.server.NativeResult.Applied::class.java)
                assertThat(onDisk(reopened).savedChats(session.owner())).isEmpty()
            } finally { reopened.close() }
        } finally { context.deleteDatabase(name) }
    }

    @Test
    fun `overlap a gap and a short refresh never remove saved rows or invent receipts`() = runBlocking<Unit> {
        val backend = PagedChat(total = 60)
        val server = serve(backend)
        val chat = open(server)
        withTimeout(10_000) { chat.state.first { !it.hasEarlier && it.items.size == 60 } }
        backend.rows = (1..135).map(backend::row)
        chat.reload()
        val full = withTimeout(10_000) { chat.state.first { !it.hasEarlier && it.items.size == 135 } }
        assertThat(full.items.map { it.key }.distinct()).hasSize(135)
        assertThat(backend.requests).hasSize(4)
        backend.rows = backend.rows.takeLast(3)
        chat.refreshHistory()
        val refreshed = withTimeout(10_000) { chat.state.first { it.historyRefresh > 0 } }
        assertThat(refreshed.items).isEqualTo(full.items)
        val session = checkNotNull(lastSession)
        val owner = session.owner()
        val saved = checkNotNull(session.savedHistory(owner, "s1")).second
        assertThat(saved.rows.map { it.rowId }).containsExactlyElementsIn(1L..135L).inOrder()
        assertThat(saved.receiptRows).isEmpty()
        val ticket = session.observations.capture(PROFILE, session.observationServer, "s1")
        session.forgetChat("s1", owner)
        session.retainHistory(owner, ticket, "s1", saved)
        assertThat(session.savedHistory(owner, "s1")).isNull()
        assertThat(session.savedChats(owner)).isEmpty()
    }

    @Test
    fun `an open starts with one bounded newest page and shows a reply after raw row 500`() = runBlocking<Unit> {
        val backend = PagedChat(total = 520)
        val held = backend.holdEarlier()
        val server = serve(backend)
        val chat = open(server)

        val state = chat.settled()

        assertThat(state.items.filterIsInstance<ChatItem.Assistant>().last().text).isEqualTo("the late answer")
        assertThat(state.items.first().key).isEqualTo("u471")
        assertThat(state.hasEarlier).isTrue()
        assertThat(backend.requests.first()).contains("limit=50")
        assertThat(backend.requests.first()).contains("order=latest")
        assertThat(backend.requests.first()).doesNotContain("offset=")
        held.release.countDown()
        withTimeout(10_000) { chat.state.first { !it.hasEarlier && it.items.size == 520 } }
    }

    @Test
    fun `a reload and a close ask only for the newest page after automatic backfill`() = runBlocking<Unit> {
        val backend = PagedChat(total = 120)
        val server = serve(backend)
        val chat = open(server)
        val state = withTimeout(10_000) { chat.state.first { !it.hasEarlier && it.items.size == 120 } }
        assertThat(state.earlierError).isNull()
        assertThat(backend.requests).hasSize(3)
        assertThat(backend.requests[1]).contains("limit=51")
        assertThat(backend.requests[1]).contains("offset=49")
        assertThat(backend.requests[2]).contains("offset=99")

        backend.rows += listOf(backend.row(121), backend.row(122))
        chat.reload()
        val refreshed = withTimeout(10_000) { chat.state.first { !it.loading && it.items.size == 122 } }
        assertThat(refreshed.items.map { it.key }.distinct()).hasSize(122)
        assertThat(refreshed.hasEarlier).isFalse()
        chats.remove(chat)
        chat.close()
        awaitRequests(server, 5, backend)
        assertThat(backend.requests).hasSize(5)
        backend.requests.takeLast(2).forEach { request ->
            assertThat(request).contains("order=latest")
            assertThat(request).contains("limit=50")
            assertThat(request).doesNotContain("offset=")
        }
    }

    @Test
    fun `an assistant turn spanning two pages is drawn once with its work`() = runBlocking<Unit> {
        val backend = PagedChat(total = 120).apply {
            rows = rows.toMutableList().apply {
                this[69] = """{"id":70,"role":"assistant","reasoning":"joined reasoning","timestamp":70}"""
                this[70] = """{"id":71,"role":"assistant","content":"joined answer","timestamp":71}"""
            }
        }
        val held = backend.holdEarlier()
        val chat = open(serve(backend))
        assertThat(chat.settled().storedHistory?.map { it.key }).contains("a71")
        held.release.countDown()
        val state = withTimeout(10_000) { chat.state.first { it.storedHistory?.any { item -> item.key == "a70" } == true } }
        val assistant = state.items.filterIsInstance<ChatItem.Assistant>().single { it.key == "a70" }
        assertThat(assistant.parts).containsExactly(Part.Reasoning("joined reasoning"), Part.Text("joined answer")).inOrder()
        assertThat(state.items.map { it.key }).doesNotContain("a71")
    }

    @Test
    fun `a history that moved under an earlier page is reported and the transcript stays`() = runBlocking<Unit> {
        val backend = PagedChat(total = 120)
        val server = serve(backend)
        val held = backend.holdEarlier()
        val chat = open(server)
        val shown = chat.settled()

        backend.renumber(from = 1000)
        held.release.countDown()
        val failed = withTimeout(10_000) { chat.state.first { !it.earlierLoading && it.earlierError != null } }

        assertThat(failed.items).isEqualTo(shown.items)
        assertThat(failed.earlierError).isNotEmpty()
        assertThat(failed.hasEarlier).isTrue()
        backend.rows = (1..120).map(backend::row)
        chat.reload()
        withTimeout(10_000) { chat.state.first { !it.earlierLoading && it.earlierError == null && it.items.size == 120 } }
        assertThat(chat.state.value.items.map { it.key }.distinct()).hasSize(120)
    }

    @Test
    fun `a delayed earlier page cannot overwrite a newer load`() = runBlocking<Unit> {
        val backend = PagedChat(total = 120)
        val page = backend.holdEarlier()
        val chat = open(serve(backend))
        val jobs = chat.continuationProducers
        check(page.arrived.await(10, TimeUnit.SECONDS)) { "The earlier page was not asked for" }
        backend.rows += listOf(backend.row(121), backend.row(122))
        chat.reload()
        withTimeout(10_000) { chat.state.first { !it.hasEarlier && it.items.size == 122 } }
        page.release.countDown()
        withTimeout(10_000) { jobs.toList().forEach { it.join() } }
        assertThat(chat.state.value.items.last().key).isEqualTo("a122")
        assertThat(chat.state.value.earlierError).isNull()
        assertThat(chat.state.value.earlierLoading).isFalse()
    }

    @Test
    fun `an open whose history cannot be read reports it and keeps the chat usable`() = runBlocking<Unit> {
        val backend = PagedChat(total = 120).also { it.failure = 500 }
        val server = serve(backend)
        val chat = open(server)

        val state = chat.settled()

        assertThat(state.error).isNotNull()
        assertThat(state.hasEarlier).isFalse()
        // Nothing was read, so there is nothing to page: no request goes out for it.
        assertThat(backend.requests).hasSize(1)
    }

    @Test
    fun `an open keeps the newest page under the query it read, so the next open is offline`() = runBlocking<Unit> {
        val backend = PagedChat(total = 120)
        val server = serve(backend)
        val chat = open(server)
        chat.settled()
        withTimeout(10_000) { cache.producers.toList().forEach { it.join() } }

        val session = checkNotNull(lastSession)
        val kept = cache.readOwned(session.owner(), checkNotNull(lastStore).authority, pageKey)
        assertThat(kept).isNotNull()
        // The newest page is what is kept, not the start of the history.
        assertThat(kept).contains("m119")
        assertThat(kept).doesNotContain("m1\"")
    }

    @Test
    fun `an offline open shows the newest page the phone kept`() = runBlocking<Unit> {
        cache.write(PROFILE, pageKey, """{"session_id":"s1","messages":[{"id": 9, "role": "user", "content": "kept page"}]}""")
        val session = session(null)
        val owner = session.owner()
        val ticket = session.observations.capture(PROFILE, session.observationServer, "s1")
        session.retainHistory(owner, ticket, "s1", session.chatFor(owner).cached!!.recentHistory("s1"))
        cache.clear()
        val chat = open(server = null)

        val state = withTimeout(10_000) { chat.state.first { it.items.isNotEmpty() && it.error != null } }

        assertThat(state.items.filterIsInstance<ChatItem.User>().map { it.text }).containsExactly("kept page")
    }

    /**
     * A page the server may hide older rows under, written before it kept times: nothing on it says
     * how far the chat's activity reaches, so no mark can tell an answer under it from one above.
     */
    @Test
    fun `a page without times that may hide older rows marks nothing read`() = runBlocking<Unit> {
        val reads = CopyOnWriteArrayList<Pair<String, Double>>()
        val backend = PagedChat(total = 120).apply { rows = rows.map(::untimed) }
        val chat = open(serve(backend), onRead = { id, at, _ -> reads += id to at })

        chat.settled()
        withTimeout(10_000) { while (chat.completedLoadCycles.get() == 0L) kotlinx.coroutines.delay(5) }

        withTimeout(10_000) { chat.state.first { !it.hasEarlier && it.items.size == 120 } }
        assertThat(reads).isEmpty()
    }

    /**
     * A whole history written before the server kept times has no answer row that can name when it
     * was written: it marks nothing, so a later answer can never be hidden under an untimed mark.
     */
    @Test
    fun `a whole history without times marks nothing read`() = runBlocking<Unit> {
        val reads = CopyOnWriteArrayList<Pair<String, Double>>()
        val backend = PagedChat(total = 8).apply { rows = rows.map(::untimed) }
        val chat = open(serve(backend), onRead = { id, at, _ -> reads += id to at })

        chat.settled()
        withTimeout(10_000) { while (chat.completedLoadCycles.get() == 0L) kotlinx.coroutines.delay(5) }

        assertThat(chat.state.value.hasEarlier).isFalse()
        assertThat(reads).isEmpty()
    }

    /** The newest stored answer on the page names the exact cut; activity that is not an answer does not. */
    @Test
    fun `a page with a timed answer marks read at that answer's own time`() = runBlocking<Unit> {
        val reads = CopyOnWriteArrayList<Pair<String, Double>>()
        val backend = PagedChat(total = 9)
        val chat = open(serve(backend), onRead = { id, at, _ -> reads += id to at })

        chat.settled()
        withTimeout(10_000) { while (reads.isEmpty()) kotlinx.coroutines.delay(5) }

        // Row 8 is the newest assistant answer ("a8"); row 9 is the user's next prompt.
        assertThat(reads.single().first).isEqualTo("s1")
        assertThat(reads.single().second).isEqualTo(8.0)
    }

    /** A row of an older server: the same message without the time it was written. */
    private fun untimed(row: String): String = row.substringBefore(", \"timestamp\"").trimEnd() + "}"

    private object PlainCipher : TokenCipher {
        override fun encrypt(plain: String) = plain
        override fun decrypt(sealed: String) = sealed
    }

    private companion object {
        /** The one profile of this fixture; the cache rows belong to it. */
        const val PROFILE = "fast-history"
    }
}
