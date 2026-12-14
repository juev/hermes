package org.evsyukov.hermes.data.remote

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.evsyukov.hermes.AppStrings
import org.evsyukov.hermes.chat.transcriptOf
import org.evsyukov.hermes.data.cache.CacheDatabase
import org.evsyukov.hermes.data.cache.ResponseCache
import org.evsyukov.hermes.data.remote.FakeHistory.Companion.answer
import org.evsyukov.hermes.data.remote.FakeHistory.Companion.user
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.IOException

/**
 * The recent page and older pages of `GET /api/sessions/{id}/messages`, as the dashboard's
 * `order=latest` paging answers them: [FakeHistory] counts [offset] and [limit] back from the
 * newest row and answers the page oldest first.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class HistoryPagingTest {
    private val server = MockWebServer()
    private val history = FakeHistory()
    private lateinit var reads: SpyReads
    private lateinit var api: ChatApi

    @Before
    fun setUp() {
        server.dispatcher = history
        server.start()
        val http = HermesHttp(
            server.url("/"),
            OkHttpClient(),
            tokens = { null },
            saveTokens = {},
            strings = AppStrings(ApplicationProvider.getApplicationContext<Application>().resources),
        )
        reads = SpyReads(NetworkReads(http, null, ""))
        api = ChatApi(http, reads)
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun `compression copies keep their place without conflating identical sends or receipts`() = runBlocking<Unit> {
        fun prompt(id: Int, uid: String) =
            """{"id":$id,"message_uid":"$uid","role":"user","content":"same","timestamp":1}"""
        fun reply(id: Int, uid: String) =
            """{"id":$id,"message_uid":"$uid","role":"assistant","content":"ok","timestamp":$id}"""
        history.rows["s"] = listOf(prompt(1, "first"), reply(2, "first-reply"), prompt(3, "second"), reply(4, "second-reply"))
        val saved = api.recentHistory("s")
        history.rows["s"] = listOf(prompt(5, "first"), reply(6, "second-reply"), user(7, 7.0, "same"), user(8, 8.0, "same"))
        val merged = api.recentHistory("s").including(saved)

        assertThat(transcriptOf(merged.rows).map { it.key }).containsExactly("u5", "a2", "u3", "a6", "u7", "u8").inOrder()
        assertThat(merged.receiptRows.map { it.rowId }).containsExactly(5L, 6L, 7L, 8L).inOrder()
    }

    /** [count] alternating user and assistant rows from [first], a second apart, oldest first. */
    private fun rows(count: Int, first: Long = 1L, from: Double = 1.0): List<String> =
        (0 until count).map { i ->
            if (i % 2 == 0) user(first + i, from + i, "question ${first + i}")
            else answer(first + i, from + i, "answer ${first + i}")
        }

    private fun ids(page: HistoryPage) = page.rows.map { it.rowId }

    @Test
    fun `the recent page is the newest fifty rows, oldest first and kept`() = runBlocking<Unit> {
        history.rows["s"] = rows(120)

        val page = api.recentHistory("s")

        assertThat(ids(page)).isEqualTo((71L..120L).toList())
        assertThat(page.receiptRows).isEqualTo(page.rows)
        assertThat(page.hasEarlier).isTrue()
        assertThat(reads.keptReads).isEqualTo(1)
        assertThat(reads.freshReads).isEqualTo(0)
        val request = history.historyRequests.single()
        assertThat(request).contains("limit=50")
        assertThat(request).contains("order=latest")
        assertThat(request).doesNotContain("offset=")
    }

    @Test
    fun `an earlier page asks inside the shown rows and joins under them`() = runBlocking<Unit> {
        history.rows["s"] = rows(120)
        val recent = api.recentHistory("s")

        val earlier = api.earlierHistory("s", recent)

        assertThat(ids(earlier)).isEqualTo((21L..120L).toList())
        assertThat(earlier.receiptRows.map { it.rowId }).isEqualTo((21L..120L).toList())
        assertThat(earlier.hasEarlier).isTrue()
        assertThat(reads.keptReads).isEqualTo(1)
        assertThat(reads.freshReads).isEqualTo(1)
        val request = history.historyRequests[1]
        assertThat(request).contains("limit=51")
        assertThat(request).contains("offset=49")
        assertThat(request).contains("order=latest")
    }

    @Test
    fun `rows added above the page do not shift or duplicate the earlier rows`() = runBlocking<Unit> {
        history.rows["s"] = rows(120)
        val recent = api.recentHistory("s")
        history.rows["s"] = rows(125)

        val earlier = api.earlierHistory("s", recent)

        // The five rows that arrived after `recent` stay out of the joined page, and the anchor
        // keeps the join where it was instead of sliding back by five rows.
        assertThat(ids(earlier)).isEqualTo((26L..120L).toList())
        assertThat(earlier.rows.last().rowId).isEqualTo(120)
        assertThat(earlier.hasEarlier).isTrue()
    }

    @Test
    fun `the last page says there is nothing earlier and is left alone`() = runBlocking<Unit> {
        history.rows["s"] = rows(60)
        val recent = api.recentHistory("s")

        val earlier = api.earlierHistory("s", recent)

        assertThat(ids(earlier)).isEqualTo((1L..60L).toList())
        assertThat(earlier.hasEarlier).isFalse()
        val asked = history.historyRequests.size
        assertThat(api.earlierHistory("s", earlier)).isEqualTo(earlier)
        assertThat(history.historyRequests).hasSize(asked)
    }

    @Test
    fun `a full single page has nothing earlier after one short answer`() = runBlocking<Unit> {
        history.rows["s"] = rows(50)
        val recent = api.recentHistory("s")
        assertThat(recent.hasEarlier).isTrue()

        val earlier = api.earlierHistory("s", recent)

        assertThat(ids(earlier)).isEqualTo((1L..50L).toList())
        assertThat(earlier.hasEarlier).isFalse()
        assertThat(history.historyRequests).hasSize(2)
    }

    @Test
    fun `an anchor that vanished fails instead of joining a shifted page`() = runBlocking<Unit> {
        history.rows["s"] = rows(120)
        val recent = api.recentHistory("s")
        history.rows["s"] = rows(120).toMutableList().also { it.removeAt(70) } // row 71, the anchor

        assertThrows(IOException::class.java) {
            runBlocking { api.earlierHistory("s", recent) }
        }
        assertThat(history.historyRequests).hasSize(2)
    }

    @Test
    fun `without a stable row id the page is not guessed`() = runBlocking<Unit> {
        val anchorless = HistoryPage(
            rows = listOf(ChatApi.message(HermesJson.parseToJsonElement("""{"role":"user","content":"old"}""").jsonObject)),
            session = "s",
            profile = null,
            hasEarlier = true,
        )

        assertThrows(IOException::class.java) {
            runBlocking { api.earlierHistory("s", anchorless) }
        }
        assertThat(history.historyRequests).isEmpty()
    }

    @Test
    fun `only fresh rows join the receipts, cached-only rows never do`() = runBlocking<Unit> {
        history.rows["s"] = rows(120)
        val recent = api.recentHistory("s")
        // The controller keeps receipts for the rows the network answered; pretend only the newest
        // row of the snapshot is one, as a page restored from the phone's cache would have none.
        val cachedOnly = recent.copy(receiptRows = recent.rows.takeLast(1))

        val earlier = api.earlierHistory("s", cachedOnly)

        assertThat(ids(earlier)).isEqualTo((21L..120L).toList())
        assertThat(earlier.receiptRows.map { it.rowId }).isEqualTo((21L..70L).toList() + 120L)
        assertThat(earlier.receiptRows.map { it.rowId }).doesNotContain(71L)
    }

    @Test
    fun `a late UID prefix leaves a gap until the intervening page lands`() = runBlocking<Unit> {
        fun window(ids: IntRange) = ids.map { id ->
            user(id.toLong(), id.toDouble(), "same").dropLast(1) + ""","message_uid":"m$id"}"""
        }
        server.dispatcher = Answers(page(window(101..150)), page(window(1..49)), page(window(1..150)))
        val tail = api.recentHistory("s")
        val late = api.recentHistory("s").including(tail)
        assertThat(late.hasEarlier).isTrue()
        assertThat(ids(late)).containsExactlyElementsIn((1L..49L).toList() + (101L..150L)).inOrder()
        assertThat(tail.including(late).hasEarlier).isTrue()
        val complete = api.history("s").including(late)
        assertThat(ids(complete)).containsExactlyElementsIn(1L..150L).inOrder()
    }

    @Test
    fun `a fully copied legacy tail needs no surviving physical id`() = runBlocking<Unit> {
        val legacy = rows(50, first = 101L)
        val display = (1..150).map { i ->
            val id = if (i <= 100) i else i + 100
            user(id.toLong(), i.toDouble(), "same").dropLast(1) + ""","message_uid":"m$i","compacted":${i <= 100}}"""
        }
        server.dispatcher = Answers(
            page(legacy), page(display.takeLast(50)), page(display.subList(50, 101)),
            page(display.take(51)).dropLast(1) + ""","pagination":{"has_more":false}}""",
        )
        val old = api.recentHistory("s")
        val recent = api.recentHistory("s")
        val complete = api.earlierHistory("s", api.earlierHistory("s", recent))
        val repaired = complete.including(recent.including(old))
        assertThat(ids(repaired)).containsExactlyElementsIn((1L..100L).toList() + (201L..250L)).inOrder()
        assertThat(ids(old.including(repaired))).isEqualTo(ids(repaired))
    }

    @Test
    fun `a full page with the first anchor can explicitly end history`() = runBlocking<Unit> {
        server.dispatcher = Answers(page(rows(50)), page(rows(51)).dropLast(1) + ""","pagination":{"has_more":false}}""")
        val page = api.earlierHistory("s", api.recentHistory("s"))
        assertThat(page.hasEarlier).isFalse()
        assertThat(ids(page)).isEqualTo((1L..50L).toList())
    }

    @Test
    fun `a previous page of another session is not joined`() = runBlocking<Unit> {
        val all = rows(120)
        server.dispatcher = Answers(
            page(all.subList(70, 120), session = "one", profile = "p"),
            page(all.subList(20, 71), session = "two", profile = "p"),
        )
        val recent = api.recentHistory("s")

        val error = assertThrows(IOException::class.java) {
            runBlocking { api.earlierHistory("s", recent) }
        }
        assertThat(error.message).contains("changed while paging")
    }

    @Test
    fun `a previous page of another profile is not joined`() = runBlocking<Unit> {
        val all = rows(120)
        server.dispatcher = Answers(
            page(all.subList(70, 120), session = "s", profile = "p"),
            page(all.subList(20, 71), session = "s", profile = "q"),
        )
        val recent = api.recentHistory("s")

        assertThrows(IOException::class.java) {
            runBlocking { api.earlierHistory("s", recent) }
        }
    }

    @Test
    fun `an older server that answers data instead of messages still pages`() = runBlocking<Unit> {
        val all = rows(70)
        server.dispatcher = Answers(
            page(all.subList(20, 70), key = "data"),
            page(all.subList(0, 21), key = "data"),
        )

        val recent = api.recentHistory("s")
        val earlier = api.earlierHistory("s", recent)

        assertThat(ids(recent)).isEqualTo((21L..70L).toList())
        assertThat(ids(earlier)).isEqualTo((1L..70L).toList())
        assertThat(earlier.hasEarlier).isFalse()
        assertThat(earlier.session).isNull()
        assertThat(earlier.profile).isNull()
    }

    @Test
    fun `a kept recent page opens offline without receipts`() = runBlocking<Unit> {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(context, CacheDatabase::class.java).allowMainThreadQueries().build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val cache = ResponseCache(db.responses(), scope, { Long.MAX_VALUE })
            val http = HermesHttp(
                server.url("/"),
                OkHttpClient(),
                tokens = { null },
                saveTokens = {},
                strings = AppStrings(context.resources),
            )
            val network = NetworkReads(http, cache, "home")
            val cachedApi = ChatApi(http, network, CachedReads(cache, "home"))
            history.rows["s"] = rows(60)
            val online = cachedApi.recentHistory("s")
            val key = cacheKey("api/sessions/s/messages", mapOf("limit" to 50, "order" to "latest", "inline_images" to false, "include_compacted" to true))
            withTimeout(5_000) { while (cache.read("home", key) == null) delay(20) }

            val offline = cachedApi.cached!!.recentHistory("s")

            assertThat(ids(offline)).isEqualTo(ids(online))
            assertThat(offline.hasEarlier).isTrue()
            assertThat(offline.receiptRows).isEmpty()
        } finally {
            scope.cancel()
            db.close()
        }
    }

    private fun page(rows: List<String>, session: String? = null, profile: String? = null, key: String = "messages"): String =
        buildString {
            append('{')
            if (session != null) append("\"session_id\":\"$session\",")
            if (profile != null) append("\"profile\":\"$profile\",")
            append("\"$key\":[${rows.joinToString(",")}]}")
        }

    /** Answers the queued bodies in order, whatever the request asks. */
    private class Answers(vararg bodies: String) : Dispatcher() {
        private val queued = bodies.toMutableList()

        override fun dispatch(request: RecordedRequest): MockResponse {
            val body = queued.removeAt(0)
            return MockResponse.Builder().addHeader("Content-Type", "application/json").body(body).build()
        }
    }

    /** Counts which reads the API uses, so a cached path cannot pass for a fresh one. */
    private class SpyReads(private val inner: Reads) : Reads {
        var keptReads = 0
        var freshReads = 0

        override suspend fun kept(path: String, query: Map<String, Any?>): JsonElement {
            keptReads++
            return inner.kept(path, query)
        }

        override suspend fun fresh(path: String, query: Map<String, Any?>): JsonElement {
            freshReads++
            return inner.fresh(path, query)
        }
    }
}
