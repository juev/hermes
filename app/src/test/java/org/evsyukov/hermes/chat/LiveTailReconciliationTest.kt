package org.evsyukov.hermes.chat

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.evsyukov.hermes.AppStrings
import org.evsyukov.hermes.data.server.WorkOwner
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * A chat that is open and joined receives an answer on its live lane and the server writes that
 * answer down. A later ordinary reload reads the rows the answer became: the answer the live lane
 * still holds is the row the page shows, and the screen must draw it once. What the live lane takes
 * after the page was asked for is its own and stays.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class LiveTailReconciliationTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val db = LiveServer.database(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gateway = LiveGateway()
    private val server = LiveServer(gateway)
    private val strings = AppStrings(context.resources)
    private val chats = mutableListOf<ChatController>()

    @After
    fun tearDown() {
        chats.forEach { runCatching { it.close() } }
        server.finish(scope.coroutineContext.job, listOf("close server" to { server.close() }, "close database" to { db.close() }))
    }

    private fun chat(onRead: (String, Double, WorkOwner) -> Unit = { _, _, _ -> }): ChatController =
        ChatController(server.session(context, scope, db), gateway, scope, strings, "s1", onRead = onRead).also { chats += it }

    /** The rows the screen draws: the stored page, with the working rows that carry a key of their own. */
    private fun shown(state: ChatState): List<ChatItem> {
        val stored = state.storedHistory ?: return state.items
        val working = state.items.associateBy { it.key }
        val keys = stored.mapTo(HashSet()) { it.key }
        return stored.map { working[it.key] ?: it } + state.items.filterNot { it.key in keys }
    }

    private fun liveKeys(state: ChatState) = state.items.filter { it.key.startsWith("live") }.map { it.key }

    private suspend fun openJoined(): ChatController {
        gateway.connect()
        gateway.start("first")
        gateway.delta("stored answer")
        gateway.complete()
        val chat = chat()
        withTimeout(10_000) { while (chat.joinedTransport == 0L) delay(5) }
        withTimeout(10_000) { chat.state.first { it.storedHistory != null && !it.loading } }
        return chat
    }

    /** Waits for the load a reload started: a page of its own, with nothing left loading. */
    private suspend fun awaitPage(chat: ChatController, previous: List<ChatItem>?) = withTimeout(10_000) {
        chat.state.first { it.storedHistory != null && it.storedHistory !== previous && !it.loading }
    }

    @Test
    fun `an ordinary reload while a turn streams shows the settled answer once`() = runBlocking<Unit> {
        val chat = openJoined()
        gateway.start("second")
        gateway.delta("fresh answer")
        gateway.complete(receipt = true)
        withTimeout(10_000) {
            chat.state.first { s -> (s.items.lastOrNull() as? ChatItem.Assistant)?.let { it.text == "fresh answer" && !it.streaming } == true }
        }

        // A new turn is under way: the reload cannot replace the live lane, so it reconciles it.
        gateway.start("third")
        gateway.delta("still coming")
        withTimeout(10_000) {
            chat.state.first { (it.items.lastOrNull() as? ChatItem.Assistant)?.let { row -> row.streaming && row.text == "still coming" } == true }
        }
        val page = chat.state.value.storedHistory
        chat.reload()
        awaitPage(chat, page)

        val state = chat.state.value
        assertThat(state.storedHistory).isNotNull()
        assertThat(shown(state).filterIsInstance<ChatItem.Assistant>().map { it.text })
            .containsExactly("stored answer", "fresh answer", "still coming").inOrder()
        // The finished answer is the page's own row now; only the one still written stays live.
        assertThat(liveKeys(state)).hasSize(1)
        assertThat((state.items.single { it.key.startsWith("live") } as ChatItem.Assistant).text).isEqualTo("still coming")
    }

    @Test
    fun `an ordinary reload after a remote terminal shows the answer once`() = runBlocking<Unit> {
        val chat = openJoined()
        gateway.start("second")
        gateway.delta("fresh answer")
        gateway.complete(receipt = true)
        withTimeout(10_000) {
            chat.state.first { s -> (s.items.lastOrNull() as? ChatItem.Assistant)?.let { it.text == "fresh answer" && !it.streaming } == true }
        }

        val page = chat.state.value.storedHistory
        chat.reload()
        awaitPage(chat, page)

        val state = chat.state.value
        assertThat(shown(state).filterIsInstance<ChatItem.Assistant>().map { it.text })
            .containsExactly("stored answer", "fresh answer").inOrder()
        assertThat(liveKeys(state)).isEmpty()
        assertThat(state.items.map { it.key }.distinct()).hasSize(state.items.size)
    }

    /**
     * A terminal without committed row ids (an older gateway) cannot prove which stored row the live
     * bubble became. The bubble stays, so the same answer is drawn twice rather than lost.
     */
    @Test
    fun `a legacy terminal without row ids keeps its bubble rather than risk losing it`() = runBlocking<Unit> {
        val chat = openJoined()
        gateway.start("second")
        gateway.delta("legacy answer")
        gateway.complete()
        withTimeout(10_000) {
            chat.state.first { s -> (s.items.lastOrNull() as? ChatItem.Assistant)?.let { it.text == "legacy answer" && !it.streaming } == true }
        }

        val page = chat.state.value.storedHistory
        chat.reload()
        awaitPage(chat, page)

        val state = chat.state.value
        // The stored page holds the answer and the live lane still does: a duplicate is kept.
        assertThat(shown(state).filterIsInstance<ChatItem.Assistant>().map { it.text })
            .containsExactly("stored answer", "legacy answer", "legacy answer").inOrder()
        assertThat(liveKeys(state)).hasSize(1)
    }

    /**
     * Equal words from two turns are two different answers. Only the bubble the row ids prove is
     * retired; the identical legacy bubble beside it stays, so words alone never decide identity.
     */
    @Test
    fun `a proven answer is retired while an identical legacy bubble is kept`() = runBlocking<Unit> {
        val chat = openJoined()
        gateway.start("first same")
        gateway.delta("same words")
        gateway.complete()
        withTimeout(10_000) {
            chat.state.first { s -> (s.items.lastOrNull() as? ChatItem.Assistant)?.let { it.text == "same words" && !it.streaming } == true }
        }
        gateway.start("second same")
        gateway.delta("same words")
        gateway.complete(receipt = true)
        withTimeout(10_000) {
            chat.state.first { s ->
                s.items.filterIsInstance<ChatItem.Assistant>().count { it.text == "same words" && !it.streaming } == 2
            }
        }

        val page = chat.state.value.storedHistory
        chat.reload()
        awaitPage(chat, page)

        val state = chat.state.value
        // Two stored answers and the unproven legacy bubble: the proven one was replaced exactly.
        assertThat(shown(state).filterIsInstance<ChatItem.Assistant>().map { it.text })
            .containsExactly("stored answer", "same words", "same words", "same words").inOrder()
        assertThat(liveKeys(state)).hasSize(1)
    }
}
