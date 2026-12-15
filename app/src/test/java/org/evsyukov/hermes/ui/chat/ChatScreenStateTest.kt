package org.evsyukov.hermes.ui.chat

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.center
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.evsyukov.hermes.AppStrings
import org.evsyukov.hermes.R
import org.evsyukov.hermes.chat.ChatController
import org.evsyukov.hermes.chat.ChatItem
import org.evsyukov.hermes.chat.Delivery
import org.evsyukov.hermes.chat.LiveGateway
import org.evsyukov.hermes.chat.LiveServer
import org.evsyukov.hermes.chat.closeWithOwnedJobs
import org.evsyukov.hermes.chat.LocalAttachment
import org.evsyukov.hermes.data.remote.RpcException
import org.evsyukov.hermes.data.remote.string
import org.evsyukov.hermes.data.settings.Settings
import org.evsyukov.hermes.ui.theme.HermesTheme
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * A screen over the chat takes the chat screen out of the composition. What the user prepared and the
 * place they read at belong to the chat, so they are there when the screen comes back, and another
 * chat has its own.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = "w411dp-h891dp", application = Application::class)
class ChatScreenStateTest {
    @get:Rule
    val compose = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val db = LiveServer.database(app)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gateway = LiveGateway()
    private val server = LiveServer(gateway)
    private val strings = AppStrings(app.resources)

    @After
    fun tearDown() {
        val owner = scope.coroutineContext.job
        server.finish(owner, listOf("close server" to { server.close() }, "close database" to { db.close() }))
    }

    private fun chat(id: String?) = ChatController(server.session(app, scope, db), gateway, scope, strings, id)

    @androidx.compose.runtime.Composable
    private fun Screen(controller: ChatController, draft: ChatDraft) = ChatScreen(
        controller = controller, settings = Settings(), serverName = "Home", connected = true,
        onMenu = {}, onNewChat = {}, openFile = {}, loadFile = { null }, loadModels = { error("not opened") },
        openLocal = {}, onShown = { c, visible -> c.setVisible(visible) }, draft = draft,
    )

    private fun field(text: String) = compose.onNode(hasSetTextAction() and hasText(text))

    /** A live chat with a turn started on the fake server, as the gateway has it after the first message. */
    private suspend fun runningChat(fromComposer: Boolean = false): ChatController {
        gateway.connect()
        val adopted = CompletableDeferred<Unit>()
        val chat = ChatController(server.session(app, scope, db), gateway, scope, strings, "s1",
            onLive = { _, _, _ -> adopted.complete(Unit) })
        withTimeout(5_000) { adopted.await() }
        // The chat's own join has been applied: the history is on the screen and the live model is
        // known. `!loading` alone is true before the load even starts.
        withTimeout(5_000) { chat.state.first { it.model == "live-model" && !it.loading } }
        chat.send("first", emptyList(), fromComposer)
        withTimeout(5_000) { chat.state.first { state -> state.items.filterIsInstance<ChatItem.User>().any { it.text == "first" && it.delivery == Delivery.SENT } } }
        // A recorded submit is not a running server: the fake starts the turn and the chat takes its
        // start, which opens the streaming answer under the message.
        gateway.start("first")
        withTimeout(5_000) { chat.state.first { (it.items.lastOrNull() as? ChatItem.Assistant)?.streaming == true } }
        assertThat(chat.state.value.running).isTrue()
        return chat
    }

    @Test
    fun `a sent image stays a preview while waiting for the server`() {
        val chat = chat(null)
        val draft = ChatDraft()
        compose.setContent { HermesTheme { Screen(chat, draft) } }
        val image = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP471AEAAPzAbLX/rGNAAAAAElFTkSuQmCC")
        chat.send("Photo caption", listOf(LocalAttachment("photo.png", "image/png", image)))
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("Photo caption")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("photo.png").assertExists()
        compose.onNodeWithText("photo.png").assertDoesNotExist()
    }

