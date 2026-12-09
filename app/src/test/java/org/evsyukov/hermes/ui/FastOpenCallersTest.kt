package org.evsyukov.hermes.ui

import android.app.Application
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.evsyukov.hermes.data.server.ServerProfile
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * What opening a chat asks of the navigation owner: the same destination opened again catches up
 * without replacing the chat that is already there, and a chat opened for an answer that has not
 * been fetched yet is not marked read before that answer is on the screen.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class FastOpenCallersTest {
    private fun profile(id: String, case: DraftNavigationTest) = ServerProfile(id, id, case.server.http.url("/").toString())

    /** Runs the view model's own collectors on the main looper until [condition] holds. */
    private fun await(case: DraftNavigationTest, model: MainViewModel, what: String, condition: () -> Boolean): Unit = runBlocking {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.currentTimeMillis() > deadline) {
                val state = model.chat.value?.state?.value
                error(
                    "Timed out waiting for $what: controller=${model.chat.value != null} storedId=${state?.storedId} " +
                        "page=${state?.storedHistory != null} items=${state?.items?.size} loading=${state?.loading} " +
                        "error=${state?.error} requests=${case.server.requests.map { it.method + " " + it.url.encodedPath }}",
                )
            }
            delay(10)
        }
    }

    /** The screen of the open chat is up, as the chat screen tells the view model when it comes up. */
    private fun show(case: DraftNavigationTest, model: MainViewModel) = case.onMain {
        val controller = checkNotNull(model.chat.value) { "No chat is open" }
        model.chatShown(controller, true)
    }

    private fun historyReads(case: DraftNavigationTest) = case.server.requests.count { it.url.encodedPath.endsWith("/messages") }

    private fun readMarks(case: DraftNavigationTest) = case.server.requests.count { it.url.encodedPath == "/api/sessions/s1" && it.method == "PATCH" }

    @Test
    fun `reopening the shown chat catches up without replacing its controller`() {
        val case = DraftNavigationTest()
        case.runFixture {
            val model = case.start(profile("fast-open-reopen", case))
            val marks = model.readProducers
            case.onMain { model.openChat("s1") }
            show(case, model)
            await(case, model, "the first stored page and read mark") { marks.isNotEmpty() }
            val first = checkNotNull(model.chat.value)
            val draft = checkNotNull(model.draftOf(first))
            draft.text = "still typing"
            val reads = historyReads(case)
            val shown = first.state.value.storedHistory
            val previousMarks = marks.size
            val held = case.server.holdHistory()
            // A notification tap, a second tap on the row: the same destination, opened again.
            case.onMain { model.openChat("s1") }

            await(case, model, "the catch-up read") { historyReads(case) > reads }
            check(held.entered.await(10, java.util.concurrent.TimeUnit.SECONDS)) { "The catch-up page was not held" }
            assertThat(marks).hasSize(previousMarks)
            held.release.countDown()
            await(case, model, "the caught-up page") { model.chat.value?.state?.value?.storedHistory !== shown }
            await(case, model, "the caught-up read mark") { marks.size > previousMarks }
            assertThat(model.chat.value).isSameInstanceAs(first)
            assertThat(model.draftOf(first)).isSameInstanceAs(draft)
            assertThat(draft.text).isEqualTo("still typing")
        }
    }

    @Test
    fun `an unread chat is marked read only once its transcript is published`() {
        val case = DraftNavigationTest()
        case.runFixture {
            // The list and the chat name the same activity: the page that arrives is its transcript.
            case.server.sessions =
                """{"total":1,"sessions":[{"id":"s1","title":"Mail","preview":"","source":"telegram","message_count":2,"started_at":1.0,"last_active":100.0,"unread":1,"last_read_at":0}]}"""
            val history = case.server.holdHistory()
            val model = case.start(profile("fast-open-read", case))
            await(case, model, "the chat in the sidebar") { model.sidebar.value.chats.any { it.id == "s1" } }
            assertThat(model.sidebar.value.chats.single { it.id == "s1" }.unread).isTrue()

            case.onMain { model.openChat("s1") }
            show(case, model)
            await(case, model, "the opened chat") { model.chat.value?.state?.value?.storedId == "s1" }
            await(case, model, "the transcript request") { case.server.requests.any { it.url.encodedPath.endsWith("/messages") } }
            check(history.entered.await(10, java.util.concurrent.TimeUnit.SECONDS)) { "The transcript request was not held" }

            // The answer is not on the screen yet, so nothing was read of it.
            assertThat(model.sidebar.value.chats.single { it.id == "s1" }.unread).isTrue()
            assertThat(readMarks(case)).isEqualTo(0)

            history.release.countDown()
            await(case, model, "the read mark") { !model.sidebar.value.chats.single { it.id == "s1" }.unread }
            await(case, model, "the read mark at the server") { readMarks(case) > 0 }
            assertThat(model.chat.value?.state?.value?.storedHistory).isNotNull()
        }
    }

    @Test
    fun `an answer the page did not show keeps the chat unread and is not sent`() {
        val case = DraftNavigationTest()
        case.runFixture {
            // The list knows of an answer written after the page this open reads.
            case.server.sessions =
                """{"total":1,"sessions":[{"id":"s1","title":"Mail","preview":"","source":"telegram","message_count":2,"started_at":1.0,"last_active":900.0,"unread":1,"last_read_at":0}]}"""
            val profile = profile("fast-open-newer", case)
            val model = case.start(profile)
            await(case, model, "the chat in the sidebar") { model.sidebar.value.chats.any { it.id == "s1" } }
            assertThat(model.sidebar.value.chats.single { it.id == "s1" }.unread).isTrue()

            case.onMain { model.openChat("s1") }
            show(case, model)
            await(case, model, "the opened chat") { model.chat.value?.state?.value?.storedId == "s1" }
            await(case, model, "the page and its mark decision") {
                model.chat.value?.loadCompletion?.isCompleted == true && model.chat.value?.state?.value?.storedHistory != null
            }
            repeat(4) { case.onMain { }; runBlocking { delay(25) } }

            // The page the screen shows names less activity than the sidebar: nothing is cleared,
            // nothing is kept as read on the phone, and no read-now mark reaches the server.
            assertThat(model.sidebar.value.chats.single { it.id == "s1" }.unread).isTrue()
            assertThat(readMarks(case)).isEqualTo(0)
            assertThat(model.readProducers).isEmpty()
            assertThat(runBlocking { case.container.reads.of(profile.id)["s1"] }).isNull()
        }
    }
}
