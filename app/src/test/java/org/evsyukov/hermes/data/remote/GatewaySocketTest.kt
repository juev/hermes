package org.evsyukov.hermes.data.remote

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.evsyukov.hermes.AppStrings
import org.evsyukov.hermes.data.auth.TokenCipher
import org.evsyukov.hermes.data.auth.Tokens
import org.evsyukov.hermes.data.server.NativeResult
import org.evsyukov.hermes.data.server.ServerProfile
import org.evsyukov.hermes.testing.ChatTestResources
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class GatewaySocketTest {
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gateway = FakeGateway()
    private var socket: GatewaySocket? = null

    @Before
    fun setUp() {
        server.start()
    }

    @After
    fun tearDown() {
        socket?.stop()
        scope.cancel()
        server.close()
    }

    private fun socket(
        firstPause: Long = 1_000,
        probeMillis: Long = 500,
        tokens: suspend () -> Tokens? = { null },
        saveTokens: suspend (Tokens?) -> Unit = {},
    ): GatewaySocket {
        val strings = AppStrings(ApplicationProvider.getApplicationContext<Application>().resources)
        val http = HermesHttp(server.url("/"), OkHttpClient(), tokens = tokens, saveTokens = saveTokens, strings = strings)
        return GatewaySocket(http, scope, strings, firstPause, probeMillis).also { socket = it }
    }

    private fun upgrade() = MockResponse.Builder().webSocketUpgrade(gateway).build()

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `default socket retries after a two second outage before the banner deadline`() {
        val clock = TestCoroutineScheduler()
        val strings = AppStrings(ApplicationProvider.getApplicationContext<Application>().resources)
        val attempts = mutableListOf<Long>()
        val http = HermesHttp(server.url("/"), OkHttpClient(), tokens = {
            attempts += clock.currentTime
            throw java.net.UnknownHostException("DNS")
        }, saveTokens = {}, strings = strings)
        val client = GatewaySocket(http, CoroutineScope(scope.coroutineContext + StandardTestDispatcher(clock)), strings)
        socket = client
        client.start()
        clock.advanceTimeBy(3_000)
        assertThat(attempts.first()).isEqualTo(0L)
        assertThat(attempts.last()).isAtLeast(2_000L)
        client.stop()
        clock.runCurrent()
    }

    @Test
    fun `foreground replaces stalled setup and the new socket serves calls`() = runBlocking<Unit> {
        server.enqueue(upgrade())
        val reads = AtomicInteger()
        val socket = socket(firstPause = 30_000, tokens = {
            if (reads.incrementAndGet() == 1) kotlinx.coroutines.awaitCancellation()
            null
        })
        socket.start()
        withTimeout(5_000) { until { reads.get() == 1 } }
        assertThat(socket.state.value).isEqualTo(SocketState.CONNECTING)
        socket.checkAlive()
        val recovered = kotlinx.coroutines.withTimeoutOrNull(5_000) { socket.ready.first(); true }
        assertThat(recovered).isTrue()
        assertThat(socket.call("test.afterHandoff", timeoutMillis = 5_000).jsonObject).isEmpty()
        assertThat(gateway.sockets).hasSize(1)
    }

    @Test
    fun `foreground can recover while reading a stalled ticket body`() = runBlocking<Unit> {
        val ticket = """{"ticket":"fixture"}"""
        server.enqueue(MockResponse.Builder().body(ticket).bodyDelay(6, java.util.concurrent.TimeUnit.SECONDS).build())
        server.enqueue(MockResponse.Builder().body(ticket).build())
        server.enqueue(upgrade())
        val socket = socket(firstPause = 30_000, tokens = { Tokens("fixture", expiresAt = 0) })
        socket.start()
        withTimeout(5_000) { until { server.requestCount == 1 } }
        delay(250)
        socket.checkAlive()
        val recovered = kotlinx.coroutines.withTimeoutOrNull(4_000) { socket.ready.first(); true }
        assertThat(recovered).isTrue()
        assertThat(server.requestCount).isEqualTo(3)
        assertThat(socket.call("test.afterHandoff", timeoutMillis = 5_000).jsonObject).isEmpty()
    }

    @Test
    fun `a stalled handshake is replaced without a network notification`() = runBlocking<Unit> {
        server.enqueue(MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {}).build())
        server.enqueue(upgrade())
        val socket = socket(firstPause = 50)
        socket.start()
        withTimeout(16_000) { socket.ready.first() }
        assertThat(server.requestCount).isEqualTo(2)
        assertThat(socket.call("test.afterHandoff", timeoutMillis = 5_000).jsonObject).isEmpty()
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class, InternalCoroutinesApi::class)
    fun `late ready cannot admit calls after setup timeout before cleanup`() = runBlocking<Unit> {
        gateway.autoReady = false
        repeat(2) { server.enqueue(upgrade()) }
        val clock = TestCoroutineScheduler()
        val pending = Channel<Runnable>(Channel.UNLIMITED)
        val dispatcher = object : CoroutineDispatcher(), Delay by StandardTestDispatcher(clock) {
            @Volatile var hold = true
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (hold) check(pending.trySend(block).isSuccess) else Dispatchers.IO.dispatch(context, block)
            }
        }
        val strings = AppStrings(ApplicationProvider.getApplicationContext<Application>().resources)
        val http = HermesHttp(server.url("/"), OkHttpClient(), tokens = { null }, strings = strings)
        val socket = GatewaySocket(http, CoroutineScope(scope.coroutineContext + dispatcher), strings, firstPause = 0)
        this@GatewaySocketTest.socket = socket
        val admitted = CopyOnWriteArrayList<String>()
        socket.onRequestEnqueued = { admitted += it }
        withTimeout(5_000) {
            try {
                socket.start()
                pending.receive().run() // Open and suspend on the handshake before advancing the deadline.
                until { gateway.sockets.size == 1 }
                clock.advanceTimeBy(10_000)
                clock.runCurrent()
                val cleanup = pending.receive()
                val expiredCall = try {
                    check(gateway.sockets.single().send(READY))
                    pending.receive().run()
                    assertThat(socket.state.value).isNotEqualTo(SocketState.READY)
                    assertThat(socket.transport.value).isEqualTo(0L)
                    assertThat(socket.ready.replayCache).isEmpty()
                    assertThat(admitted).isEmpty()
                    async(start = CoroutineStart.UNDISPATCHED) { runCatching { socket.call("test.expiredAttempt") } }
                } finally {
                    dispatcher.hold = false
                    gateway.autoReady = true
                    cleanup.run()
                }
                assertThat(expiredCall.await().exceptionOrNull()).isInstanceOf(IOException::class.java)
                assertThat(admitted).isEmpty()
                socket.ready.first()
                assertThat(server.requestCount).isEqualTo(2)
                assertThat(socket.call("test.afterHandoff", timeoutMillis = 5_000).jsonObject).isEmpty()
            } finally {
                dispatcher.hold = false
            }
        }
    }

    @Test
    fun `late ready cannot admit calls after foreground cancellation before cleanup`() = runBlocking<Unit> {
        gateway.autoReady = false
        repeat(2) { server.enqueue(upgrade()) }
        val pending = Channel<Runnable>(Channel.UNLIMITED)
        val dispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            @Volatile var hold = false
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                if (hold) check(pending.trySend(block).isSuccess) else Dispatchers.IO.dispatch(context, block)
            }
        }
        val strings = AppStrings(ApplicationProvider.getApplicationContext<Application>().resources)
        val http = HermesHttp(server.url("/"), OkHttpClient(), tokens = { null }, saveTokens = {}, strings = strings)
        val socket = GatewaySocket(http, CoroutineScope(scope.coroutineContext + dispatcher), strings, probeMillis = 0)
        this@GatewaySocketTest.socket = socket
        withTimeout(5_000) {
            socket.start()
            until { gateway.sockets.size == 1 }
            dispatcher.hold = true
            socket.checkAlive()
            pending.receive().run() // Expire the attempt, but defer its cancellation cleanup.
            val cleanup = pending.receive()
            try {
                gateway.sockets.single().send(READY)
                pending.receive().run()
                assertThat(socket.state.value).isNotEqualTo(SocketState.READY)
                assertThat(socket.transport.value).isEqualTo(0L)
                assertThat(gateway.methods).isEmpty()
            } finally {
                dispatcher.hold = false
                gateway.autoReady = true
                cleanup.run()
            }
            socket.ready.first()
            assertThat(socket.call("test.afterHandoff").jsonObject).isEmpty()
            assertThat(gateway.sockets).hasSize(2)
        }
    }

    @Test
    fun `a foreground check during handshake leaves a timely ready alone`() = runBlocking<Unit> {
        gateway.autoReady = false
        server.enqueue(upgrade())
        val socket = socket()
        socket.start()
        withTimeout(5_000) { until { gateway.sockets.isNotEmpty() } }
        repeat(3) { socket.checkAlive() }
        gateway.sockets.single().send(READY)
        withTimeout(5_000) { socket.ready.first() }
        delay(750)
        assertThat(socket.call("test.afterHandoff", timeoutMillis = 5_000).jsonObject).isEmpty()
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test
    fun `a healthy socket survives the app coming to the front, with its call in flight`() = runBlocking {
        repeat(2) { server.enqueue(upgrade()) }
        val socket = socket()
        socket.awaitReady()
        val answer = async { socket.call("test.hold", timeoutMillis = 10_000) }
        val (ws, id) = withTimeout(5_000) { gateway.held.receive() }

        socket.checkAlive()
        // Longer than the probe: an answered probe leaves the socket as it is.
        delay(1_000)
        ws.send(result(id, """{"ok":true}"""))

        assertThat(answer.await().jsonObject["ok"]?.jsonPrimitive?.content).isEqualTo("true")
        assertThat(gateway.sockets).hasSize(1)
        assertThat(socket.state.value).isEqualTo(SocketState.READY)
    }

    @Test
    fun `a held foreground probe clears on another valid reply without replacing the socket`() = runBlocking<Unit> {
        repeat(2) { server.enqueue(upgrade()) }
        val socket = socket(probeMillis = 2_000)
        settled(socket)
        val transport = socket.transport.value
        val answer = async { socket.call("test.hold", timeoutMillis = 10_000) }
        val (ws, id) = withTimeout(5_000) { gateway.held.receive() }
        gateway.silenced += ws

        socket.checkAlive()
        assertThat(socket.probingLiveness.value).isTrue()
        ws.send(result(id, """{"ok":true}"""))
        assertThat(answer.await().jsonObject["ok"]?.jsonPrimitive?.content).isEqualTo("true")
        assertThat(socket.probingLiveness.value).isFalse()
        delay(2_100)
        assertThat(socket.transport.value).isEqualTo(transport)
        assertThat(gateway.sockets).hasSize(1)
    }

    @Test
    fun `a new foreground check can replace a confirmed probe before its finalizer runs`() = runBlocking<Unit> {
        repeat(2) { server.enqueue(upgrade()) }
        val socket = socket(firstPause = 30_000, probeMillis = 2_000)
        settled(socket)
        val firstTransport = socket.transport.value
        val answer = async { socket.call("test.hold", timeoutMillis = 10_000) }
        val (ws, id) = withTimeout(5_000) { gateway.held.receive() }
        gateway.silenced += ws
        val oldProbe = CompletableDeferred<Job>()
        val release = CompletableDeferred<Unit>()
        val sent = AtomicInteger()
        socket.onRequestEnqueued = { if (it == "gateway.ping") sent.incrementAndGet() }
        socket.beforeRequestAwait = { method ->
            if (method == "gateway.ping" && oldProbe.complete(checkNotNull(currentCoroutineContext()[Job]))) {
                withContext(NonCancellable) { release.await() }
            }
        }
        try {
            socket.checkAlive()
            val first = withTimeout(5_000) { oldProbe.await() }
            socket.checkAlive()
            assertThat(sent.get()).isEqualTo(1)
            ws.send(result(id))
            withTimeout(5_000) { answer.await() }
            assertThat(socket.probingLiveness.value).isFalse()

            socket.checkAlive()
            assertThat(sent.get()).isEqualTo(2)
            assertThat(socket.probingLiveness.value).isTrue()
            release.complete(Unit)
            withTimeout(1_000) { first.join() }
            assertThat(socket.probingLiveness.value).isTrue()
            assertThat(socket.transport.value).isEqualTo(firstTransport)

            withTimeout(5_000) { socket.connections.first { it == 2 } }
            assertThat(socket.probingLiveness.value).isFalse()
            assertThat(gateway.sockets).hasSize(2)
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun `a socket that went silent is replaced at once when the app comes to the front`() = runBlocking {
        repeat(2) { server.enqueue(upgrade()) }
        // A pause longer than the test: only the probe may bring the second connection.
        val socket = socket(firstPause = 30_000, probeMillis = 500)
        settled(socket)
        // The first connection answers nothing any more, the way a socket over a lost network does.
        gateway.silenced += gateway.sockets.single()

        socket.checkAlive()

        withTimeout(5_000) { until { gateway.sockets.size == 2 && socket.state.value == SocketState.READY } }
    }

    @Test
    fun `a socket that drops while it is checked reconnects at once`() = runBlocking {
        repeat(2) { server.enqueue(upgrade()) }
        val socket = socket(firstPause = 30_000)
        settled(socket)
        // The server forgot the socket while the app was away; the ping finds the connection gone.
        gateway.dropOnPing += gateway.sockets.single()

        socket.checkAlive()

        withTimeout(5_000) { until { gateway.sockets.size == 2 && socket.state.value == SocketState.READY } }
    }

    @Test
    fun `a socket the server closed comes back by itself and runs its heartbeat again`() = runBlocking {
        repeat(2) { server.enqueue(upgrade()) }
        val socket = socket(firstPause = 50)
        settled(socket)
        assertThat(socket.heartbeatRunning).isTrue()

        // The server closes the connection, the way a restart of the dashboard does.
        gateway.sockets.single().close(1012, "restart")

        // The heartbeat of the first connection is gone with it; the one of the second is started in
        // its ready, so it says the chat has a connection to join its sessions on.
        withTimeout(5_000) { until { gateway.sockets.size == 2 && socket.state.value == SocketState.READY && socket.heartbeatRunning } }
    }

    @Test
    fun `a gateway without the heartbeat is not pinged, its socket stays`() = runBlocking {
        gateway.heartbeat = false
        repeat(2) { server.enqueue(upgrade()) }
        val socket = socket(probeMillis = 500)
        settled(socket)
        gateway.silenced += gateway.sockets.single()

        socket.checkAlive()
        delay(1_000)

        assertThat(gateway.methods).doesNotContain("gateway.ping")
        assertThat(gateway.sockets).hasSize(1)
        assertThat(socket.state.value).isEqualTo(SocketState.READY)
    }

    @Test
    fun `repeated handoff checks replace stalled sockets and allow calls on each replacement`() = runBlocking<Unit> {
        repeat(3) { server.enqueue(upgrade()) }
        val socket = socket(firstPause = 30_000)
        settled(socket)
        repeat(2) {
            val old = socket.transport.value
            gateway.silenced += gateway.sockets.last()
            socket.checkAlive()
            withTimeout(5_000) { socket.transport.first { it != 0L && it != old } }
            assertThat(socket.call("test.afterHandoff", timeoutMillis = 5_000).jsonObject).isEmpty()
        }
        assertThat(gateway.sockets).hasSize(3)
        assertThat(gateway.methods.count { it == "test.afterHandoff" }).isEqualTo(2)
    }

    @Test
    fun `a loss probe enqueues the ping before a pending disconnect can retire the socket`() = runBlocking<Unit> {
        server.enqueue(upgrade())
        val strings = AppStrings(ApplicationProvider.getApplicationContext<Application>().resources)
        val http = HermesHttp(server.url("/"), OkHttpClient(), tokens = { null }, saveTokens = {}, strings = strings)
        // Use this event loop: a dispatched probe cannot run until the assertion yields.
        val channel = GatewaySocket(http, this, strings)
        socket = channel
        try {
            settled(channel)
            val sent = CopyOnWriteArrayList<String>()
            channel.onRequestEnqueued = { sent.add(it) }
            channel.probe()
            assertThat(sent).containsExactly("gateway.ping")
        } finally {
            channel.stop()
        }
    }

    @Test
    fun `a late ping failure cannot wake the next attempt after its setup fails`() = runBlocking<Unit> {
        repeat(2) { server.enqueue(upgrade()) }
        val attempts = AtomicInteger()
        val thirdAttempt = CompletableDeferred<Unit>()
        val socket = socket(firstPause = 60_000, tokens = {
            when (attempts.incrementAndGet()) {
                2 -> throw IOException("offline before opening a socket")
                3 -> thirdAttempt.complete(Unit)
            }
            null
        })
        settled(socket)
        val firstPeer = gateway.sockets.single()
        gateway.silenced += firstPeer
        val ping = CompletableDeferred<Job>()
        val release = CompletableDeferred<Unit>()
        socket.beforeRequestAwait = { method ->
            if (method == "gateway.ping" && ping.complete(checkNotNull(currentCoroutineContext()[Job]))) {
                withContext(NonCancellable) {
                    release.await()
                    throw IOException("late probe failure")
                }
            }
        }
        try {
            socket.probe()
            val oldProbe = withTimeout(5_000) { ping.await() }
            assertThat(firstPeer.close(1001, "closed during probe")).isTrue()
            // Closing during a probe already wakes attempt two. An extra checkAlive here can wake attempt three.
            withTimeout(5_000) { until { attempts.get() == 2 && socket.state.value == SocketState.DISCONNECTED } }
            assertThat(oldProbe.isCompleted).isFalse()

            release.complete(Unit)
            withTimeout(1_000) { oldProbe.join() }
            assertThat(withTimeoutOrNull(500) { thirdAttempt.await() }).isNull()
            assertThat(attempts.get()).isEqualTo(2)
        } finally {
            release.complete(Unit)
        }

        socket.checkAlive()
        withTimeout(5_000) { socket.state.first { it == SocketState.READY } }
        assertThat(socket.call("test.afterHandoff", timeoutMillis = 5_000).jsonObject).isEmpty()
        assertThat(attempts.get()).isEqualTo(3)
    }

    @Test
    fun `loss after a disconnect leaves backoff intact until the route returns`() = runBlocking<Unit> {
        repeat(2) { server.enqueue(upgrade()) }
        val socket = socket(firstPause = 60_000)
        settled(socket)
        gateway.sockets.single().close(1012, "restart")
        withTimeout(5_000) { until { socket.state.value == SocketState.DISCONNECTED } }

        socket.probe()
        delay(500)
        assertThat(server.requestCount).isEqualTo(1)
        assertThat(socket.state.value).isEqualTo(SocketState.DISCONNECTED)

        socket.checkAlive()
        withTimeout(5_000) { until { socket.state.value == SocketState.READY } }
        assertThat(socket.call("test.afterHandoff", timeoutMillis = 5_000).jsonObject).isEmpty()
        assertThat(server.requestCount).isEqualTo(2)
    }

    @Test
    fun `a socket waiting out its pause reconnects at once when asked`() = runBlocking {
        server.enqueue(MockResponse.Builder().code(503).build())
        server.enqueue(upgrade())
        val socket = socket(firstPause = 60_000)
        socket.start()
        withTimeout(5_000) { until { server.requestCount == 1 && socket.state.value == SocketState.DISCONNECTED } }

        socket.checkAlive()

        withTimeout(5_000) { until { socket.state.value == SocketState.READY } }
        assertThat(gateway.sockets).hasSize(1)
    }

    @Test
    fun `a caller that asks right after the start gets the first connection`() = runBlocking {
        server.enqueue(upgrade())
        // The connect loop runs on a busy thread, so the caller gets to wait before the loop begins.
        val loop = Executors.newSingleThreadExecutor()
        val busy = CountDownLatch(1)
        loop.execute { busy.await() }
        val strings = AppStrings(ApplicationProvider.getApplicationContext<Application>().resources)
        val http = HermesHttp(server.url("/"), OkHttpClient(), tokens = { null }, saveTokens = {}, strings = strings)
        val socket = GatewaySocket(http, CoroutineScope(SupervisorJob() + loop.asCoroutineDispatcher()), strings).also { this@GatewaySocketTest.socket = it }
        try {
            val ready = async(Dispatchers.IO) { socket.awaitReady() }
            delay(200)
            busy.countDown()

            withTimeout(5_000) { ready.await() }
            assertThat(socket.state.value).isEqualTo(SocketState.READY)
        } finally {
            socket.stop()
            loop.shutdownNow()
        }
    }

    @Test
    fun `revoking the owner before open releases its waiter and the next owner can call`() = runBlocking<Unit> {
        server.enqueue(upgrade())
        val app = ApplicationProvider.getApplicationContext<Application>()
        val resources = ChatTestResources()
        val profile = ServerProfile("socket-retired-setup", "Retired setup", server.url("/").toString())
        val cipher = object : TokenCipher {
            override fun encrypt(plain: String) = plain
            override fun decrypt(sealed: String) = sealed
        }
        val store = resources.store(app, cipher, scope, profile)
        val authority = store.authority
        val owner = authority.owner(profile.id)
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val strings = AppStrings(app.resources)
        val http = HermesHttp(
            server.url("/"), OkHttpClient(),
            tokens = { reading.complete(Unit); release.await(); null },
            strings = strings, lifetime = authority, profileId = profile.id,
            holdsAt = { authority.holds(profile.id, it) },
        )
        val socket = GatewaySocket(http, scope, strings).also { this@GatewaySocketTest.socket = it }
        try {
            withTimeout(5_000) {
                val waiting = async(start = CoroutineStart.UNDISPATCHED) { runCatching { socket.awaitReady(owner) } }
                reading.await()
                assertThat(authority.retireAndClear(store, profile.id, owner)).isInstanceOf(NativeResult.Applied::class.java)
                assertThat(http.holds(owner)).isFalse()
                release.complete(Unit)

                assertThat(waiting.await().exceptionOrNull()).isInstanceOf(IOException::class.java)
                assertThat(server.requestCount).isEqualTo(0)
                assertThat(socket.call("test.afterHandoff", timeoutMillis = 5_000).jsonObject).isEmpty()
                assertThat(server.requestCount).isEqualTo(1)
            }
        } finally {
            release.complete(Unit)
            socket.stop()
            resources.finish(requireNotNull(scope.coroutineContext[Job]), emptyList())
        }
    }

    @Test
    fun `a socket nobody started stays closed`() = runBlocking {
        server.enqueue(upgrade())
        val socket = socket()

        socket.checkAlive()
        delay(500)

        assertThat(server.requestCount).isEqualTo(0)
        assertThat(socket.state.value).isEqualTo(SocketState.DISCONNECTED)
    }

    @Test
    fun `a stop fails the callers waiting for the connection at once`() = runBlocking {
        // Nothing enqueued: the server holds the upgrade, the way a lost network does, so no close
        // of the socket ever reaches its listener.
        val socket = socket()
        val ready = async(Dispatchers.IO) { runCatching { socket.awaitReady() } }
        withTimeout(5_000) { until { server.requestCount == 1 } }

        socket.stop()

        val outcome = withTimeout(2_000) { ready.await() }
        assertThat(outcome.exceptionOrNull()).isInstanceOf(IOException::class.java)
    }

    @Test
    fun `a ready that is handled after the stop does not bring the socket back`() = runBlocking {
        gateway.autoReady = false
        repeat(2) { server.enqueue(upgrade()) }
        // The socket's own coroutines run on one thread the test can hold.
        val loop = Executors.newSingleThreadExecutor()
        val strings = AppStrings(ApplicationProvider.getApplicationContext<Application>().resources)
        val http = HermesHttp(server.url("/"), OkHttpClient(), tokens = { null }, saveTokens = {}, strings = strings)
        val socket = GatewaySocket(http, CoroutineScope(SupervisorJob() + loop.asCoroutineDispatcher()), strings).also { this@GatewaySocketTest.socket = it }
        try {
            socket.start()
            withTimeout(5_000) { until { gateway.sockets.size == 1 } }
            val held = CountDownLatch(1)
            loop.execute { held.await() }
            // The ready arrives, and its handling waits behind the held thread until the socket is stopped.
            gateway.sockets.single().send(READY)
            delay(300)
            socket.stop()
            held.countDown()
            delay(1_000)

            assertThat(socket.state.value).isEqualTo(SocketState.DISCONNECTED)
            assertThat(gateway.sockets).hasSize(1)
        } finally {
            loop.shutdownNow()
        }
    }

    @Test
    fun `a connection that drops before it settles announces no ready and starts no heartbeat`() = runBlocking {
        // The gateway says it is ready but leaves the capabilities unanswered, then the connection drops.
        gateway.holdCapabilities = true
        server.enqueue(upgrade())
        // A pause longer than the test: the next attempt does not come in between.
        val socket = socket(firstPause = 30_000)
        socket.start()
        withTimeout(5_000) { until { socket.state.value == SocketState.READY && "client.capabilities" in gateway.methods } }

        gateway.sockets.single().close(1001, "going away")
        withTimeout(5_000) { until { socket.state.value == SocketState.DISCONNECTED } }
        delay(500)

        assertThat(socket.ready.replayCache).isEmpty()
        assertThat(socket.heartbeatRunning).isFalse()
    }

    @Test
    fun `a connection is the socket's from READY on, before the gateway is counted, and no longer once lost`() = runBlocking<Unit> {
        // `client.capabilities` goes unanswered: the socket is READY and the gateway not counted yet.
        gateway.holdCapabilities = true
        repeat(2) { server.enqueue(upgrade()) }
        val socket = socket(firstPause = 100)
        socket.start()
        withTimeout(5_000) { until { socket.state.value == SocketState.READY && "client.capabilities" in gateway.methods } }
        val first = socket.transport.value

        assertThat(first).isNotEqualTo(0L)
        assertThat(socket.connections.value).isEqualTo(0)
        gateway.sockets.single().close(1001, "going away")
        withTimeout(5_000) { until { socket.state.value != SocketState.READY } }
        assertThat(socket.transport.value).isEqualTo(0L)
        withTimeout(5_000) { until { gateway.sockets.size == 2 && socket.state.value == SocketState.READY } }
        val second = socket.transport.value
        assertThat(second).isNotEqualTo(0L)
        assertThat(second).isNotEqualTo(first)

        // An answer meant for the lost connection does not go over the new one.
        assertThat(socket.respondOn(first, "r1", kotlinx.serialization.json.JsonObject(emptyMap()))).isFalse()
        assertThat(socket.respondOn(second, "r2", kotlinx.serialization.json.JsonObject(emptyMap()))).isTrue()
        withTimeout(5_000) { until { "r2" in gateway.answered } }
        assertThat(gateway.answered).containsExactly("r2")
    }

    @Test
    fun `a frame of an attempt that is over is not taken, and one of the current attempt carries its connection`() = runBlocking<Unit> {
        repeat(2) { server.enqueue(upgrade()) }
        val socket = socket(firstPause = 100)
        settled(socket)
        val first = socket.transport.value
        gateway.sockets.single().close(1001, "going away")
        withTimeout(5_000) { until { gateway.sockets.size == 2 && socket.state.value == SocketState.READY } }
        val second = socket.transport.value
        val requests = CopyOnWriteArrayList<ServerRequest>()
        val events = CopyOnWriteArrayList<GatewayEvent>()
        val listening = listOf(scope.launch { socket.requests.collect { requests += it } }, scope.launch { socket.events.collect { events += it } })
        delay(200)

        // Frames the listener of the first attempt hands over late, then the same of the current attempt.
        val request = """{"jsonrpc":"2.0","id":"srq-1","method":"clarify","params":{"session_id":"live1","questions":[]}}"""
        val cancel = """{"jsonrpc":"2.0","method":"event","params":{"type":"request.cancel","session_id":"live1","payload":{"id":"srq-1","method":"clarify","reason":"timeout"}}}"""
        socket.receive(request, first)
        socket.receive(cancel, first)
        socket.receive(request.replace("srq-1", "srq-2"), second)
        socket.receive(cancel.replace("srq-1", "srq-2"), second)
        withTimeout(5_000) { until { requests.isNotEmpty() && events.any { it.type == "request.cancel" } } }
        delay(200)
        listening.forEach { it.cancel() }

        assertThat(requests.map { it.id to it.transport }).containsExactly("srq-2" to second)
        assertThat(events.filter { it.type == "request.cancel" }.map { it.payload.string("id") to it.transport }).containsExactly("srq-2" to second)
    }

    @Test
    fun `a canonical approval request arrives as an event, not as a server request`() = runBlocking<Unit> {
        repeat(2) { server.enqueue(upgrade()) }
        val socket = socket()
        settled(socket)
        val on = socket.transport.value
        val requests = CopyOnWriteArrayList<ServerRequest>()
        val events = CopyOnWriteArrayList<GatewayEvent>()
        val listening = listOf(scope.launch { socket.requests.collect { requests += it } }, scope.launch { socket.events.collect { events += it } })
        delay(200)

        // Canonical hermes-gateway-v1 frame, ids placeholder: no JSON-RPC id, the prompt is in payload.
        val frame = """{"jsonrpc":"2.0","method":"event","params":{"type":"approval.request","session_id":"live1","seq":9,"execution_generation":8,"payload":{"kind":"approval","prompt_id":"p1","execution_generation":7,"command":"rm -rf build","description":"recursive delete","choices":["once","deny"],"timeout_s":120}}}"""
        socket.receive(frame, on)
        withTimeout(5_000) { until { events.any { it.type == "approval.request" } } }
        listening.forEach { it.cancel() }

        assertThat(requests).isEmpty()
        val event = events.single { it.type == "approval.request" }
        assertThat(event.sessionId).isEqualTo("live1")
        assertThat(event.transport).isEqualTo(on)
        assertThat(event.executionGeneration).isEqualTo(8L)
        assertThat(event.payload.string("prompt_id")).isEqualTo("p1")
        assertThat(event.payload.long("execution_generation")).isEqualTo(7)
    }

    @Test
    fun `a stopped socket stays closed when a late owner starts it`() = runBlocking<Unit> {
        repeat(2) { server.enqueue(upgrade()) }
        val socket = socket(firstPause = 50)
        settled(socket)
        // The connection was rebuilt; its collector had read the old one just before.
        socket.stop()

        socket.start()
        val call = runCatching { withTimeout(2_000) { socket.call("test.anything") } }
        delay(500)

        assertThat(call.exceptionOrNull()).isInstanceOf(IOException::class.java)
        assertThat(gateway.sockets).hasSize(1)
        assertThat(socket.state.value).isEqualTo(SocketState.DISCONNECTED)
    }

    @Test
    fun `a stop racing a start leaves no connect loop behind`() = runBlocking {
        val attempts = AtomicInteger()
        // Every attempt fails at once and counts, so a loop left running keeps counting.
        val client = OkHttpClient.Builder().addInterceptor { attempts.incrementAndGet(); throw IOException("refused") }.build()
        val strings = AppStrings(ApplicationProvider.getApplicationContext<Application>().resources)
        val http = HermesHttp(server.url("/"), client, tokens = { null }, saveTokens = {}, strings = strings)
        val threads = Executors.newFixedThreadPool(2)
        try {
            repeat(100) {
                val socket = GatewaySocket(http, scope, strings, firstPause = 20)
                val barrier = CyclicBarrier(2)
                val started = threads.submit { barrier.await(); socket.start() }
                val stopped = threads.submit { barrier.await(); socket.stop() }
                started.get()
                stopped.get()
            }
            delay(300)
            val settled = attempts.get()
            delay(500)

            assertThat(attempts.get()).isEqualTo(settled)
        } finally {
            threads.shutdownNow()
        }
    }

    @Test
    fun `a socket whose sign-in is over stops trying until it is started again`() = runBlocking {
        server.enqueue(upgrade())
        // Run out, and nothing to refresh them with.
        var tokens: Tokens? = Tokens("expired", expiresAt = 1)
        val socket = socket(firstPause = 50, tokens = { tokens }, saveTokens = { tokens = it })

        val failed = runCatching { socket.awaitReady() }
        // Many pauses of the loop.
        delay(500)

        assertThat(failed.exceptionOrNull()).isInstanceOf(SignInRequiredException::class.java)
        assertThat(server.requestCount).isEqualTo(0)
        assertThat(socket.state.value).isEqualTo(SocketState.DISCONNECTED)

        // The tokens are gone; this server lets the app in without them, and the next start connects.
        socket.awaitReady()
        assertThat(gateway.sockets).hasSize(1)
    }

    @Test
    fun `a caller learns the sign-in is over also when the loop gave up before it looked`() = runBlocking {
        var tokens: Tokens? = Tokens("expired", expiresAt = 1)
        val strings = AppStrings(ApplicationProvider.getApplicationContext<Application>().resources)
        val http = HermesHttp(server.url("/"), OkHttpClient(), tokens = { tokens }, saveTokens = { tokens = it }, strings = strings)
        // The loop runs inside the start and gives up before the caller reads the gate, the way a busy
        // caller thread lets it.
        val socket = GatewaySocket(http, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), strings).also { this@GatewaySocketTest.socket = it }

        val failed = runCatching { withTimeout(2_000) { socket.awaitReady() } }

        assertThat(failed.exceptionOrNull()).isInstanceOf(SignInRequiredException::class.java)
        assertThat(server.requestCount).isEqualTo(0)
    }

    @Test
    fun `state delivery takes authority before the socket monitor`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val resources = org.evsyukov.hermes.testing.ChatTestResources()
        val profile = org.evsyukov.hermes.data.server.ServerProfile("socket-lock-order", "Lock order", server.url("/").toString())
        val cipher = object : org.evsyukov.hermes.data.auth.TokenCipher {
            override fun encrypt(plain: String) = plain
            override fun decrypt(sealed: String) = sealed
        }
        val store = resources.store(app, cipher, scope, profile)
        val strings = AppStrings(app.resources)
        val session = org.evsyukov.hermes.data.server.ServerSession(profile, OkHttpClient(), store, strings)
        val owner = session.owner()
        val socket = GatewaySocket(session.http, scope, strings).also { this@GatewaySocketTest.socket = it }
        val workers = Executors.newFixedThreadPool(2)
        val authorityHeld = CountDownLatch(1)
        val inspect = CountDownLatch(1)
        val stoppedThread = java.util.concurrent.atomic.AtomicReference<Thread>()
        val socketHeldAtAuthority = java.util.concurrent.atomic.AtomicBoolean(true)
        val delivered = java.util.concurrent.atomic.AtomicBoolean()
        var collector: kotlinx.coroutines.Job? = null
        try {
            server.enqueue(upgrade())
            settled(socket)
            // StateFlow resumes this real collector on the thread changing the state, just as
            // the undispatched draft continuation in ChatController can re-enter session.holds.
            collector = launch(Dispatchers.Unconfined) {
                socket.state.collect { state ->
                    if (state == SocketState.DISCONNECTED) delivered.set(session.holds(owner))
                }
            }
            val publisher = workers.submit {
                session.publish(owner) {
                    authorityHeld.countDown()
                    check(inspect.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "monitor inspection not released" }
                    // In RED, skip the second edge instead of creating a permanent JVM deadlock.
                    if (!socketHeldAtAuthority.get()) socket.start(owner)
                }
            }
            check(authorityHeld.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val stopping = workers.submit { stoppedThread.set(Thread.currentThread()); socket.stop() }
            try {
                val bean = java.lang.management.ManagementFactory.getThreadMXBean()
                val deadline = System.nanoTime() + 5_000_000_000L
                var waiting: java.lang.management.ThreadInfo? = null
                while (System.nanoTime() < deadline) {
                    val thread = stoppedThread.get()
                    val info = thread?.let { bean.getThreadInfo(longArrayOf(it.id), true, true).single() }
                    if (info?.threadState == Thread.State.BLOCKED) { waiting = info; break }
                    Thread.yield()
                }
                val blocked = requireNotNull(waiting) { "stop did not reach the held authority" }
                check(blocked.stackTrace.any { it.className == "org.evsyukov.hermes.data.server.ProfileLifetime" }) {
                    "stop blocked somewhere other than the real authority: $blocked"
                }
                socketHeldAtAuthority.set(blocked.lockedMonitors.any {
                    it.identityHashCode == System.identityHashCode(socket)
                })
            } finally {
                inspect.countDown()
            }
            publisher.get(5, java.util.concurrent.TimeUnit.SECONDS)
            stopping.get(5, java.util.concurrent.TimeUnit.SECONDS)
            assertThat(delivered.get()).isTrue()
            assertThat(socket.state.value).isEqualTo(SocketState.DISCONNECTED)
            assertThat(socket.transport.value).isEqualTo(0L)
            assertThat(socketHeldAtAuthority.get()).isFalse()
        } finally {
            inspect.countDown()
            workers.shutdown()
            check(workers.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)) { "lock-order workers survived" }
            collector?.cancel()
            resources.finish(requireNotNull(scope.coroutineContext[kotlinx.coroutines.Job]), emptyList())
        }
    }

    /** Ready, and done with the calls that follow the gateway's ready, so no late answer counts as a pong. */
    private suspend fun settled(socket: GatewaySocket) {
        socket.awaitReady()
        withTimeout(5_000) { socket.ready.first() }
    }

    private suspend fun until(condition: () -> Boolean) {
        while (!condition()) delay(20)
    }
}

