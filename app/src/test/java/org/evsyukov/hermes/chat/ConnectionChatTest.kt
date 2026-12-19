package org.evsyukov.hermes.chat

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.evsyukov.hermes.AppStrings
import org.evsyukov.hermes.data.auth.TokenCipher
import org.evsyukov.hermes.data.cache.CacheDatabase
import org.evsyukov.hermes.data.cache.ResponseCache
import org.evsyukov.hermes.data.remote.GatewayChannel
import org.evsyukov.hermes.data.remote.GatewayEvent
import org.evsyukov.hermes.data.remote.HermesJson
import org.evsyukov.hermes.data.remote.ServerRequest
import org.evsyukov.hermes.data.remote.SessionUsage
import org.evsyukov.hermes.data.remote.SocketState
import org.evsyukov.hermes.data.remote.bool
import org.evsyukov.hermes.data.remote.string
import org.evsyukov.hermes.data.server.ServerProfile
import org.evsyukov.hermes.data.server.ServerSession
import org.evsyukov.hermes.data.server.ServerStore
import org.evsyukov.hermes.data.server.WorkOwner
import org.evsyukov.hermes.testing.FixtureCleanup
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class ConnectionChatTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val db = Room.inMemoryDatabaseBuilder(context, CacheDatabase::class.java).allowMainThreadQueries().build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val server = MockWebServer()
    private val gateway = FakeGateway()
    private val strings = AppStrings(context.resources)
    /** The persisted profile the chats are built on; a session has no authority without one. */
    private lateinit var home: ServerProfile
    private lateinit var store: ServerStore

    /** What the failing step prints beside the calls: the state of the chat under test. */
    private var stateOf: (() -> String)? = null

    /** On: the stored history cannot be read, the way a slow or broken server leaves it. */
    @Volatile
    private var historyFails = false

    /** On: the stored chat ends with the message of the user, so no stored answer closes the turn. */
    @Volatile
    private var historyEndsWithUser = false

    /** How many times the stored head of the chat was read, to wait for a reload to reach it. */
    private val summaryGets = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var storedTitle = "Mail"

    @Before
    fun setUp() {
        try {
            db.openHelper.writableDatabase
            // The history of a chat comes over plain HTTP. What the cards do is the chat's own business
            // and takes a fake gateway, so no test here waits for a socket that drops and comes back.
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                    // The real detail route has no is_active; only the list and the live-session list know.
                    "/api/sessions/s1" -> {
                        summaryGets.incrementAndGet()
                        json("""{"id":"s1","title":"$storedTitle","model":"stored-model","last_active":123.0,"input_tokens":100,"output_tokens":10}""")
                    }
                    "/api/sessions/s1/mutation-snapshot" -> json("{}") // Admit the PATCH instead of falling back to the socket.
                    "/api/sessions/s2" -> json("""{"id":"s2","title":"Other","model":"other-stored","input_tokens":7,"output_tokens":3,"is_active":true}""")
                    "/api/sessions/s2/messages" -> json("""{"messages":[{"id":10,"role":"user","content":"hello","timestamp":10.0},{"id":11,"role":"assistant","content":"hi","timestamp":11.0}]}""")

                    "/api/sessions/s1/messages" -> when {
                        historyFails -> MockResponse.Builder().code(500).build()
                        historyEndsWithUser -> json("""{"messages":[{"id":1,"role":"user","content":"send the report"}]}""")
                        else -> json(
                            """{"messages":[
                                {"id":1,"role":"user","content":"send the report"},
                                {"id":2,"role":"assistant","content":"","tool_calls":[{"id":"call_1","function":{"name":"manage_connections","arguments":"{}"}}]}
                            ]}""",
                        )
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }
            server.start()
            // The store is process-wide: this class registers its own profile and takes it away again,
            // so a session here has a real owner and the next class starts from its own state.
            home = ServerProfile("chat-home", "Home", server.url("/").toString())
            store = ServerStore(context, PlainCipher, scope)
            runBlocking { store.save(home, makeActive = true) }
            setupFailure?.let { throw it }
        } catch (primary: Throwable) {
            try { tearDown() } catch (cleanup: Throwable) { if (cleanup !== primary) primary.addSuppressed(cleanup) }
            throw primary
        }
    }

    private var serverClosed = false
    internal val fixtureDependenciesClosed: Boolean get() = !fixtureDatabaseOpen && serverClosed
    internal val fixtureCleanup = FixtureCleanup()
    internal var setupFailure: RuntimeException? = null
    internal var resetFailure: RuntimeException? = null
    @Volatile internal var resetWriteFailure: Exception? = null
    @Volatile internal var resetReadFailure: Exception? = null
    @Volatile private var resetting = false
    internal var resetResults = mutableListOf<org.evsyukov.hermes.data.server.NativeResult>()
    internal var closeFailure: RuntimeException? = null
    internal val fixtureDatabaseOpen: Boolean get() = db.isOpen
    internal fun fixtureSeedReset() = Unit
    internal fun fixtureRemoveResetTarget() = runBlocking { org.evsyukov.hermes.testing.resetFixtureProfiles(store, listOf(home.id)) }
    internal fun fixtureProducerScope(): CoroutineScope = scope

    @After
    fun tearDown() {
        val owner = scope.coroutineContext.job
        fixtureCleanup.finish(
            listOf(owner),
            beforeJoin = listOf("reset profile" to {
                resetFailure?.let { throw it }
                if (::store.isInitialized) { resetting = true; try { runBlocking { org.evsyukov.hermes.testing.resetFixtureProfiles(store, listOf(home.id)) { resetResults += it } } } finally { resetting = false } }
            }),
            afterJoin = listOf(
                "close server" to { server.close(); serverClosed = true },
                "close Room" to { db.close() },
                "report close failure" to { closeFailure?.let { throw it } },
            ),
        )
    }

    private fun json(body: String) = MockResponse.Builder().addHeader("Content-Type", "application/json").body(body).build()

    /** A chat with its turn waiting on the card of `op1`, opened afresh on a connected gateway. */
    private suspend fun openChat(onRead: (String, Double, WorkOwner) -> Unit = { _, _, _ -> }): ChatController {
        gateway.connect()
        val chat = chatFor("s1", onRead)
        withTimeout(10_000) { chat.state.first { it.connections.isNotEmpty() } }
        return chat
    }

    /** Another stored chat on the same gateway, opened while the connection is already up. */
    private suspend fun openChatFor(
        id: String,
        onRead: (String, Double, WorkOwner) -> Unit = { _, _, _ -> },
        onHistoryReady: () -> Unit = {},
    ): ChatController {
        if (gateway.state.value != SocketState.READY) gateway.connect()
        val adopted = CompletableDeferred<Unit>()
        val chat = chatFor(id, onRead, onLive = { live, stored, _ ->
            if (stored == id && live.isNotEmpty()) adopted.complete(Unit)
        })
        try {
            // History is published before adoption; a non-null stored model is not live readiness.
            // Both phases share the original deadline, and the callback belongs to this controller.
            withTimeout(10_000) {
                chat.state.first { it.storedId == id && it.model != null && !it.loading }
                onHistoryReady()
                adopted.await()
            }
            return chat
        } catch (failure: Throwable) {
            chat.close()
            throw failure
        }
    }

    private fun chatFor(id: String, onRead: (String, Double, WorkOwner) -> Unit = { _, _, _ -> }, onLive: (String, String, String) -> Unit = { _, _, _ -> }, client: OkHttpClient = OkHttpClient()): ChatController {
        val session = ServerSession(home, client, store, strings, ResponseCache(db.responses(), scope, { Long.MAX_VALUE }))
        return ChatController(session, gateway, scope, strings, id, onRead = onRead, onLive = onLive)
    }

    /** The params of the next call of [method]; other calls before it are skipped. */
    private suspend fun next(method: String, timeoutMillis: Long = 5_000): JsonObject = withTimeout(timeoutMillis) {
        var call = gateway.calls.receive()
        while (call.first != method) call = gateway.calls.receive()
        call.second
    }

    /** Runs a step that waits; its timeout fails with the step's name, the calls the gateway got and the chat's state. */
    private suspend fun <T> step(name: String, block: suspend () -> T): T {
        val started = System.currentTimeMillis()
        return try {
            block()
        } catch (e: TimeoutCancellationException) {
            val state: String? = try { stateOf?.invoke() } catch (ignored: Exception) { null }
            throw AssertionError("Timed out after ${System.currentTimeMillis() - started} ms: $name\nChat state: $state\nCalls the gateway got: ${gateway.methods()}", e)
        }
    }

    private suspend fun ChatController.target(name: String, state: TargetState) =
        withTimeout(5_000) { this@target.state.first { s -> s.connections.single().targets.any { it.name == name && it.state == state } } }

    @Test
    fun `a new direct profile exchanges messages`() = exerciseDirectChat()

    @Test
    fun `a confirmed profile exchanges messages`() = exerciseDirectChat(afterUpgrade = true)

    private fun exerciseDirectChat(afterUpgrade: Boolean = false) = runBlocking<Unit> {
        if (afterUpgrade) {
            val pending = home.copy(requiresDirectConfirmation = true)
            store.save(pending)
            assertThat(store.load().active?.url).isNull()
            store.confirmDirect(pending)
        }
        home = checkNotNull(store.load().active)
        gateway.pending = false
        gateway.running = false
        val chat = openChatFor("s2")
        try {
            chat.send("another message", emptyList())
            assertThat(next("prompt.submit").string("text")).isEqualTo("another message")
            gateway.send("message.start", "live2", "{}")
            gateway.send("message.delta", "live2", """{"text":"reply"}""")
            withTimeout(5_000) {
                chat.state.first { state -> state.items.any { it is ChatItem.Assistant && it.text == "reply" } }
            }
        } finally {
            chat.close()
        }
    }

    @Test
    fun `a card left open comes back when the chat opens, and the server moves its rows`() = runBlocking<Unit> {
        val chat = openChat()
        val card = chat.state.value.connections.single()
        assertThat(card.opId).isEqualTo("op1")
        assertThat(card.toolCallId).isEqualTo("call_1")
        assertThat(card.targets.map { it.name }).containsExactly("gmail", "github").inOrder()

        gateway.send("connection.update", "live1", """{"op_id":"op1","seq":2,"deadline_at":1800000000,"settled":false,"targets":[{"name":"gmail","kind":"connector","action":"connect","state":"failed"}]}""")
        val failed = chat.target("gmail", TargetState.FAILED)
        chat.close()

        assertThat(failed.connections.single().targets[0].connectUrl).isEqualTo("https://connect.example/gmail")
    }

    @Test
    fun `the card answers the server for its rows and can let the agent go on`() = runBlocking<Unit> {
        val chat = openChat()

        chat.answerConnection("op1", listOf(TargetAnswer("github", approved = true, env = mapOf("GITHUB_TOKEN" to "t0ken"))))
        val answer = next("connection.respond")
        chat.continueConnection("op1")
        val proceed = next("connection.respond")
        chat.close()

        assertThat(answer["owner"]!!.jsonObject.string("type")).isEqualTo("session")
        assertThat(answer["owner"]!!.jsonObject.string("session_id")).isEqualTo("live1")
        assertThat(answer.string("op_id")).isEqualTo("op1")
        val row = answer["result"]!!.jsonObject["targets"]!!.jsonArray.single().jsonObject
        assertThat(row.string("name")).isEqualTo("github")
        assertThat(row.string("status")).isEqualTo("approved")
        assertThat(row["env"]!!.jsonObject.string("GITHUB_TOKEN")).isEqualTo("t0ken")
        assertThat(proceed["result"]!!.jsonObject.string("settled_by")).isEqualTo("continue")
    }

    @Test
    fun `a sign-in that failed asks the server for a new link`() = runBlocking<Unit> {
        val chat = openChat()

        chat.retryConnection("op1", "gmail")
        val connect = next("connectors.connect")
        chat.close()

        assertThat(connect["owner"]!!.jsonObject.string("session_id")).isEqualTo("live1")
        assertThat(connect["connectors"]!!.jsonArray.map { it.jsonPrimitive.content }).containsExactly("gmail")
        assertThat(connect.bool("reconnect")).isTrue()
    }

    @Test
    fun `coming back from the browser wakes the operation and shows what the server found`() = runBlocking<Unit> {
        val chat = openChat()

        chat.browserReturned()
        val wake = next("connectors.operation.wake")
        val status = next("connectors.operation.status")
        val connected = chat.target("gmail", TargetState.CONNECTED)
        chat.close()

        assertThat(wake.string("op_id")).isEqualTo("op1")
        assertThat(status.string("op_id")).isEqualTo("op1")
        assertThat(connected.connections.single().awaitsBrowser).isFalse()
    }

    @Test
    fun `a settled card stays as its outcome and takes no answers`() = runBlocking<Unit> {
        val chat = openChat()

        gateway.send("connection.update", "live1", """{"op_id":"op1","seq":2,"deadline_at":1800000000,"settled":true,"settled_by":"deadline","targets":[]}""")
        withTimeout(5_000) { chat.state.first { it.connections.single().settled } }
        chat.continueConnection("op1")
        chat.retryConnection("op1", "gmail")
        // Long enough for a call that went out to reach the gateway.
        delay(300)
        chat.close()

        assertThat(gateway.methods()).containsNoneOf("connection.respond", "connectors.connect")
    }

    @Test
    fun `a card the server closed while the socket was down takes no answers after the chat joins again`() = runBlocking<Unit> {
        val chat = openChat()
        stateOf = {
            val state = chat.state.value
            "connections=" + state.connections.map { it.opId + ":" + it.settled } + " loading=" + state.loading + " error=" + state.error
        }

        next("session.resume")
        gateway.pending = false
        // The connection drops and comes back, and the chat joins its session again, as it does after
        // a real reconnect. The gateway is a fake: no socket, no pause, no budget racing the runner.
        gateway.drop()
        gateway.connect("epoch2")
        step("the chat joins its session again after the drop") { next("session.resume") }
        step("the card settles once the session has it no longer") { withTimeout(5_000) { chat.state.first { it.connections.single().settled } } }
        chat.continueConnection("op1")
        delay(300)
        chat.close()

        assertThat(gateway.methods()).doesNotContain("connection.respond")
    }

    @Test
    fun `a connection whose ready the chat never heard still makes it join again`() = runBlocking<Unit> {
        val chat = openChat()
        // What the chat asked on the connection it started on is behind us; what comes next is the
        // join of the connection it never heard.
        while (gateway.calls.tryReceive().isSuccess) {
            // Drain the calls of the connection behind us.
        }

        // The socket is up again, but its ready went out before the chat was listening: the one
        // replayed value is that missed connection, and dropping the first ready dropped it.
        gateway.connectedWithoutSaying()

        step("the chat joins its session again after the connection it did not hear") { next("session.resume") }
        chat.close()
    }

    @Test
    fun `a join whose answer is lost is tried again on the next connection`() = runBlocking<Unit> {
        val chat = openChat()
        stateOf = {
            val state = chat.state.value
            "connections=" + state.connections.map { it.opId + ":" + it.settled } + " loading=" + state.loading + " error=" + state.error
        }
        while (gateway.calls.tryReceive().isSuccess) {
            // Drain the calls of the connection behind us.
        }

        // The socket comes back and the chat joins again, but the answer never reaches it: the
        // connection dropped between the call and its result. The live id is gone with it.
        gateway.pending = false
        gateway.failResume = true
        gateway.drop()
        gateway.connect("epoch2")
        step("the lost join fails") { withTimeout(5_000) { chat.state.first { it.error != null } } }
        // The failed call is in the channel; the join that matters is the next one.
        while (gateway.calls.tryReceive().isSuccess) {
            // Drain the call whose answer was lost.
        }

        // Another connection comes up. The chat has no live id, but it must join again all the same.
        gateway.failResume = false
        gateway.drop()
        gateway.connect("epoch3")
        step("the chat joins at the next connection") { next("session.resume") }
        step("the card settles once the session has it no longer") { withTimeout(5_000) { chat.state.first { it.connections.single().settled } } }
        chat.close()
    }

    @Test
    fun `a chat whose detail has no is_active still joins its running session and gets its events`() = runBlocking<Unit> {
        // openChat waits for the card of the running session: it is only there if the chat joined,
        // which the detail alone cannot tell (it has no is_active).
        val chat = openChat()

        gateway.send("message.delta", "live1", """{"text":"half"}""")
        val live = withTimeout(5_000) { chat.state.first { state -> state.items.any { it is ChatItem.Assistant && it.text.contains("half") } } }
        gateway.send("message.complete", "live1", """{"text":"half","status":"complete"}""")
        val done = withTimeout(5_000) {
            chat.state.first { state -> !state.running && state.items.lastOrNull().let { it is ChatItem.Assistant && !it.streaming } }
        }
        chat.close()

        assertThat(live.running).isTrue()
        assertThat(done.running).isFalse()
    }

    @Test
    fun `opening a chat marks the displayed answer at its write time`() = runBlocking<Unit> {
        val seen = CompletableDeferred<Pair<String, Double>>()

        val chat = openChatFor("s2", onRead = { id, at, _ -> seen.complete(id to at) })
        val (id, at) = withTimeout(5_000) { seen.await() }
        chat.close()

        assertThat(id).isEqualTo("s2")
        assertThat(at).isEqualTo(11.0)
    }

    @Test
    fun `a chat joins its session even when its history cannot be read`() = runBlocking<Unit> {
        historyFails = true

        val chat = openChat()
        val card = chat.state.value.connections.single()
        chat.close()

        // The resume went out before the transcript came back, so the card is here although the
        // history failed: a chat that cannot read its past is still live.
        assertThat(card.opId).isEqualTo("op1")
    }

    @Test
    fun `an automatic history load recovers after DNS fails with the socket still ready`() = runBlocking<Unit> {
        gateway.connect()
        val attempts = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (chain.request().url.encodedPath == "/api/sessions/s1/messages" && attempts.incrementAndGet() == 1) {
                throw UnknownHostException("test resolver failure")
            }
            chain.proceed(chain.request())
        }.build()
        val chat = chatFor("s1", client = client)
        try {
            withTimeout(5_000) { chat.state.first { it.connections.isNotEmpty() && !it.loading } }
            val state = chat.state.value
            assertThat(state.error).isNull()
            assertThat(state.items.filterIsInstance<ChatItem.User>().map { it.text }).contains("send the report")
            assertThat(attempts.get()).isEqualTo(2)
            assertThat(gateway.connections.value).isEqualTo(1)
        } finally {
            chat.close()
        }
    }

    @Test
    fun `history warns after the grace period and recovers with no new socket connection`() = runBlocking<Unit> {
        gateway.connect()
        val allowHistory = AtomicBoolean()
        val attempts = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (chain.request().url.encodedPath == "/api/sessions/s1/messages") {
                attempts.incrementAndGet()
                if (!allowHistory.get()) throw UnknownHostException("test resolver failure")
            }
            chain.proceed(chain.request())
        }.build()
        val chat = chatFor("s1", client = client)
        try {
            val warned = withTimeout(8_000) { chat.state.first { it.error != null && !it.loading } }
            val offline = strings.get(org.evsyukov.hermes.R.string.error_connection_failed)
            assertThat(warned.error).isEqualTo(offline)
            assertThat(warned.items.filterIsInstance<ChatItem.User>()).isEmpty()
            val afterGrace = attempts.get()
            withTimeout(8_000) { while (attempts.get() <= afterGrace) delay(10) }
            assertThat(chat.state.value.error).isEqualTo(offline)
            allowHistory.set(true)
            val recovered = withTimeout(12_000) { chat.state.first { it.error == null && it.items.any { item -> item is ChatItem.User } } }
            assertThat(recovered.items.filterIsInstance<ChatItem.User>().map { it.text }).contains("send the report")
            assertThat(gateway.connections.value).isEqualTo(1)
            assertThat(gateway.methods().count { it == "session.resume" }).isEqualTo(1)
        } finally {
            chat.close()
        }
    }

    @Test
    fun `automatic reconnect history never discards a hidden failed rename`() = runBlocking<Unit> {
        gateway.connect()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (chain.request().method == "PATCH") throw UnknownHostException("rename resolver failure")
            chain.proceed(chain.request())
        }.build()
        val chat = chatFor("s1", client = client)
        try {
            withTimeout(5_000) {
                chat.state.first { it.connections.isNotEmpty() && !it.loading }
                checkNotNull(chat.loadCompletion).await()
            }
            chat.setVisible(false)
            chat.rename("never saved")
            withTimeout(5_000) { while (chat.working.error != "rename resolver failure") delay(10) }
            assertThat(chat.state.value.error).isNull()

            for (failHistory in listOf(true, false)) {
                val previous = chat.loadCompletion
                historyFails = failHistory
                gateway.drop()
                gateway.connect()
                withTimeout(5_000) {
                    while (chat.loadCompletion === previous) delay(10)
                    checkNotNull(chat.loadCompletion).await()
                }
                assertThat(chat.working.error).isEqualTo("rename resolver failure")
            }
            chat.setVisible(true)
            assertThat(chat.state.value.error).isEqualTo("rename resolver failure")
            chat.dismissError()
            assertThat(chat.state.value.error).isNull()
        } finally {
            chat.close()
        }
    }

    @Test
    fun `a failed HTTP rename is shown after the same owner reconnects`() = lateHttpRename(fail = true)

    @Test
    fun `a late HTTP rename success cannot replace the title read after reconnect`() = lateHttpRename(fail = false)

    private fun lateHttpRename(fail: Boolean) = runBlocking<Unit> {
        gateway.connect()
        val original = gateway.transport.value
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val patches = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (chain.request().method == "PATCH" && chain.request().url.encodedPath == "/api/sessions/s1") {
                patches.incrementAndGet()
                entered.complete(Unit)
                check(release.await(10, TimeUnit.SECONDS)) { "rename never released" }
                if (fail) throw UnknownHostException("rename DNS failure on A")
            }
            chain.proceed(chain.request())
        }.build()
        val chat = chatFor("s1", client = client)
        try {
            withTimeout(5_000) {
                chat.state.first { it.connections.isNotEmpty() && !it.loading }
                checkNotNull(chat.loadCompletion).await()
            }
            val continuations = chat.continuationProducers
            chat.rename("late title from A")
            val rename = continuations.last()
            withTimeout(5_000) { entered.await() }
            storedTitle = "Title read on B"
            gateway.drop()
            gateway.connect("epoch2")
            val replacement = gateway.transport.value
            assertThat(replacement).isNotEqualTo(original)
            withTimeout(5_000) {
                while (chat.joinedTransport != replacement) delay(5)
                checkNotNull(chat.loadCompletion).await()
            }
            assertThat(gateway.state.value).isEqualTo(SocketState.READY)
            assertThat(chat.state.value.title).isEqualTo("Title read on B")
            assertThat(rename.isCompleted).isFalse()
            release.countDown()
            withTimeout(5_000) { rename.join() }

            assertThat(chat.state.value.error).isEqualTo(if (fail) "rename DNS failure on A" else null)
            assertThat(chat.state.value.title).isEqualTo("Title read on B")
            assertThat(patches.get()).isEqualTo(1)
            assertThat(gateway.methods()).doesNotContain("session.title")
        } finally {
            release.countDown()
            chat.close()
        }
    }

    @Test
    fun `a manual history refresh exposes DNS failure and keeps the displayed transcript`() = runBlocking<Unit> {
        gateway.connect()
        val fail = AtomicBoolean()
        val attempts = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (chain.request().url.encodedPath == "/api/sessions/s1/messages" && fail.get()) {
                attempts.incrementAndGet()
                throw UnknownHostException("test resolver failure")
            }
            chain.proceed(chain.request())
        }.build()
        val chat = chatFor("s1", client = client)
        try {
            val initial = withTimeout(5_000) {
                chat.state.first { it.connections.isNotEmpty() && !it.loading }
                checkNotNull(chat.loadCompletion).await()
                chat.state.value.items
            }
            assertThat(initial.filterIsInstance<ChatItem.User>()).isNotEmpty()
            fail.set(true)
            chat.refreshHistory()
            val failed = withTimeout(5_000) { chat.state.first { it.error != null && !it.loading } }
            assertThat(failed.error).isEqualTo("test resolver failure")
            assertThat(failed.items).isEqualTo(initial)
            assertThat(attempts.get()).isEqualTo(1)
        } finally {
            chat.close()
        }
    }

    @Test
    fun `an automatic resume waits past a failed DNS setup gate without replaying the RPC`() = runBlocking<Unit> {
        val failedReady = CompletableDeferred<Unit>()
        val attempts = AtomicInteger()
        gateway.beforeAwaitReady = {
            if (attempts.incrementAndGet() == 1) {
                failedReady.complete(Unit)
                throw IOException("test resolver failure", UnknownHostException())
            }
            gateway.readyBeforeCount()
        }
        val chat = chatFor("s2") // Detail says active, so the opening load attempts resume.
        try {
            withTimeout(5_000) {
                failedReady.await()
                checkNotNull(chat.loadCompletion).await()
            }
            assertThat(chat.state.value.error).isNull()
            assertThat(chat.boundLiveId).isEqualTo("live2")
            assertThat(gateway.methods().count { it == "session.resume" }).isEqualTo(1)
            assertThat(attempts.get()).isEqualTo(2)
        } finally {
            chat.close()
        }
    }

    @Test
    fun `an answer that streams when the chat joins stays under the history`() = runBlocking<Unit> {
        historyEndsWithUser = true
        gateway.inflight = "half"

        val chat = openChat()
        val items = withTimeout(5_000) { chat.state.first { it.items.size == 2 }.items }
        chat.close()

        assertThat(items.first()).isInstanceOf(ChatItem.User::class.java)
        val answer = items.last() as ChatItem.Assistant
        assertThat(answer.streaming).isTrue()
        assertThat(answer.text).isEqualTo("half")
    }

    @Test
    fun `the live model stays when a reload reads the stored row`() = runBlocking<Unit> {
        val chat = openChat()
        assertThat(chat.state.value.model).isEqualTo("live-model")

        // The stored row still carries another model (a switch queued for the next turn does that);
        // a reload must not put it over the model the live session reports.
        val before = summaryGets.get()
        chat.reload()
        withTimeout(5_000) {
            while (summaryGets.get() <= before || chat.state.value.loading) delay(10)
        }
        val shown = chat.state.value.model
        chat.close()

        assertThat(shown).isEqualTo("live-model")
    }

    @Test
    fun `chats keep their own model and totals when another chat is opened`() = runBlocking<Unit> {
        val mail = openChat()
        val mailModel = mail.state.value.model
        val mailUsage = mail.state.value.usage
        mail.close()

        val other = openChatFor("s2")
        val otherModel = other.state.value.model
        val otherUsage = other.state.value.usage
        other.close()

        val mailAgain = openChat()
        val backModel = mailAgain.state.value.model
        val backUsage = mailAgain.state.value.usage
        mailAgain.close()

        assertThat(mailModel).isEqualTo("live-model")
        assertThat(otherModel).isEqualTo("other-live-model")
        assertThat(backModel).isEqualTo("live-model")
        assertThat(mailUsage).isEqualTo(SessionUsage(100, 10, null, false))
        assertThat(otherUsage).isEqualTo(SessionUsage(7, 3, null, false))
        assertThat(backUsage).isEqualTo(SessionUsage(100, 10, null, false))
    }

    @Test
    fun `a pick made while a turn runs says it applies at the next turn, which clears it`() = runBlocking<Unit> {
        val chat = openChat()
        gateway.configSetResult = """{"value":"m2","deferred":true}"""

        chat.chooseModel("p", "m2")
        val pending = withTimeout(5_000) { chat.state.first { it.model == "m2" && it.modelPending } }
        gateway.send("message.start", "live1", "{}")
        val started = withTimeout(5_000) { chat.state.first { !it.modelPending } }
        chat.close()

        assertThat(pending.modelPending).isTrue()
        assertThat(started.model).isEqualTo("m2")
    }

    @Test
    fun `a live pick is not marked for the next turn`() = runBlocking<Unit> {
        val chat = openChat()
        gateway.configSetResult = """{"value":"m3"}"""

        chat.chooseModel("p", "m3")
        val picked = withTimeout(5_000) { chat.state.first { it.model == "m3" } }
        chat.close()

        assertThat(picked.modelPending).isFalse()
    }

    @Test
    fun `a queued pick the server dropped leaves the old model without the pending mark`() = runBlocking<Unit> {
        val chat = openChat()
        gateway.configSetResult = """{"value":"m2","deferred":true}"""
        chat.chooseModel("p", "m2")
        withTimeout(5_000) { chat.state.first { it.model == "m2" && it.modelPending } }

        // The server refused the queued switch at turn start and reports the model still in use.
        gateway.send("session.info", "live1", """{"model":"live-model","running":true}""")
        val back = withTimeout(5_000) { chat.state.first { it.model == "live-model" && !it.modelPending } }
        chat.close()

        assertThat(back.modelPending).isFalse()
    }

    @Test
    fun `a request of another session opens no card here`() = runBlocking<Unit> {
        val chat = openChat()

        gateway.send("connection.request", "live9", REQUEST.replace("op1", "op9"))
        gateway.send("connection.request", "live1", REQUEST.replace("op1", "op2").replace("call_1", "call_2"))
        val two = withTimeout(5_000) { chat.state.first { it.connections.size == 2 } }
        chat.close()

        assertThat(two.connections.map { it.opId }).containsExactly("op1", "op2").inOrder()
    }

    @Test
    fun `opening another chat waits for live adoption after history is visible`() = runBlocking<Unit> {
        val held = CompletableDeferred<Unit>()
        val historyReady = CompletableDeferred<Unit>()
        val gate = CountDownLatch(1)
        val opening = async(start = CoroutineStart.UNDISPATCHED) {
            openChatFor(
                "s2",
                onRead = { id, _, _ ->
                    check(id == "s2")
                    held.complete(Unit)
                    check(gate.await(5, TimeUnit.SECONDS)) { "read gate was not released" }
                },
                onHistoryReady = { historyReady.complete(Unit) },
            )
        }
        var chat: ChatController? = null
        var primary: Throwable? = null
        try {
            withTimeout(5_000) {
                held.await()
                historyReady.await()
            }
            // The actual helper reached its readiness wait while onRead still holds adoption.
            assertThat(opening.isCompleted).isFalse()
            gate.countDown()
            chat = withTimeout(5_000) { opening.await() }
            assertThat(chat.state.value.loading).isFalse()
            assertThat(chat.state.value.model).isEqualTo("other-live-model")
            assertThat(chat.state.value.usage).isEqualTo(SessionUsage(7, 3, null, false))
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            gate.countDown()
            try {
                withContext(NonCancellable) {
                    withTimeout(5_000) { opening.cancelAndJoin() }
                }
            } catch (cleanup: Throwable) {
                if (primary != null) primary.addSuppressed(cleanup) else throw cleanup
            } finally {
                chat?.close()
            }
        }
    }

    private val PlainCipher = object : TokenCipher {
        override fun encrypt(plain: String): String { if (resetting) resetWriteFailure?.let { throw it }; return plain }
        override fun decrypt(sealed: String): String { if (resetting) resetReadFailure?.let { throw it }; return sealed }
    }
}

