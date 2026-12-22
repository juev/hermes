package org.evsyukov.hermes.data.remote

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.*
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.*
import okio.*
import org.evsyukov.hermes.AppStrings
import org.evsyukov.hermes.data.auth.TokenCipher
import org.evsyukov.hermes.data.auth.Tokens
import org.evsyukov.hermes.data.server.*
import org.evsyukov.hermes.testing.ChatTestResources
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class ReviewHttpLifetimeTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val resources = ChatTestResources()
    private val server = MockWebServer()
    private val received = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val bodyClosed = AtomicBoolean()
    private val gets = AtomicInteger()
    private val refreshes = AtomicInteger()
    @Volatile private var hold401 = false
    private val client = OkHttpClient.Builder().addNetworkInterceptor { chain ->
        val response = chain.proceed(chain.request())
        if (response.code != 401) response else {
            val body = response.body
            val tracked = object : ResponseBody() {
                private val reader = object : ForwardingSource(body.source()) {
                    override fun close() { try { super.close() } finally { bodyClosed.set(true) } }
                }.buffer()
                override fun contentType() = body.contentType()
                override fun contentLength() = body.contentLength()
                override fun source() = reader
            }
            received.countDown()
            if (hold401) check(release.await(10, TimeUnit.SECONDS)) { "401 gate not released" }
            response.newBuilder().body(tracked).build()
        }
    }.build()
    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.url.encodedPath.endsWith("/refresh") -> { refreshes.incrementAndGet(); MockResponse.Builder().body("""{"access_token":"refreshed","refresh_token":"refresh","expires_at":4102444800}""").build() }
                gets.incrementAndGet() == 1 -> MockResponse.Builder().code(401).body("unauthorized").build()
                else -> MockResponse.Builder().body("""{"ok":true}""").build()
            }
        }
        server.start()
    }
    @After fun tearDown() {
        val owner = scope.coroutineContext.job
        release.countDown()
        resources.finish(owner, listOf("close server" to { server.close() }))
    }
    private suspend fun session(): Pair<ServerStore, ServerSession> {
        val profile = ServerProfile("review-http", "HTTP", server.url("/").toString())
        val store = resources.store(app, object : TokenCipher { override fun encrypt(plain: String) = plain; override fun decrypt(sealed: String) = sealed }, scope, profile)
        store.setTokens(profile.id, Tokens("access", "refresh", 4102444800, "native"))
        return store to ServerSession(profile, client, store, AppStrings(app.resources))
    }
    @Test fun `two sessions share one rotation for the same credential`() = runBlocking<Unit> {
        val (store, session) = session()
        val other = ServerSession(session.profile, client, store, AppStrings(app.resources))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                refreshes.incrementAndGet()
                received.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                return MockResponse.Builder().body("""{"access_token":"fresh","expires_at":4102444800}""").build()
            }
        }
        val first = scope.async { session.http.accessToken(force = true) }
        try {
            assertThat(received.await(10, TimeUnit.SECONDS)).isTrue()
            val second = async(start = CoroutineStart.UNDISPATCHED) { other.http.accessToken(force = true) }
            release.countDown()
            assertThat(withTimeout(10_000) { awaitAll(first, second) }).containsExactly("fresh", "fresh")
            assertThat(refreshes.get()).isEqualTo(1)
        } finally { release.countDown(); first.cancelAndJoin() }
    }

    @Test fun `cancelling the caller after rotation preserves the successor`() = runBlocking<Unit> {
        val (store, session) = session()
        assertThat(store.setTokens(session.profile.id, Tokens("access", "refresh", 1, "native")))
            .isInstanceOf(NativeResult.Applied::class.java)
        val other = ServerSession(session.profile, client, store, AppStrings(app.resources))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.url.encodedPath == "/auth/native/refresh" && refreshes.incrementAndGet() == 1 -> {
                    received.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    MockResponse.Builder().body("""{"access_token":"fresh","refresh_token":"successor","expires_at":4102444800}""").build()
                }
                request.headers["Authorization"] == "Bearer fresh" -> MockResponse.Builder().body("{}").build()
                else -> MockResponse.Builder().code(401).body("unauthorized").build()
            }
        }
        val first = scope.async { session.http.accessToken(force = true) }
        try {
            assertThat(received.await(10, TimeUnit.SECONDS)).isTrue()
            first.cancel()
            withTimeout(5_000) { first.join() }
            assertThat(first.isCancelled).isTrue()
            release.countDown()
            val followup = runCatching { withTimeout(5_000) { other.http.getJson("api/test") } }
            assertThat(store.load().tokens[session.profile.id]?.refreshToken).isEqualTo("successor")
            assertThat(followup.getOrThrow().toString()).isEqualTo("{}")
            assertThat(refreshes.get()).isEqualTo(1)
        } finally { release.countDown(); first.cancelAndJoin() }
    }

    @Test fun `retry-after zero does not replay a rotating refresh`() = runBlocking<Unit> {
        val (store, session) = session()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (refreshes.incrementAndGet() == 1) {
                    MockResponse.Builder().code(503).addHeader("Retry-After", "0").body("unavailable").build()
                } else MockResponse.Builder().code(401).body("expired").build()
        }
        val error = runCatching { session.http.accessToken(force = true) }.exceptionOrNull()
        assertThat(error).isInstanceOf(HermesException::class.java)
        assertThat((error as HermesException).status).isEqualTo(503)
        assertThat(store.load().tokens[session.profile.id]?.refreshToken).isEqualTo("refresh")
        assertThat(refreshes.get()).isEqualTo(1)
    }

    @Test fun `a waiting refresh cannot downgrade to anonymous after rejection`() = runBlocking<Unit> {
        var current: Tokens? = Tokens("access", "refresh", 1)
        val waiting = CompletableDeferred<Unit>()
        val reads = AtomicInteger()
        val http = HermesHttp(
            base = server.url("/"), client = client,
            tokens = {
                if (reads.incrementAndGet() == 3) waiting.complete(Unit)
                current
            },
            saveTokens = { current = it }, strings = AppStrings(app.resources), refreshScope = scope,
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                refreshes.incrementAndGet()
                received.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                return MockResponse.Builder().code(401).body("expired").build()
            }
        }
        val first = scope.async { http.accessToken() }
        try {
            assertThat(received.await(10, TimeUnit.SECONDS)).isTrue()
            first.cancelAndJoin()
            val second = async(start = CoroutineStart.UNDISPATCHED) { runCatching { http.accessToken() } }
            withTimeout(5_000) { waiting.await() }
            release.countDown()
            assertThat(withTimeout(5_000) { second.await() }.exceptionOrNull()).isInstanceOf(SignInRequiredException::class.java)
            assertThat(refreshes.get()).isEqualTo(1)
        } finally { release.countDown(); first.cancelAndJoin() }
    }

    @Test fun `revocation before refresh does not retry anonymously`() = runBlocking<Unit> {
        val reads = AtomicInteger()
        val http = HermesHttp(server.url("/"), client, tokens = {
            if (reads.incrementAndGet() <= 2) Tokens("access") else null
        }, strings = AppStrings(app.resources))
        val error = runCatching { http.getJson("api/test") }.exceptionOrNull()
        assertThat(server.requestCount).isEqualTo(1)
        assertThat(error).isInstanceOf(SignInRequiredException::class.java)
    }

    @Test fun `a redirect target that never received the bearer cannot revoke it`() = runBlocking<Unit> {
        val (store, session) = session()
        MockWebServer().use { target ->
            target.start()
            target.enqueue(MockResponse.Builder().code(401).build())
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = when {
                    request.url.encodedPath.endsWith("/refresh") ->
                        MockResponse.Builder().body("""{"access_token":"fresh","expires_at":4102444800}""").build()
                    gets.incrementAndGet() == 1 -> MockResponse.Builder().code(401).build()
                    else -> MockResponse.Builder().code(302).addHeader("Location", target.url("/").toString()).build()
                }
            }
            val error = runCatching { session.http.getJson("api/test") }.exceptionOrNull()
            assertThat(target.takeRequest(5, TimeUnit.SECONDS)?.headers?.get("Authorization")).isNull()
            assertThat(target.requestCount).isEqualTo(1)
            assertThat(store.load().tokens[session.profile.id]?.accessToken).isEqualTo("fresh")
            assertThat(error).isInstanceOf(IOException::class.java)
            assertThat(error).isNotInstanceOf(SignInRequiredException::class.java)
        }
    }

    @Test fun `refresh does not forward a rotating credential to a redirect target`() = runBlocking<Unit> {
        val (store, session) = session()
        MockWebServer().use { target ->
            target.start()
            target.enqueue(MockResponse.Builder().code(401).build())
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse.Builder()
                    .code(307).addHeader("Location", target.url("/").toString()).build()
            }
            val error = runCatching { session.http.accessToken(force = true) }.exceptionOrNull()
            assertThat(target.requestCount).isEqualTo(0)
            assertThat(error).isInstanceOf(IOException::class.java)
            assertThat(store.load().tokens[session.profile.id]?.accessToken).isEqualTo("access")
        }
    }

    @Test fun `L3 retired 401 closes its body and sends no refresh or retry`() = runBlocking<Unit> {
        hold401 = true
        val (store, session) = session()
        val owner = session.owner()
        val request = scope.async { runCatching { session.http.getJson(owner, "api/test") } }
        try {
            assertThat(received.await(10, TimeUnit.SECONDS)).isTrue()
            store.setTokens(owner.profileId, Tokens("replacement"))
            release.countDown()
            val error = withTimeout(10_000) { request.await() }.exceptionOrNull()
            assertThat(error).isInstanceOf(SignInRequiredException::class.java)
            assertThat(gets.get()).isEqualTo(1)
            assertThat(refreshes.get()).isEqualTo(0)
            assertThat(bodyClosed.get()).isTrue()
        } finally { release.countDown(); request.cancelAndJoin() }
    }
    @Test fun `L3 cancelled post401 credential decision closes its response`() = runBlocking<Unit> {
        val reads = AtomicInteger()
        val cancellation = CancellationException("credential decision cancelled")
        val http = HermesHttp(server.url("/"), client, tokens = { if (reads.incrementAndGet() == 2) throw cancellation else Tokens("access") }, strings = AppStrings(app.resources))
        val error = runCatching { http.getJson("api/test") }.exceptionOrNull()
        assertThat(error).isInstanceOf(CancellationException::class.java)
        assertThat(gets.get()).isEqualTo(1)
        assertThat(bodyClosed.get()).isTrue()
    }
    @Test fun `L3 returned anonymous 401 remains caller owned until closed`() = runBlocking<Unit> {
        val http = HermesHttp(server.url("/"), client, tokens = { null }, strings = AppStrings(app.resources))
        val response = http.execute { url(server.url("/api/test")) }
        try { assertThat(response.code).isEqualTo(401); assertThat(bodyClosed.get()).isFalse() } finally { response.close() }
        assertThat(bodyClosed.get()).isTrue()
    }
    @Test fun `L3 current 401 closes first body refreshes and returns retry response`() = runBlocking<Unit> {
        val (_, session) = session()
        val answer = session.http.getJson(session.owner(), "api/test")
        assertThat(answer.toString()).isEqualTo("""{"ok":true}""")
        assertThat(bodyClosed.get()).isTrue()
        assertThat(refreshes.get()).isEqualTo(1)
        assertThat(gets.get()).isEqualTo(2)
    }

    @Test fun `stale retry 401 leaves the newer credential usable without replaying the POST`() = runBlocking<Unit> {
        val (store, session) = session()
        val owner = session.owner()
        val retried = CountDownLatch(1)
        val posts = CopyOnWriteArrayList<Pair<String?, String?>>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val bearer = request.headers["Authorization"]
                return when (request.url.encodedPath) {
                    "/auth/native/refresh" -> {
                        val version = refreshes.incrementAndGet()
                        MockResponse.Builder().body("""{"access_token":"v$version","refresh_token":"r$version","expires_at":4102444800}""").build()
                    }
                    "/api/slow" -> {
                        posts += request.method to bearer
                        if (bearer == "Bearer v1") {
                            retried.countDown()
                            check(release.await(10, TimeUnit.SECONDS)) { "Retry 401 gate not released" }
                        }
                        MockResponse.Builder().code(401).body("unauthorized").build()
                    }
                    "/api/system/stats" -> if (bearer == "Bearer v2") MockResponse.Builder().body("{}").build()
                        else MockResponse.Builder().code(401).build()
                    else -> MockResponse.Builder().code(404).build()
                }
            }
        }
        val request = scope.async { runCatching { session.http.postJsonOnce("api/slow") } }
        try {
            assertThat(retried.await(10, TimeUnit.SECONDS)).isTrue()
            val otherSession = ServerSession(session.profile, client, store, AppStrings(app.resources))
            assertThat(withTimeout(10_000) { otherSession.probe(owner) }).isTrue()
            val latest = Tokens("v2", "r2", 4102444800, "native")
            assertThat(store.load().tokens[owner.profileId]).isEqualTo(latest)

            release.countDown()
            val error = withTimeout(10_000) { request.await() }.exceptionOrNull()
            assertThat(error).isInstanceOf(IOException::class.java)
            assertThat(error).isNotInstanceOf(SignInRequiredException::class.java)
            assertThat((error as? HermesException)?.status).isNotEqualTo(401)
            assertThat(posts).containsExactly("POST" to "Bearer access", "POST" to "Bearer v1").inOrder()
            assertThat(refreshes.get()).isEqualTo(2)
            assertThat((store.loadDurable() as Persisted.Known).state.tokens[owner.profileId]).isEqualTo(latest)
            assertThat(session.owner()).isEqualTo(owner)
            assertThat(session.revoked(owner)).isFalse()
            assertThat(withTimeout(10_000) { session.probe(owner) }).isTrue()
        } finally { release.countDown(); request.cancelAndJoin() }
    }

    @Test fun `retry 401 for the current bearer still clears credentials and requires sign-in`() = runBlocking<Unit> {
        val (store, session) = session()
        val owner = session.owner()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/auth/native/refresh" -> MockResponse.Builder().body("""{"access_token":"v1","expires_at":4102444800}""").build()
                else -> MockResponse.Builder().code(401).body("unauthorized").build()
            }
        }
        val error = withTimeout(10_000) { runCatching { session.http.getJson(owner, "api/test") } }.exceptionOrNull()
        assertThat(error).isInstanceOf(SignInRequiredException::class.java)
        assertThat(server.requestCount).isEqualTo(3)
        assertThat((store.loadDurable() as Persisted.Known).state.tokens[owner.profileId]).isNull()
        assertThat(session.owner()).isEqualTo(owner)
        assertThat(session.revoked(owner)).isTrue()
    }
}