private const val READY = """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"heartbeat":true}}}"""

private fun result(id: String, json: String = "{}") = """{"jsonrpc":"2.0","id":"$id","result":$json}"""

/**
 * The dashboard's end of `/api/ws`: says it is ready, with the heartbeat unless told otherwise,
 * answers every call at once except `test.hold`, which waits for the test, answers nothing on a
 * silenced connection and drops a connection marked so when it is pinged.
 */
private class FakeGateway : WebSocketListener() {
    val sockets = CopyOnWriteArrayList<WebSocket>()
    val silenced: MutableSet<WebSocket> = Collections.newSetFromMap(ConcurrentHashMap())
    val dropOnPing: MutableSet<WebSocket> = Collections.newSetFromMap(ConcurrentHashMap())
    val held = Channel<Pair<WebSocket, String>>(Channel.UNLIMITED)
    val methods = CopyOnWriteArrayList<String>()

    /** The ids of the requests the client answered, in order. */
    val answered = CopyOnWriteArrayList<String>()

    @Volatile
    var heartbeat = true

    /** On: `client.capabilities` goes unanswered. */
    @Volatile
    var holdCapabilities = false

    /** Off: the test sends the ready itself. */
    @Volatile
    var autoReady = true

    override fun onOpen(webSocket: WebSocket, response: Response) {
        sockets += webSocket
        if (autoReady) webSocket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"heartbeat":$heartbeat}}}""")
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        webSocket.close(code, null)
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        if (webSocket in silenced) return
        val frame = HermesJson.parseToJsonElement(text).jsonObject
        val id = frame["id"]?.jsonPrimitive?.content ?: return
        val method = frame["method"]?.jsonPrimitive?.content ?: return run { answered += id }
        methods += method
        if (method == "gateway.ping" && webSocket in dropOnPing) return webSocket.cancel()
        if (method == "client.capabilities" && holdCapabilities) return
        if (method == "test.hold") held.trySend(webSocket to id) else webSocket.send(result(id))
    }
}