private const val REQUEST = """{"op_id":"op1","seq":1,"deadline_at":1800000000,"timeout_seconds":600,"tool_call_id":"call_1","targets":[
    {"name":"gmail","kind":"connector","action":"connect","state":"initiated","connect_url":"https://connect.example/gmail"},
    {"name":"github","kind":"mcp","action":"install","state":"pending","required_env":[{"name":"GITHUB_TOKEN","required":true,"secret":true,"default":""}]}]}"""

private const val STATUS = """{"op_id":"op1","seq":3,"deadline_at":1800000000,"settled":false,"targets":[{"name":"gmail","kind":"connector","action":"connect","state":"connected","alias":"work"}]}"""

/**
 * The gateway as a chat sees it: no socket and no clock. It connects when the test says so, answers
 * the calls the chat makes the way a gateway whose session `s1` waits on the card of `op1` does, and
 * tells the test every call it got.
 */
private class FakeGateway : GatewayChannel {
    private val _state = MutableStateFlow(SocketState.DISCONNECTED)

    override val state: StateFlow<SocketState> = _state

    private val _events = MutableSharedFlow<GatewayEvent>(extraBufferCapacity = 64)

    override val events: SharedFlow<GatewayEvent> = _events

    private val _requests = MutableSharedFlow<ServerRequest>(extraBufferCapacity = 16)