    @Test
    fun `the words, the files and the place in a chat survive a screen over it`() {
        val chat = runBlocking {
            gateway.connect()
            repeat(30) {
                gateway.start("question $it")
                gateway.delta("answer $it")
                gateway.complete()
            }
            chat("s1").also { c -> withTimeout(5_000) { c.state.first { it.items.size == 60 && !it.loading } } }
        }
        val draft = ChatDraft().apply {
            attachments = listOf(LocalAttachment("first.pdf", "application/pdf", ByteArray(1)), LocalAttachment("second.pdf", "application/pdf", ByteArray(1)))
        }
        var onScreen by mutableStateOf(true)
        compose.setContent { HermesTheme { if (onScreen) Screen(chat, draft) else Text("Settings") } }

        compose.onNode(hasSetTextAction()).performTextInput("half a thought")
        compose.onAllNodesWithContentDescription(app.getString(R.string.composer_remove))[0].performClick()
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(40)
        compose.onNodeWithContentDescription(app.getString(R.string.chat_scroll_down)).assertExists()

        compose.runOnIdle { onScreen = false }
        compose.onNodeWithText("Settings").assertExists()
        compose.runOnIdle { onScreen = true }
        compose.waitForIdle()

        field("half a thought").assertExists()
        compose.onNodeWithText("second.pdf").assertExists()
        compose.onNodeWithText("first.pdf").assertDoesNotExist()
        // Still up in the history: the button to the end shows and the last answer is out of view.
        compose.onNodeWithContentDescription(app.getString(R.string.chat_scroll_down)).assertExists()
        compose.onNodeWithText("answer 29", substring = true).assertDoesNotExist()
    }

    @Test
    fun `another chat has its own field, and the first one gets its words back`() {
        // New chats on a gateway that is not connected: nothing to load, only the screen.
        val first = chat(null)
        val second = chat(null)
        val drafts = mapOf(first to ChatDraft(), second to ChatDraft())
        var current by mutableStateOf(first)
        compose.setContent { HermesTheme { Screen(current, drafts.getValue(current)) } }

        compose.onNode(hasSetTextAction()).performTextInput("for the first chat")
        compose.runOnIdle { current = second }
        compose.waitForIdle()
        field("for the first chat").assertDoesNotExist()
        compose.onNodeWithContentDescription(app.getString(R.string.composer_hint)).assertExists()

        compose.onNode(hasSetTextAction()).performTextInput("for the second")
        compose.runOnIdle { current = first }
        compose.waitForIdle()

        field("for the first chat").assertExists()
        field("for the second").assertDoesNotExist()
    }

    @Test
    fun `stop keeps the follow-up and sends nothing while a turn runs`() = runBlocking<Unit> {
        val chat = runningChat()
        val draft = ChatDraft().apply {
            text = "follow-up"
            attachments = listOf(LocalAttachment("note.pdf", "application/pdf", ByteArray(1)))
        }
        compose.setContent { HermesTheme { Screen(chat, draft) } }
        val submitted = gateway.count("prompt.submit")
        assertThat(submitted).isEqualTo(1)

        compose.onNodeWithContentDescription(app.getString(R.string.composer_stop)).performTouchInput { click(center) }
        compose.waitForIdle()
        withTimeout(5_000) { chat.state.first { !it.running } }

        assertThat(gateway.count("prompt.submit")).isEqualTo(submitted)
        val interrupts = gateway.calls.filter { it.first == "session.interrupt" }
        assertThat(interrupts).hasSize(1)
        assertThat(interrupts.single().second.string("session_id")).isEqualTo("live1")
        assertThat(draft.text).isEqualTo("follow-up")
        assertThat(draft.attachments.map { it.name }).containsExactly("note.pdf")
        field("follow-up").assertExists()
        compose.onNodeWithText("note.pdf").assertExists()
        chat.close()
    }

