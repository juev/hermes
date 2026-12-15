package org.evsyukov.hermes.chat

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import org.evsyukov.hermes.testing.ChatTestResources
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.evsyukov.hermes.AppStrings
import org.evsyukov.hermes.R
import org.evsyukov.hermes.data.auth.TokenCipher
import org.evsyukov.hermes.data.cache.CacheDatabase
import org.evsyukov.hermes.data.cache.ResponseCache
import org.evsyukov.hermes.data.remote.GatewayChannel
import org.evsyukov.hermes.data.remote.GatewayEvent
import org.evsyukov.hermes.data.remote.GatewaySocket
import org.evsyukov.hermes.data.remote.HermesJson
import org.evsyukov.hermes.data.remote.RpcException
import org.evsyukov.hermes.data.remote.ServerRequest
import org.evsyukov.hermes.data.remote.SocketState
import org.evsyukov.hermes.data.remote.string
import org.evsyukov.hermes.data.server.ServerProfile
import org.evsyukov.hermes.data.server.ServerSession
import org.evsyukov.hermes.data.server.ServerStore
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * What the app says after a submission: the server took it, refused it, or the answer never came.
 * Not every backend supports submission IDs. An unknown outcome is never retried on its own;
 * the message stays in the chat and says so.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class DeliveryStatusTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val db = Room.inMemoryDatabaseBuilder(context, CacheDatabase::class.java).allowMainThreadQueries().build()
    private val resources = ChatTestResources()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val server = MockWebServer()
    private val gateway = DeliveryGateway()
    private val strings = AppStrings(context.resources)

    @After
    fun tearDown() {
        val owner = scope.coroutineContext.job
        resources.finish(owner, listOf("close server" to { server.close() }, "close database" to { db.close() }))
    }

    @Volatile private var history = """{"messages":[{"id":1,"role":"user","content":"earlier"}]}"""

    private fun startServer(peer: WebSocketListener? = null, active: Boolean = true) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/api/sessions/s1" -> json("""{"id":"s1","title":"Mail","is_active":$active,"last_active":1}""")
                "/api/sessions/s1/messages" -> json(history)
                "/api/ws" -> MockResponse.Builder().webSocketUpgrade(checkNotNull(peer)).build()
                else -> MockResponse.Builder().code(404).build()
            }
        }
        server.start()
    }

    private fun json(body: String) = MockResponse.Builder().addHeader("Content-Type", "application/json").body(body).build()

    private fun session(): ServerSession {
        val profile = ServerProfile("home", "Home", server.url("/").toString())
        return ServerSession(profile, OkHttpClient(), resources.store(context, PlainCipher, scope, profile), strings, ResponseCache(db.responses(), scope, { Long.MAX_VALUE }))
    }

    private suspend fun openChat(): ChatController {
        startServer()
        val chat = ChatController(session(), gateway, scope, strings, "s1")
        withTimeout(10_000) { chat.state.first { it.model != null && !it.loading } }
        return chat
    }

    private fun ChatController.lastUser(): ChatItem.User? = state.value.items.lastOrNull { it is ChatItem.User } as? ChatItem.User

    @Test
    fun `a submission the server took is marked sent`() = runBlocking<Unit> {
        val chat = openChat()

        chat.send("hello", emptyList())
        val sent = withTimeout(5_000) { chat.state.first { s -> (s.items.lastOrNull { it is ChatItem.User } as? ChatItem.User)?.delivery == Delivery.SENT } }
        chat.close()

        assertThat(sent.error).isNull()
        assertThat(gateway.prompts.get()).isEqualTo(1)
    }

    @Test
    fun `a lost answer says the delivery is unknown, keeps the message and does not retry`() = runBlocking<Unit> {
        val chat = openChat()
        gateway.failure = IOException("the answer was lost")

        chat.send("hello", emptyList(), fromComposer = true)
        val unknown = withTimeout(5_000) {
            chat.state.first { s -> (s.items.lastOrNull { it is ChatItem.User } as? ChatItem.User)?.delivery == Delivery.UNKNOWN }
        }
        assertThat(unknown.items.filterIsInstance<ChatItem.User>().last().text).isEqualTo("hello")
        assertThat(unknown.error).isEqualTo(strings.get(R.string.error_send_unknown))
        assertThat(gateway.prompts.get()).isEqualTo(1)

        // A reconnect loads the chat again; the app still does not send the prompt a second time.
        gateway.drop()
        gateway.connect("again")
        delay(500)
        chat.close()
        assertThat(gateway.prompts.get()).isEqualTo(1)
    }

    @Test
    fun `a lost answer to the legacy retry stays unknown without a third submit`() = runBlocking<Unit> {
        val chat = openChat()
        gateway.failureFor = { params ->
            if ("submission_id" in params) RpcException(
                4000, "invalid params for prompt.submit: submission_id: Extra inputs are not permitted", null,
            ) else IOException("the answer was lost")
        }
        chat.send("hello", emptyList(), fromComposer = true)
        val settled = withTimeout(5_000) {
            chat.state.first { state -> state.items.filterIsInstance<ChatItem.User>().any { it.text == "hello" && it.delivery != Delivery.SENDING } }
        }
        assertThat(settled.items.filterIsInstance<ChatItem.User>().last().delivery).isEqualTo(Delivery.UNKNOWN)
        assertThat(gateway.prompts.get()).isEqualTo(2)
        chat.close()
    }

    @Test
    fun `a dashboard refusal of queued is not retried without the queue flag`() = runBlocking<Unit> {
        val chat = openChat()
        gateway.failure = RpcException(4000, "invalid params for prompt.submit: queued: Extra inputs are not permitted", null)
        chat.send("hello", emptyList(), fromComposer = true)
        withTimeout(5_000) { chat.state.first { state -> state.items.filterIsInstance<ChatItem.User>().any { it.text == "hello" && it.delivery == Delivery.FAILED } } }
        assertThat(gateway.prompts.get()).isEqualTo(1)
        chat.close()
    }

    @Test
    fun `a submission the server refused is marked not sent`() = runBlocking<Unit> {
        val chat = openChat()
        gateway.failure = RpcException(4002, "no such session", null)

        chat.send("hello", emptyList())
        val failed = withTimeout(5_000) {
            chat.state.first { s -> (s.items.lastOrNull { it is ChatItem.User } as? ChatItem.User)?.delivery == Delivery.FAILED }
        }
        chat.close()

        assertThat(failed.error).isEqualTo("no such session")
        assertThat(failed.items.filterIsInstance<ChatItem.User>().last().text).isEqualTo("hello")
    }

    @Test
    fun `a lost receipt settles even when rejoin beats the send failure`() = runBlocking<Unit> {
        val accepted = java.util.concurrent.CopyOnWriteArrayList<String>()
        val first = CompletableDeferred<WebSocket>()
        val release = CompletableDeferred<Unit>()
        startServer(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{}}}""")
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = HermesJson.parseToJsonElement(text).jsonObject
                val id = frame.string("id") ?: return
                val method = frame.string("method")
                val result = when (method) {
                    "session.resume" -> """{"session_id":"live1","stored_session_id":"s1","running":false,"info":{"model":"m"}}"""
                    "prompt.submit" -> {
                        accepted += checkNotNull(frame["params"]?.jsonObject?.string("text"))
                        if (accepted.size == 1) {
                            history = """{"messages":[{"id":1,"role":"user","content":"earlier"},{"id":2,"role":"user","content":"one"},{"id":3,"role":"assistant","content":"first reply"}]}"""
                            first.complete(webSocket)
                            return // Committed, no ACK.
                        }
                        """{"status":"streaming"}"""
                    }
                    else -> "{}"
                }
                webSocket.send("""{"jsonrpc":"2.0","id":"$id","result":$result}""")
                if (method == "prompt.submit") {
                    webSocket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"live1","payload":{"text":"second reply"}}}""")
                }
            }
        })
        val session = session()
        val socket = resources.socket(GatewaySocket(session.http, scope, strings, firstPause = 30_000))
        socket.start()
        withTimeout(10_000) { socket.ready.first() }
        val chat = ChatController(session, socket, scope, strings, "s1")
        try {
            withTimeout(10_000) {
                while (chat.completedLoadCycles.get() == 0L) delay(5)
                val before = chat.completedLoadCycles.get()
                socket.beforeRequestAwait = { if (it == "prompt.submit") release.await() }
                chat.send("one", emptyList(), fromComposer = true)
                val send = checkNotNull(chat.submitCompletion)
                check(first.await().close(1001, "lost receipt"))
                socket.state.first { it == SocketState.DISCONNECTED }
                val recovery = System.nanoTime()
                socket.checkAlive()
                socket.connections.first { it >= 2 }
                val connected = System.nanoTime()
                while (chat.completedLoadCycles.get() == before) delay(5)
                val joined = System.nanoTime()
                assertThat(chat.joinedTransport).isEqualTo(socket.transport.value)
                assertThat(chat.state.value.storedHistory?.filterIsInstance<ChatItem.Assistant>()?.single()?.parts)
                    .containsExactly(Part.Text("first reply"))
                release.complete(Unit)
                send.join()
                val local = chat.state.value.items.filterIsInstance<ChatItem.User>().single { it.rowId == null }
                assertThat(local.text).isEqualTo("one")
                chat.send("two", emptyList(), fromComposer = true)
                checkNotNull(chat.submitCompletion).join()
                chat.state.first { (it.items.lastOrNull() as? ChatItem.Assistant)?.parts == listOf(Part.Text("second reply")) }
                val reply = System.nanoTime()
                println("RECOVERY ms: connected=${(connected - recovery) / 1_000_000} joined=${(joined - recovery) / 1_000_000} reply=${(reply - recovery) / 1_000_000}")
                assertThat(accepted).containsExactly("one", "two").inOrder()
                assertThat(local.delivery).isEqualTo(Delivery.UNKNOWN)
            }
        } finally {
            release.complete(Unit)
            chat.close()
        }
    }

    @Test
    fun `an outage before submission preserves the failed text without any prompt`() = runBlocking<Unit> {
        val chat = openChat()
        gateway.drop()
        chat.send("offline", emptyList(), fromComposer = true)
        withTimeout(5_000) { checkNotNull(chat.submitCompletion).join() }
        assertThat(chat.lastUser()?.text).isEqualTo("offline")
        assertThat(chat.lastUser()?.delivery).isEqualTo(Delivery.FAILED)
        assertThat(gateway.prompts.get()).isEqualTo(0)
        chat.close()
    }

    @Test fun `recovery drains a queued send when start and completion were missed`() = queuedRecovery()
    @Test fun `recovery drains a queued send when the live list forgot the chat`() = queuedRecovery(unlisted = true)
    @Test fun `recovery drains a queued send after a stalled resume`() = queuedRecovery(timeout = true)

    @Test fun `recovery survives an exhausted retry on the previous transport`() = queuedRecovery(exhaust = true)

    private fun queuedRecovery(unlisted: Boolean = false, timeout: Boolean = false, exhaust: Boolean = false) = runBlocking<Unit> {
        val peer = LiveGateway()
        peer.connect()
        history = peer.storedHistory()
        startServer(active = false)
        val chat = ChatController(session(), peer, scope, strings, "s1")
        try {
            withTimeout(10_000) {
                peer.awaitEventCollector()
                while (chat.completedLoadCycles.get() == 0L) delay(5)
                assertThat(chat.joinedTransport).isEqualTo(peer.transport.value)
                chat.send("one", emptyList(), fromComposer = true)
                checkNotNull(chat.submitCompletion).join()
                assertThat(chat.lastUser()?.delivery).isEqualTo(Delivery.SENT)
                peer.drop()
                chat.send("two", emptyList(), fromComposer = true)
                assertThat(chat.followUps.entries.value.map { it.text }).containsExactly("two")
                peer.hosted = !unlisted
                if (exhaust) {
                    val before = chat.completedLoadCycles.get()
                    peer.afterResume = { withTimeout(1) { kotlinx.coroutines.awaitCancellation() } }
                    peer.connect()
                    while (chat.completedLoadCycles.get() == before) delay(5)
                    assertThat(peer.resumedOn.toList()).containsExactly(1, 2, 2).inOrder()
                    assertThat(peer.count("prompt.submit")).isEqualTo(1)
                    peer.drop()
                    peer.afterResume = null
                }
                if (timeout) peer.afterResume = {
                    peer.afterResume = null
                    withTimeout(1) { kotlinx.coroutines.awaitCancellation() }
                }
                val start = System.nanoTime()
                peer.connect()
                val sent = withTimeoutOrNull(4_000) {
                    chat.state.first { state -> state.items.filterIsInstance<ChatItem.User>().any { it.text == "two" && it.delivery == Delivery.SENT } }
                }
                check(sent != null) { "Queue stuck: joins=${peer.resumedOn}, running=${chat.state.value.running}, submits=${peer.count("prompt.submit")}" }
                peer.start("two")
                peer.delta("reply")
                peer.complete()
                chat.state.first { !it.running && (it.items.lastOrNull() as? ChatItem.Assistant)?.text == "reply" }
                println("RECOVERY unlisted=$unlisted timeout=$timeout exhausted=$exhaust replyMs=${(System.nanoTime() - start) / 1_000_000}")
                assertThat(peer.calls.filter { it.first == "prompt.submit" }.map { it.second.string("text") }).containsExactly("one", "two").inOrder()
                assertThat(chat.followUps.entries.value).isEmpty()
            }
        } finally { chat.close() }
    }

    @Test
    fun `a streaming reply after repeated outages matches stored history exactly once`() = runBlocking<Unit> {
        val peer = LiveGateway()
        peer.connect()
        peer.start("question")
        history = peer.storedHistory()
        startServer()
        val session = session()
        val chat = ChatController(session, peer, scope, strings, "s1")
        try {
            withTimeout(10_000) {
                peer.awaitEventCollector()
                while (chat.completedLoadCycles.get() == 0L) delay(5)
                peer.delta("start")
                var expected = "start"
                chat.state.first { (it.items.lastOrNull() as? ChatItem.Assistant)?.text == expected }
                for (gap in listOf(" middle", " end")) {
                    val before = chat.completedLoadCycles.get()
                    peer.drop()
                    peer.lostDelta(gap)
                    expected += gap
                    peer.connect()
                    while (chat.completedLoadCycles.get() == before) delay(5)
                    assertThat(chat.joinedTransport).isEqualTo(peer.transport.value)
                    assertThat(chat.state.value.items.filterIsInstance<ChatItem.Assistant>().map { it.text }).containsExactly(expected)
                }
                peer.delta("!")
                chat.state.first { (it.items.lastOrNull() as? ChatItem.Assistant)?.text == "$expected!" }
                peer.complete()
                val shown = chat.state.first { !it.running && (it.items.lastOrNull() as? ChatItem.Assistant)?.streaming == false }
                history = peer.storedHistory()
                val stored = transcriptOf(session.chatFor(session.owner()).recentHistory("s1").rows)
                assertThat(stored.filterIsInstance<ChatItem.Assistant>().map { it.text }).containsExactly("start middle end!")
                assertThat(shown.items.filterIsInstance<ChatItem.Assistant>().map { it.parts })
                    .containsExactlyElementsIn(stored.filterIsInstance<ChatItem.Assistant>().map { it.parts }).inOrder()
                assertThat(shown.items.filterIsInstance<ChatItem.User>().map { it.text }).containsExactly("question")
            }
        } finally { chat.close() }
    }

    private object PlainCipher : TokenCipher {
        override fun encrypt(plain: String) = plain
        override fun decrypt(sealed: String) = sealed
    }
}

/** A connected gateway with configurable `prompt.submit` failures. */
private class DeliveryGateway : GatewayChannel {
    private val _state = MutableStateFlow(SocketState.READY)
    override val state: StateFlow<SocketState> = _state

    private val _events = MutableSharedFlow<GatewayEvent>(extraBufferCapacity = 16)
    override val events: SharedFlow<GatewayEvent> = _events

    private val _requests = MutableSharedFlow<ServerRequest>(extraBufferCapacity = 4)
    override val requests: SharedFlow<ServerRequest> = _requests

    private val _connections = MutableStateFlow(1)
    override val connections: StateFlow<Int> = _connections
    private val _transport = MutableStateFlow(1L)
    override val transport: StateFlow<Long> = _transport

    private val _ready = MutableSharedFlow<String?>(replay = 1, extraBufferCapacity = 4)
    override val ready: SharedFlow<String?> = _ready

    val prompts = AtomicInteger()

    /** The exception `prompt.submit` throws; null when the server takes it. */
    @Volatile
    var failure: Exception? = null
    @Volatile
    var failureFor: ((JsonObject) -> Exception?)? = null

    fun drop() {
        _state.value = SocketState.DISCONNECTED
        _transport.value = 0
    }

    fun connect(epoch: String) {
        _transport.value = _connections.value + 1L
        _state.value = SocketState.READY
        _connections.update { it + 1 }
        _ready.tryEmit(epoch)
    }

    override suspend fun awaitReady() {
        if (_state.value != SocketState.READY) throw IOException("no connection")
    }

    override suspend fun call(method: String, params: JsonObject, timeoutMillis: Long): JsonElement {
        if (_state.value != SocketState.READY) throw IOException("no connection")
        return when (method) {
            "session.resume" -> HermesJson.parseToJsonElement(
                """{"session_id":"live1","stored_session_id":"s1","running":false,"info":{"model":"m"}}""",
            ).jsonObject
            "prompt.submit" -> {
                prompts.incrementAndGet()
                failureFor?.invoke(params)?.let { throw it }
                failure?.let { throw it }
                HermesJson.parseToJsonElement("""{"status":"streaming"}""").jsonObject
            }
            else -> buildJsonObject { }
        }
    }

    override fun respond(id: String, result: JsonElement?, error: String?) = Unit
}