    override val requests: SharedFlow<ServerRequest> = _requests

    private val _ready = MutableSharedFlow<String?>(replay = 1, extraBufferCapacity = 4)

    override val ready: SharedFlow<String?> = _ready

    private val _connections = MutableStateFlow(0)

    override val connections: StateFlow<Int> = _connections

    /** The connection the fake is on: a new number with every connection, 0 after a drop. */
    private val _transport = MutableStateFlow(0L)

    override val transport: StateFlow<Long> = _transport

    /** Numbers every connection anew: a connection after a drop is never the one before it. */
    private val transports = AtomicLong()

    val calls = Channel<Pair<String, JsonObject>>(Channel.UNLIMITED)
    private val seen = ConcurrentLinkedQueue<String>()

    /** Whether a resumed session still has the card open. */
    @Volatile
    var pending = true

    /** Whether the session runs a turn the chat joins. */
    @Volatile
    var running = true

    /** What streamed of the answer under way while the chat was away; null when nothing did. */
    @Volatile
    var inflight: String? = null

    /** Whether the next join's answer is lost, as when the connection drops before the result arrives. */
    @Volatile
    var failResume = false
    @Volatile
    var beforeAwaitReady: (() -> Unit)? = null
    /** What `config.set` answers: a live switch, a pick queued for the next turn, a refusal. */
    @Volatile
    var configSetResult = "{}"