    @Test
    fun `queue hands off before completion and leaves the active answer streaming`() = runBlocking<Unit> {
        val chat = runningChat()
        val draft = ChatDraft().apply { text = "follow-up" }
        compose.setContent { HermesTheme { Screen(chat, draft) } }
        assertThat(gateway.count("prompt.submit")).isEqualTo(1)

        compose.onNodeWithContentDescription(app.getString(R.string.composer_queue)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("follow-up", substring = true).assertExists()
        assertThat(draft.text).isEmpty()
        gateway.delta("first answer")
        withTimeout(5_000) { chat.state.first { state -> state.items.filterIsInstance<ChatItem.Assistant>().any { it.text == "first answer" && it.streaming } } }
        val queued = kotlinx.coroutines.withTimeoutOrNull(4_000) {
            while (gateway.count("prompt.submit") < 2) delay(10)
            gateway.calls.last { it.first == "prompt.submit" }.second
        }
        assertThat(queued?.get("queued")).isEqualTo(JsonPrimitive(true))
        assertThat(queued?.string("text")).isEqualTo("follow-up")
        assertThat(chat.state.value.running).isTrue()
        assertThat(gateway.count("session.interrupt")).isEqualTo(0)

        gateway.complete()
        withTimeout(5_000) { while (gateway.count("prompt.submit") < 2) delay(10) }
        assertThat(gateway.calls.filter { it.first == "prompt.submit" }.map { it.second.string("text") }).containsExactly("first", "follow-up").inOrder()
        assertThat(chat.state.value.items.filterIsInstance<ChatItem.Assistant>().map { it.text }).contains("first answer")
        chat.close()
    }

    @Test
    fun `a lost server queue receipt does not end the reply or replay the prompt`() = runBlocking<Unit> {
        val chat = runningChat()
        gateway.beforePrompt = { throw java.io.IOException("lost receipt") }
        chat.send("second", emptyList(), fromComposer = true)
        withTimeout(5_000) { chat.state.first { it.following.singleOrNull()?.delivery == Delivery.UNKNOWN } }
        gateway.delta("still live")
        withTimeout(5_000) { chat.state.first { it.running && (it.items.last() as? ChatItem.Assistant)?.text == "still live" } }
        gateway.complete()
        withTimeout(5_000) { chat.state.first { (it.items.last() as? ChatItem.User)?.delivery == Delivery.UNKNOWN } }
        val before = chat.completedLoadCycles.get()
        gateway.drop()
        gateway.connect()
        withTimeout(5_000) { while (chat.completedLoadCycles.get() == before) delay(5) }
        assertThat(gateway.count("prompt.submit")).isEqualTo(2)
        assertThat(chat.followUps.entries.value).isEmpty()
        chat.close()
    }

    @Test
    fun `later messages do not stick behind a backlog when only session info reports idle`() = runBlocking<Unit> {
        val chat = runningChat()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        try {
            gateway.beforePrompt = { if (it.string("text") == "second") { entered.complete(Unit); release.await() } }
            chat.send("second", emptyList(), fromComposer = true)
            withTimeout(5_000) { entered.await() }
            chat.send("third", emptyList(), fromComposer = true)
            gateway.event("session.info", JsonObject(mapOf("running" to JsonPrimitive(0))))
            withTimeout(5_000) { chat.state.first { !it.running } }
            chat.send("fourth", emptyList(), fromComposer = true)
            assertThat(chat.followUps.entries.value.map { it.text }).containsExactly("third", "fourth").inOrder()
            release.complete(Unit)
            kotlinx.coroutines.withTimeoutOrNull(4_000) { while (gateway.count("prompt.submit") < 4) delay(10) }
            assertThat(gateway.calls.filter { it.first == "prompt.submit" }.map { it.second.string("text") })
                .containsExactly("first", "second", "third", "fourth").inOrder()
            assertThat(chat.followUps.entries.value).isEmpty()
        } finally {
            release.complete(Unit)
            chat.close()
        }
    }

    private fun rejectUnsupportedSubmissionId() {
        gateway.beforePrompt = { params ->
            if ("submission_id" in params) throw RpcException(
                4000,
                "invalid params for prompt.submit: submission_id: Extra inputs are not permitted — " +
                    "the client and the Hermes backend are out of sync (different versions); run `hermes update` and restart both",
                null,
            )
        }
    }

    @Test
    fun `new chat sends on a dashboard that rejects submission IDs before admission`() = runBlocking<Unit> {
        gateway.connect()
        rejectUnsupportedSubmissionId()
        val chat = chat(null)
        val draft = ChatDraft().apply { text = "first from Android" }
        compose.setContent { HermesTheme { Screen(chat, draft) } }
        compose.onNodeWithContentDescription(app.getString(R.string.common_send)).performClick()
        val settled = withTimeout(5_000) {
            chat.state.first { s -> s.items.filterIsInstance<ChatItem.User>().any { it.text == "first from Android" && it.delivery != Delivery.SENDING } }
        }
        assertThat(settled.items.filterIsInstance<ChatItem.User>().single().delivery).isEqualTo(Delivery.SENT)
        assertThat(gateway.count("session.create")).isEqualTo(1)
        val attempts = gateway.calls.filter { it.first == "prompt.submit" }.map { it.second }
        assertThat(attempts).hasSize(2)
        assertThat(attempts.first().string("submission_id")).isNotNull()
        assertThat(attempts.last()).isEqualTo(JsonObject(attempts.first() - "submission_id"))
        assertThat(attempts.last()["queued"]).isEqualTo(JsonPrimitive(true))
        assertThat(gateway.count("session.interrupt")).isEqualTo(0)
        chat.close()
    }

    @Test
    fun `multiple follow-ups reach the server in order during the first reply`() = runBlocking<Unit> {
        assertFollowUpOrder(legacy = false)
    }

    @Test
    fun `an existing dashboard chat sends and drains follow-ups in order without submission IDs`() = runBlocking<Unit> {
        rejectUnsupportedSubmissionId()
        assertFollowUpOrder(legacy = true)
    }

    private suspend fun assertFollowUpOrder(legacy: Boolean) {
        val attemptsPerPrompt = if (legacy) 2 else 1
        fun attempts() = gateway.calls.filter { it.first == "prompt.submit" }.map { it.second }
        val chat = runningChat(fromComposer = true)
        val draft = ChatDraft()
        compose.setContent { HermesTheme { Screen(chat, draft) } }
        for (text in listOf("second", "third")) {
            compose.onNode(hasSetTextAction()).performTextInput(text)
            compose.onNodeWithContentDescription(app.getString(R.string.composer_queue)).performClick()
        }
        val accepted = withTimeout(5_000) { chat.state.first { s ->
            s.following.size == 2 && s.following.all { it.delivery == Delivery.SENT }
        } }
        assertThat(accepted.following.map { it.text }).containsExactly("second", "third").inOrder()
        assertThat(chat.followUps.entries.value).isEmpty()
        assertThat(attempts()).hasSize(3 * attemptsPerPrompt)
        gateway.complete()
        withTimeout(5_000) { chat.state.first { state -> state.items.filterIsInstance<ChatItem.User>().any { it.text == "second" && it.delivery == Delivery.SENT } } }
        gateway.start("second")
        gateway.delta("second answer")
        withTimeout(5_000) { chat.state.first { s -> s.items.lastOrNull().let { it is ChatItem.Assistant && it.text == "second answer" && it.streaming } } }
        assertThat(attempts()).hasSize(3 * attemptsPerPrompt)
        gateway.complete()
        withTimeout(5_000) { chat.state.first { state -> state.items.filterIsInstance<ChatItem.User>().any { it.text == "third" && it.delivery == Delivery.SENT } } }
        val prompts = attempts().chunked(attemptsPerPrompt)
        assertThat(prompts.map { it.last().string("text") }).containsExactly("first", "second", "third").inOrder()
        val ids = prompts.map { checkNotNull(it.first().string("submission_id")) }
        assertThat(ids.toSet()).hasSize(3)
        prompts.forEach { pair ->
            assertThat(pair.last()["queued"]).isEqualTo(JsonPrimitive(true))
            if (legacy) assertThat(pair.last()).isEqualTo(JsonObject(pair.first() - "submission_id"))
        }
        assertThat(gateway.count("session.interrupt")).isEqualTo(0)
        chat.close()
    }

    @Test
    fun `an offline completion drains only after a current idle rejoin`() = runBlocking<Unit> {
        val chat = runningChat()
        gateway.drop()
        val draft = ChatDraft().apply { text = "after reconnect" }
        compose.setContent { HermesTheme { Screen(chat, draft) } }
        compose.onNodeWithContentDescription(app.getString(R.string.composer_queue)).performClick()
        assertThat(chat.followUps.entries.value.map { it.text }).containsExactly("after reconnect")
        gateway.finishWithoutEvent()
        assertThat(gateway.count("prompt.submit")).isEqualTo(1)
        gateway.establish()
        assertThat(gateway.count("prompt.submit")).isEqualTo(1)
        gateway.announce()
        withTimeout(5_000) { while (gateway.count("prompt.submit") < 2) delay(10) }
        assertThat(gateway.calls.filter { it.first == "prompt.submit" }.map { it.second.string("text") }).containsExactly("first", "after reconnect").inOrder()
        assertThat(gateway.count("session.interrupt")).isEqualTo(0)
        chat.close()
    }

    @Test
    fun `Stop does not use optimistic idle to release the queue`() = runBlocking<Unit> {
        val chat = runningChat()
        val draft = ChatDraft().apply {
            text = "already queued"
            attachments = listOf(LocalAttachment("note.pdf", "application/pdf", ByteArray(1)))
        }
        compose.setContent { HermesTheme { Screen(chat, draft) } }
        compose.onNodeWithContentDescription(app.getString(R.string.composer_queue)).performClick()
        compose.onNode(hasSetTextAction()).performTextInput("still drafting")
        compose.onNodeWithContentDescription(app.getString(R.string.composer_stop)).performClick()
        withTimeout(5_000) { chat.state.first { !it.running } }
        assertThat(gateway.count("prompt.submit")).isEqualTo(1)
        assertThat(chat.followUps.entries.value.map { it.text }).containsExactly("already queued")
        assertThat(draft.text).isEqualTo("still drafting")
        gateway.complete()
        withTimeout(5_000) { while (gateway.count("prompt.submit") < 2) delay(10) }
        assertThat(gateway.calls.filter { it.first == "prompt.submit" }.map { it.second.string("text") }).containsExactly("first", "already queued").inOrder()
        assertThat(gateway.count("session.interrupt")).isEqualTo(1)
        chat.close()
    }

    @Test
    fun `sending clears only the draft of the chat it goes from`() {
        val memory = ChatDraftMemory()
        val first = chat(null)
        val second = chat(null)
        val drafts = mapOf(first to checkNotNull(memory.obtain(DraftKey.NewChat)), second to checkNotNull(memory.obtain(DraftKey.Chat("s2"))))
        var current by mutableStateOf(first)
        compose.setContent { HermesTheme { Screen(current, drafts.getValue(current)) } }

        compose.onNode(hasSetTextAction()).performTextInput("send me")
        compose.onNodeWithContentDescription(app.getString(R.string.common_send)).performClick()
        compose.runOnIdle { assertThat(drafts.getValue(first).text).isEmpty() }

        compose.runOnIdle { current = second }
        compose.waitForIdle()
        field("send me").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).performTextInput("keep me")
        compose.runOnIdle { current = first }
        compose.waitForIdle()

        field("send me").assertDoesNotExist()
        compose.runOnIdle { assertThat(drafts.getValue(second).text).isEqualTo("keep me") }
    }
}
