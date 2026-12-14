package org.evsyukov.hermes.background

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeout
import org.evsyukov.hermes.testing.ChatTestResources
import org.evsyukov.hermes.testing.FixtureCleanup
import org.evsyukov.hermes.data.server.NativeResult
import org.evsyukov.hermes.data.remote.SignInRequiredException
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.evsyukov.hermes.AppStrings
import org.evsyukov.hermes.R
import org.evsyukov.hermes.data.auth.TokenCipher
import org.evsyukov.hermes.data.remote.FakeHistory
import org.evsyukov.hermes.data.remote.FakeHistory.Companion.answer
import org.evsyukov.hermes.data.remote.FakeHistory.Companion.call
import org.evsyukov.hermes.data.remote.FakeHistory.Companion.reasoning
import org.evsyukov.hermes.data.remote.FakeHistory.Companion.result
import org.evsyukov.hermes.data.remote.FakeHistory.Companion.session
import org.evsyukov.hermes.data.remote.FakeHistory.Companion.user
import org.evsyukov.hermes.data.server.ServerProfile
import org.evsyukov.hermes.data.server.ServerSession
import org.evsyukov.hermes.data.server.ServerStore
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class ActivityCheckTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val owned = SupervisorJob()
    private val scope = CoroutineScope(owned + Dispatchers.IO)
    private val resources = ChatTestResources()
    private val server = MockWebServer()
    private val history = FakeHistory()
    private val check = ActivityCheck(context)
    private val announced = CopyOnWriteArrayList<Pair<String, String>>()
    private lateinit var session: ServerSession
    private lateinit var store: ServerStore

    @Before
    fun setUp() {
        server.dispatcher = history
        server.start()
        // The mark of the last check is kept per server; each test has a server of its own.
        val profile = ServerProfile("check-${UUID.randomUUID()}", "Home", server.url("/").toString())
        store = resources.store(context, PlainCipher, scope, profile)
        session = ServerSession(profile, OkHttpClient(), store, AppStrings(context.resources))
        runBlocking { check.markSeen(session, now = 100.0) }
    }

    @After
    fun tearDown() {
        resources.finish(owned, listOf("close activity wire" to { server.close() }))
    }

    private suspend fun run(visibleChat: String? = null, check: ActivityCheck = this.check) =
        check.run(session, { id, _, text, _ -> announced += id to text }, visibleChat)

    /**
     * A chat answered at 120 and one whose history fails, answered at 130; [failingFirst] puts the
     * failing chat first in the list, as the newer activity.
     */
    private fun answeredAndFailing(failingFirst: Boolean) {
        val readable = session("readable", lastActive = if (failingFirst) 120.0 else 140.0)
        history.rows["readable"] = listOf(user(1, 110.0, "question"), answer(2, 120.0, "the readable answer")) +
            if (failingFirst) emptyList() else listOf(call(3, 135.0, "c1"), result(4, 140.0, "c1"))
        val failing = session("failing", lastActive = 130.0)
        history.rows["failing"] = listOf(user(1, 125.0, "question"), answer(2, 130.0, "the late answer"))
        history.failing += "failing"
        history.sessions += if (failingFirst) listOf(failing, readable) else listOf(readable, failing)
    }

    private fun failingHistoryHoldsBackNothing(failingFirst: Boolean) = runBlocking<Unit> {
        answeredAndFailing(failingFirst)

        run()
        assertThat(announced).containsExactly("readable" to "the readable answer")

        // The history still fails; the process is started again since.
        run(check = ActivityCheck(context))
        assertThat(announced).containsExactly("readable" to "the readable answer")

        history.failing.clear()
        run(check = ActivityCheck(context))
        assertThat(announced).containsExactly("readable" to "the readable answer", "failing" to "the late answer").inOrder()

        history.sessions += session("later", lastActive = 150.0)
        history.rows["later"] = listOf(user(1, 145.0, "question"), answer(2, 150.0, "a later answer"))
        run()
        run()
        assertThat(announced).containsExactly(
            "readable" to "the readable answer", "failing" to "the late answer", "later" to "a later answer",
        ).inOrder()
    }

    @Test
    fun `a history that fails holds back no other answer, and is announced once it reads, when it is the newer chat`() =
        failingHistoryHoldsBackNothing(failingFirst = true)

    @Test
    fun `a history that fails holds back no other answer, and is announced once it reads, when it is the older chat`() =
        failingHistoryHoldsBackNothing(failingFirst = false)

    @Test
    fun `a local check announces ordinary replies but not standalone runs`() = runBlocking<Unit> {
        history.sessions += listOf(
            session("normal", lastActive = 120.0, source = "android"),
            session("oneshot", lastActive = 121.0, source = "oneshot"),
            session("cli", lastActive = 122.0, source = "cli", extra = """, "created_source": "oneshot""""),
        )
        for ((id, timestamp) in listOf("normal" to 120.0, "oneshot" to 121.0, "cli" to 122.0)) {
            history.rows[id] = listOf(answer(1, timestamp, "reply from $id"))
        }

        run()
        run(check = ActivityCheck(context))

        assertThat(announced).containsExactly("normal" to "reply from normal")
    }

    @Test
    fun `untitled chats never show a hidden first message above the visible reply`() = runBlocking<Unit> {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = shadowOf(context.getSystemService(NotificationManager::class.java))
        val notifications = Notifications(context)
        val sources = listOf("android", "telegram")
        for (id in sources) {
            history.sessions += """{"id":"$id","source":"$id","preview":"[System: internal note]","last_active":120,"message_count":2}"""
            history.rows[id] = listOf(
                user(1, 110.0, "[System: internal note]"),
                """{"id":2,"role":"assistant","content":"[internal]","display_content":"[OK] **Ready**","timestamp":120}""",
            )
        }

        check.run(session, { id, title, text, own ->
            if (own) notifications.answer(id, title, text, error = false) else notifications.activity(id, title, text)
        }, null)

        for (id in sources) {
            val extras = manager.getNotification("chat", id.hashCode())!!.extras
            assertThat(extras.getCharSequence(Notification.EXTRA_TEXT).toString()).isEqualTo("[OK] Ready")
            assertThat(extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()).isEqualTo("[OK] Ready")
            assertThat(extras.getCharSequence(Notification.EXTRA_TITLE).toString()).isEqualTo(context.getString(R.string.common_new_chat))
        }
    }

    @Test
    fun `silent replies neither notify nor replace a visible reply or attachment`() = runBlocking<Unit> {
        history.sessions += session("silent", lastActive = 140.0)
        history.rows["silent"] = listOf(answer(1, 140.0, " [SILENT] "))
        history.sessions += session("visible", lastActive = 130.0)
        history.rows["visible"] = listOf(answer(2, 120.0, "Keep [SILENT] here"), answer(3, 130.0, "[SILENT]"))
        history.sessions += session("marker", lastActive = 118.0)
        history.rows["marker"] = listOf(answer(4, 118.0, "\uE200cite\uE202turn0search1\uE201"))
        history.sessions += session("file", lastActive = 115.0)
        history.rows["file"] = listOf(answer(5, 115.0, "MEDIA:/files/report.pdf"))

        run()

        assertThat(announced).containsExactly(
            "visible" to "Keep [SILENT] here",
            "file" to context.getString(R.string.notify_new_message),
        )
    }

    @Test
    fun `a long link destination stays out of the notification preview`() = runBlocking<Unit> {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notifications = Notifications(context)
        history.sessions += session("link", lastActive = 120.0)
        history.rows["link"] = listOf(answer(1, 120.0, "[Report](https://example.org/${"a".repeat(500)}) ready"))

        check.run(session, { id, title, text, _ -> notifications.activity(id, title, text) }, null)

        val manager = shadowOf(context.getSystemService(NotificationManager::class.java))
        val extras = manager.getNotification("chat", "link".hashCode())!!.extras
        assertThat(extras.getCharSequence(Notification.EXTRA_TITLE).toString()).isEqualTo("Chat link")
        assertThat(extras.getCharSequence(Notification.EXTRA_TEXT).toString()).isEqualTo("Report ready")
        assertThat(extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()).isEqualTo("Report ready")
    }

    @Test
    fun `empty Markdown does not replace the previous visible notification`() = runBlocking<Unit> {
        history.sessions += session("quote", lastActive = 130.0)
        history.rows["quote"] = listOf(answer(1, 120.0, "Ready"), answer(2, 130.0, ">"))

        run()

        assertThat(announced).containsExactly("quote" to "Ready")
    }

    @Test
    fun `local history posts once per discovered reply without a push preview or plugin`() = runBlocking<Unit> {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = shadowOf(context.getSystemService(NotificationManager::class.java))
        val notifications = Notifications(context)
        val deliver: (String, String, String, Boolean) -> Unit = { id, title, text, own ->
            if (own) notifications.answer(id, title, text, error = false) else notifications.activity(id, title, text)
        }
        history.sessions += session("normal", lastActive = 120.0, source = "android", preview = "Not notification text")
        history.rows["normal"] = listOf(answer(1, 120.0, "Stored answer"))
        check.run(session, deliver, null)
        val posted = manager.getNotification("chat", "normal".hashCode())
        assertThat(posted).isNotNull()
        assertThat(shadowOf(posted!!).contentText.toString()).isEqualTo("Stored answer")

        notifications.cancelChat("normal")
        ActivityCheck(context).run(session, deliver, null)
        assertThat(manager.getNotification("chat", "normal".hashCode())).isNull()

        history.sessions[0] = session("normal", lastActive = 130.0, source = "android")
        history.rows["normal"] = history.rows.getValue("normal") + answer(2, 130.0, "Stored answer")
        check.run(session, deliver, null)
        assertThat(manager.getNotification("chat", "normal".hashCode())).isNotNull()
    }

    @Test
    fun `answers past the limit of one check are announced by the next, each once`() = runBlocking<Unit> {
        for (i in 1..7) {
            history.sessions += session("c$i", lastActive = 110.0 + i)
            history.rows["c$i"] = listOf(user(1, 105.0, "question"), answer(2, 110.0 + i, "answer $i"))
        }

        run()
        assertThat(announced).hasSize(5)

        run(check = ActivityCheck(context))
        run()
        assertThat(announced.map { it.first }).containsExactlyElementsIn((1..7).map { "c$it" })
    }

    /**
     * Thirty newer chats, without an answer, push the older ones out of the list of a check; a check
     * runs, then the newer chats go again.
     */
    private suspend fun pushedOutOfTheList() {
        val newer = (1..30).map { session("newer$it", lastActive = 200.0 + it) }
        for (i in 1..30) history.rows["newer$i"] = listOf(user(1, 200.0 + i, "a question"))
        history.sessions.addAll(0, newer.reversed())
        run(check = ActivityCheck(context))
        history.sessions.removeAll(newer.toSet())
    }

    @Test
    fun `a chat whose history failed is announced once it reads, even after newer chats pushed it out of a check`() = runBlocking<Unit> {
        history.sessions += session("healthy", lastActive = 130.0)
        history.rows["healthy"] = listOf(user(1, 125.0, "question"), answer(2, 130.0, "the healthy answer"))
        history.sessions += session("failing", lastActive = 120.0)
        history.rows["failing"] = listOf(user(1, 110.0, "question"), answer(2, 120.0, "the late answer"))
        history.failing += "failing"

        run()
        assertThat(announced).containsExactly("healthy" to "the healthy answer")

        pushedOutOfTheList()
        history.failing.clear()
        run(check = ActivityCheck(context))
        run()

        assertThat(announced).containsExactly("healthy" to "the healthy answer", "failing" to "the late answer").inOrder()
    }

    @Test
    fun `answers past the limit of a check are announced, even after newer chats pushed them out of the next`() = runBlocking<Unit> {
        for (i in 1..7) {
            history.sessions += session("c$i", lastActive = 110.0 + i)
            history.rows["c$i"] = listOf(user(1, 105.0, "question"), answer(2, 110.0 + i, "answer $i"))
        }

        run()
        assertThat(announced).hasSize(5)

        pushedOutOfTheList()
        run(check = ActivityCheck(context))
        run()

        assertThat(announced.map { it.first }).containsExactlyElementsIn((1..7).map { "c$it" })
    }

    @Test
    fun `a check under way does not take back the mark the app set meanwhile`() = runBlocking<Unit> {
        history.sessions += session("slow", lastActive = 130.0)
        history.rows["slow"] = listOf(user(1, 125.0, "question"), answer(2, 130.0, "the slow answer"))
        val hold = FakeHistory.Hold().also { history.held["slow"] = it }

        val checking = async(Dispatchers.IO) { run() }
        var seen: Deferred<Unit>? = null
        var primary: Throwable? = null
        try {
            assertThat(hold.arrived.await(10, TimeUnit.SECONDS)).isTrue()
            // Start the actual mark operation until it suspends on the held check's mutex.
            val marking = async(start = CoroutineStart.UNDISPATCHED) { check.markSeen(session, now = 200.0) }
            seen = marking
            assertThat(marking.isCompleted).isFalse()
            hold.release.countDown()
            withTimeout(10_000) { checking.await(); marking.await() }
        } catch (error: Throwable) {
            primary = error
            throw error
        } finally {
            try {
                FixtureCleanup().finish(
                    listOfNotNull(checking, seen),
                    listOf("release history" to { hold.release.countDown() }),
                    emptyList(),
                )
            } catch (cleanup: Throwable) {
                val first = primary
                if (first == null) throw cleanup else first.addSuppressed(cleanup)
            }
        }

        history.sessions += session("seen", lastActive = 150.0)
        history.rows["seen"] = listOf(user(1, 145.0, "question"), answer(2, 150.0, "an answer seen in the app"))
        run()

        assertThat(announced).containsExactly("slow" to "the slow answer")
    }

    @Test
    fun `reasoning, tools and the user's words after an old answer announce nothing, while a new answer elsewhere does`() = runBlocking<Unit> {
        history.sessions += session("working", lastActive = 150.0)
        history.rows["working"] = listOf(
            user(1, 80.0, "first question"), answer(2, 90.0, "the old answer"),
            user(3, 120.0, "next question"), reasoning(4, 125.0), call(5, 130.0, "c1"), result(6, 140.0, "c1"), reasoning(7, 150.0),
        )
        history.sessions += session("answered", lastActive = 130.0)
        history.rows["answered"] = listOf(user(1, 110.0, "hello"), answer(2, 130.0, "the new answer"))

        run()

        assertThat(announced).containsExactly("answered" to "the new answer")
    }

    @Test
    fun `a chat without an answer since the check is not announced by its preview or a placeholder`() = runBlocking<Unit> {
        history.sessions += session("asked", lastActive = 140.0, preview = "my own question")
        history.rows["asked"] = listOf(user(1, 120.0, "my own question"), call(2, 130.0, "c1"), result(3, 140.0, "c1"))

        run()

        assertThat(announced).isEmpty()
    }

    @Test
    fun `a failed read of the history announces nothing, and the next check still announces the answer`() = runBlocking<Unit> {
        history.sessions += session("flaky", lastActive = 120.0)
        history.rows["flaky"] = listOf(user(1, 110.0, "question"), answer(2, 120.0, "the answer"))
        history.failing += "flaky"

        runCatching { run() }
        assertThat(announced).isEmpty()

        history.failing.clear()
        run()

        assertThat(announced).containsExactly("flaky" to "the answer")
    }

    @Test
    fun `an answer behind a long tool run is announced with its own words`() = runBlocking<Unit> {
        val tools = (0 until 12).flatMap { i -> listOf(call(3L + 2 * i, 111.0 + 2 * i, "c$i"), result(4L + 2 * i, 112.0 + 2 * i, "c$i")) }
        history.sessions += session("long", lastActive = 134.0)
        history.rows["long"] = listOf(user(1, 105.0, "question"), answer(2, 110.0, "the answer before the tools")) + tools

        run()

        assertThat(announced).containsExactly("long" to "the answer before the tools")
    }

    @Test
    fun `a new answer is announced once`() = runBlocking<Unit> {
        history.sessions += session("a", lastActive = 120.0)
        history.rows["a"] = listOf(user(1, 110.0, "question"), answer(2, 120.0, "the answer"))

        run()
        run()

        assertThat(announced).containsExactly("a" to "the answer")
    }

    @Test
    fun `the chat on the screen is not announced`() = runBlocking<Unit> {
        history.sessions += session("open", lastActive = 120.0)
        history.rows["open"] = listOf(user(1, 110.0, "question"), answer(2, 120.0, "the answer"))

        run(visibleChat = "open")

        assertThat(announced).isEmpty()
    }

    @Test
    fun `a saved anonymous activity root works while its retired request cannot borrow fresh authority`() = runBlocking<Unit> {
        val origin = session.owner()
        assertThat(store.load().servers.map { it.id }).contains(session.profile.id)
        assertThat(origin.generation).isGreaterThan(0L)
        assertThat(session.holds(origin)).isTrue()
        history.sessions += session("first", lastActive = 120.0)
        history.rows["first"] = listOf(user(1, 110.0, "question"), answer(2, 120.0, "first answer"))
        run()
        assertThat(announced).containsExactly("first" to "first answer")

        val retirement = session.signOut(session.profile.id, origin)
        assertThat(retirement).isInstanceOf(NativeResult.Applied::class.java)
        assertThat(session.holds(origin)).isFalse()
        val requests = server.requestCount
        val rejected = runCatching { session.chatFor(origin).list(limit = 30) }.exceptionOrNull()
        assertThat(rejected).isInstanceOf(SignInRequiredException::class.java)
        assertThat(server.requestCount).isEqualTo(requests)

        // A genuine new check is permitted on the still-present anonymous server.
        assertThat(session.holds(session.owner())).isTrue()
        history.sessions += session("fresh", lastActive = 140.0)
        history.rows["fresh"] = listOf(user(1, 130.0, "question"), answer(2, 140.0, "fresh answer"))
        run()
        assertThat(announced).containsExactly("first" to "first answer", "fresh" to "fresh answer").inOrder()
    }

    private object PlainCipher : TokenCipher {
        override fun encrypt(plain: String) = plain
        override fun decrypt(sealed: String) = sealed
    }
}