    fun methods(): List<String> = seen.toList()

    /** The connection comes up, for the first time or again after a drop. */
    suspend fun connect(epoch: String = "epoch1") {
        readyBeforeCount()
        _connections.update { it + 1 }
        _ready.emit(epoch)
    }

    fun readyBeforeCount() {
        _transport.value = transports.incrementAndGet()
        _state.value = SocketState.READY
    }

    /**
     * The connection came up again and no ready reached a collector, as when the chat had not started
     * listening yet: only the count of connections tells that it happened.
     */
    fun connectedWithoutSaying() {
        _transport.value = transports.incrementAndGet()
        _state.value = SocketState.READY
        _connections.update { it + 1 }
    }

    /** The connection is gone, as after the server closed it. */
    fun drop() {
        _state.value = SocketState.DISCONNECTED
        _transport.value = 0
    }

    fun send(type: String, sessionId: String, payload: String) {
        _events.tryEmit(GatewayEvent(type, sessionId, null, HermesJson.parseToJsonElement(payload).jsonObject, transport = _transport.value))
    }

    override suspend fun awaitReady() {
        beforeAwaitReady?.invoke()
        if (_state.value != SocketState.READY) throw IOException("no connection")
    }

    override suspend fun call(method: String, params: JsonObject, timeoutMillis: Long): JsonElement {
        if (_state.value != SocketState.READY) throw IOException("no connection")
        seen += method
        calls.trySend(method to params)
        if (method == "session.resume" && failResume) throw IOException("the answer was lost")
        val result = when (method) {
            "session.resume" -> {
                if (params.string("session_id") == "s2") {
                    """{"session_id":"live2","stored_session_id":"s2","running":false,"info":{"model":"other-live-model"}}"""
                } else {
                    val streamed = inflight?.let { ""","inflight":{"assistant":"$it"}""" }.orEmpty()
                    val card = if (pending) ""","pending_connection":$REQUEST""" else ""
                    """{"session_id":"live1","stored_session_id":"s1","running":$running$streamed$card,"info":{"model":"live-model"}}"""
                }
            }
            "session.active_list" -> """{"sessions":[{"id":"live1","session_key":"s1","status":"working"}]}"""
            "config.set" -> configSetResult

            "connection.respond" -> """{"status":"ok","settled":false}"""
            "connectors.operation.wake" -> """{"status":"ok"}"""
            "connectors.operation.status" -> STATUS
            else -> "{}"
        }
        return HermesJson.parseToJsonElement(result)
    }

    override fun respond(id: String, result: JsonElement?, error: String?) {
        seen += "respond:$id"
    }
}
