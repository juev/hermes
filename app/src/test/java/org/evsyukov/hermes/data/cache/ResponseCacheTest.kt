package org.evsyukov.hermes.data.cache

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.evsyukov.hermes.chat.ChatItem
import org.evsyukov.hermes.chat.transcriptOf
import org.evsyukov.hermes.data.remote.ChatSummary
import org.evsyukov.hermes.data.remote.HistoryPage
import org.evsyukov.hermes.data.remote.StoredMessage
import org.evsyukov.hermes.data.remote.processBatch
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class ResponseCacheTest {
    private val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Application>(), CacheDatabase::class.java)
        .allowMainThreadQueries()
        .build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var limit: Long? = 1_000L
    private var clock = 0L
    private val cache = ResponseCache(db.responses(), scope, { limit }, { ++clock })

    @After
    fun tearDown() {
        scope.cancel()
        db.close()
    }

    @Test
    fun `reading anchors stay separate from the sidebar and other profiles and chats`() = runBlocking {
        val first = "history:old:[false]:s1"
        val second = "history:old:[false]:s2"
        val fresh = "history:new:[false]:s1"
        val mark = ReadingPosition("a24", 37)
        cache.savePosition("home", first, mark)
        assertThat(cache.position("work", first)).isNull()
        assertThat(cache.position("home", second)).isNull()
        assertThat(cache.position("home", fresh)).isNull()
        assertThat(cache.savedChats("home", "history:old:[false]:")).isEmpty()
        cache.savePosition("work", first, mark)
        cache.savePosition("home", fresh, mark)
        cache.clear()
        assertThat(cache.position("home", first)).isEqualTo(mark)
        cache.forgetRetiredHistory("home", "old")
        assertThat(cache.position("home", first)).isNull()
        assertThat(cache.position("work", first)).isEqualTo(mark)
        assertThat(cache.position("home", fresh)).isEqualTo(mark)
        cache.savePosition("home", fresh, null)
        assertThat(cache.position("home", fresh)).isNull()
    }

    @Test
    fun `old saved process batches disappear offline without losing paging anchors`() = runBlocking {
        val summary = ChatSummary("s", "Chat", "", "", null, 0.0, 0.0, 2, false, false, false)
        val old = StoredMessage(1, "user", processBatch, null, emptyList(), null, null, 1.0, false, emptyList())
        val rows = listOf(old, old.copy(rowId = 2, role = "assistant", text = "Done"))
        cache.save("home", "history:s", summary, HistoryPage(rows, "s", null, hasEarlier = true))

        val page = cache.saved("home", "history:s")!!.second
        assertThat(page.rows.map { it.rowId }).containsExactly(1L, 2L).inOrder()
        assertThat(page.hasEarlier).isTrue()
        assertThat(page.rows.first().hidden).isTrue()
        val oldMark = ReadingPosition("u1", 500)
        val recent = page.copy(rows = page.rows.drop(1))
        assertThat(oldMark.onPage(recent)).isEqualTo(oldMark)
        assertThat(transcriptOf(recent.rows)).isEqualTo(transcriptOf(page.rows))
        assertThat(oldMark.onPage(page)).isEqualTo(ReadingPosition("a2", 0))
        assertThat((transcriptOf(page.rows).single() as ChatItem.Assistant).text).isEqualTo("Done")
    }

    @Test
    fun `old saved task snapshots disappear offline without losing paging anchors`() = runBlocking {
        val summary = ChatSummary("s", "Chat", "", "", null, 0.0, 0.0, 2, false, false, false)
        val snapshot = "[Your active task list was preserved across context compression]\n- [ ] next. Check (pending)"
        val old = StoredMessage(1, "user", snapshot, null, emptyList(), null, null, 1.0, false, emptyList())
        val rows = listOf(old, old.copy(rowId = 2, text = "hello\n\n$snapshot"))
        cache.save("home", "history:s", summary, HistoryPage(rows, "s", null, hasEarlier = true))

        val page = cache.saved("home", "history:s")!!.second
        assertThat(page.rows.map { it.rowId }).containsExactly(1L, 2L).inOrder()
        assertThat(page.hasEarlier).isTrue()
        assertThat(page.receiptRows).isEmpty()
        assertThat(page.rows.first().hidden).isTrue()
        assertThat((transcriptOf(page.rows).single() as ChatItem.User).text).isEqualTo("hello")
    }

    @Test
    fun `a response reads back as it was written, also one larger than a row of the database`() = runBlocking {
        limit = 10_000_000
        val big = "абв".repeat(400_000)
        cache.write("home", "api/sessions/1/messages", big)
        cache.write("home", "api/status", "{}")

        assertThat(cache.read("home", "api/sessions/1/messages")).isEqualTo(big)
        assertThat(cache.read("home", "api/status")).isEqualTo("{}")
        assertThat(cache.read("home", "api/missing")).isNull()
        assertThat(cache.read("work", "api/status")).isNull()
    }

    @Test
    fun `writing again replaces the response and its size`() = runBlocking {
        cache.write("home", "a", "x".repeat(300))
        cache.write("home", "a", "y")

        assertThat(cache.read("home", "a")).isEqualTo("y")
        assertThat(cache.size()).isEqualTo(1)
    }

    @Test
    fun `over the limit the least recently used responses go first, and a read counts as use`() = runBlocking {
        cache.write("home", "a", "x".repeat(400))
        cache.write("home", "b", "x".repeat(400))
        cache.read("home", "a")
        cache.write("home", "c", "x".repeat(400))

        assertThat(cache.read("home", "b")).isNull()
        assertThat(cache.read("home", "a")).isNotNull()
        assertThat(cache.read("home", "c")).isNotNull()
        assertThat(cache.size()).isAtMost(limit!!)
    }

    @Test
    fun `an emoji on the border of two parts reads back whole`() = runBlocking {
        limit = 10_000_000
        val body = "x".repeat(256 * 1024 - 1) + "\uD83D\uDE00" + "y"
        cache.write("home", "a", body)

        assertThat(cache.read("home", "a")).isEqualTo(body)
    }

    @Test
    fun `nothing is evicted while the limit is not read yet`() = runBlocking {
        limit = null
        cache.write("home", "a", "x".repeat(4_000))
        cache.trim()

        assertThat(cache.read("home", "a")).isNotNull()
    }

    @Test
    fun `a lowered limit takes effect on trim`() = runBlocking {
        cache.write("home", "a", "x".repeat(400))
        cache.write("home", "b", "x".repeat(400))
        limit = 500
        cache.trim()

        assertThat(cache.read("home", "a")).isNull()
        assertThat(cache.read("home", "b")).isNotNull()
    }

    @Test
    fun `forget and drop remove the responses of one server only`() = runBlocking {
        cache.write("home", "api/sessions/1", "{}")
        cache.write("home", "api/sessions/1/messages?limit=500", "{}")
        cache.write("home", "api/sessions/10", "{}")
        cache.write("work", "api/sessions/1", "{}")
        cache.forget("home", "api/sessions/1/")
        cache.drop("home", "api/sessions/1")

        assertThat(cache.read("home", "api/sessions/1/messages?limit=500")).isNull()
        assertThat(cache.read("home", "api/sessions/1")).isNull()
        assertThat(cache.read("home", "api/sessions/10")).isNotNull()
        // The prefix is taken literally: `_` and `%` match only themselves.
        cache.write("home", "api/x_y", "{}")
        cache.forget("home", "api/x%")
        assertThat(cache.read("home", "api/x_y")).isNotNull()
        assertThat(cache.read("work", "api/sessions/1")).isNotNull()
    }

    @Test
    fun `forget without a prefix drops the whole server`() = runBlocking {
        cache.write("home", "a", "{}")
        cache.write("work", "a", "{}")
        cache.forget("home")

        assertThat(cache.read("home", "a")).isNull()
        assertThat(cache.read("work", "a")).isNotNull()
    }

    @Test
    fun `clear empties the cache`() = runBlocking {
        cache.write("home", "a", "{}")
        cache.clear()

        assertThat(cache.size()).isEqualTo(0)
        assertThat(cache.read("home", "a")).isNull()
    }
}
