package org.evsyukov.hermes.ui.chat

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.evsyukov.hermes.AppStrings
import org.evsyukov.hermes.R
import org.evsyukov.hermes.chat.Attachment
import org.evsyukov.hermes.chat.ChatController
import org.evsyukov.hermes.chat.ChatItem
import org.evsyukov.hermes.chat.ChatState
import org.evsyukov.hermes.chat.LocalObservation
import org.evsyukov.hermes.chat.ObservationFile
import org.evsyukov.hermes.chat.correctionPoint
import org.evsyukov.hermes.chat.Delivery
import org.evsyukov.hermes.chat.LiveGateway
import org.evsyukov.hermes.chat.LiveServer
import org.evsyukov.hermes.chat.closeWithOwnedJobs
import org.evsyukov.hermes.chat.LocalAttachment
import org.evsyukov.hermes.chat.Part
import org.evsyukov.hermes.chat.transcriptOf
import org.evsyukov.hermes.data.remote.ChatApi
import org.evsyukov.hermes.data.remote.RpcException
import org.evsyukov.hermes.data.remote.string
import org.evsyukov.hermes.data.settings.Settings
import org.evsyukov.hermes.ui.theme.HermesTheme
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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
    fun `busy composer submits directly without forcing a queue or interrupt`() = runBlocking<Unit> {
        val chat = runningChat(fromComposer = true)
        chat.send("follow-up", emptyList(), fromComposer = true)
        withTimeout(5_000) { checkNotNull(chat.submitCompletion).join() }
        val prompts = gateway.calls.filter { it.first == "prompt.submit" }.map { it.second }
        assertThat(prompts.map { it.string("text") }).containsExactly("first", "follow-up").inOrder()
        prompts.forEach { assertThat(it.containsKey("queued")).isFalse() }
        assertThat(gateway.count("session.interrupt")).isEqualTo(0)
        assertThat((chat.state.value.items.last() as? ChatItem.Assistant)?.streaming).isTrue()
        chat.close()
    }

    @Test
    fun `a tap before the probe state recomposes does not consume the draft`() = runBlocking<Unit> {
        val chat = runningChat(fromComposer = true)
        val draft = ChatDraft().apply { text = "follow-up" }
        var renderedReady by mutableStateOf(true)
        val liveReady = AtomicBoolean(true)
        compose.setContent {
            HermesTheme {
                ChatScreen(
                    controller = chat, settings = Settings(), serverName = "Home", connected = renderedReady,
                    onMenu = {}, onNewChat = {}, openFile = {}, loadFile = { null }, loadModels = { error("not opened") },
                    openLocal = {}, onShown = { c, visible -> c.setVisible(visible) }, draft = draft,
                    canUseServerNow = liveReady::get,
                )
            }
        }
        val send = compose.onNodeWithContentDescription(app.getString(R.string.common_send))
        send.assertIsEnabled()
        liveReady.set(false)
        send.assertIsEnabled().performClick()
        field("follow-up").assertExists()
        assertThat(gateway.count("prompt.submit")).isEqualTo(1)

        compose.runOnIdle { renderedReady = false }
        send.assertIsNotEnabled()
        liveReady.set(true)
        compose.runOnIdle { renderedReady = true }
        send.assertIsEnabled().performClick()
        compose.waitUntil(5_000) { gateway.count("prompt.submit") == 2 }
        assertThat(gateway.calls.filter { it.first == "prompt.submit" }.map { it.second.string("text") })
            .containsExactly("first", "follow-up").inOrder()
        chat.close()
    }

    @Test
    fun `local previews open while remote previews wait for a usable connection`() {
        var connected by mutableStateOf(false)
        val remoteLoads = AtomicInteger()
        val localOpens = AtomicInteger()
        val item = ChatItem.User("u1", "Attachments", listOf(
            Attachment("local.png", "local.png", image = true),
            Attachment("/remote.png", "remote.png", image = true),
            Attachment("/remote.txt", "remote.txt", image = false),
        ))
        val local = ObservationFile("local.png", "image/png", "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP471AEAAPzAbLX/rGNAAAAAElFTkSuQmCC")
        compose.setContent {
            HermesTheme {
                UserBubble(item, last = false, files = listOf(local), actions = MessageActions(
                    copy = {}, share = {}, speak = {}, regenerate = null, edit = {},
                    openFile = { error("unexpected remote open") },
                    loadFile = { remoteLoads.incrementAndGet(); null },
                    openLocal = { localOpens.incrementAndGet() }, remoteFilesEnabled = connected,
                ))
            }
        }
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasContentDescription("local.png") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("local.png").performClick()
        compose.onNodeWithText("remote.txt").assertIsNotEnabled()
        assertThat(localOpens.get()).isEqualTo(1)
        assertThat(remoteLoads.get()).isEqualTo(0)

        compose.runOnIdle { connected = true }
        compose.onNodeWithText("remote.txt").assertIsEnabled()
        compose.waitUntil(5_000) { remoteLoads.get() > 0 }
        assertThat(remoteLoads.get()).isEqualTo(1)
    }

    @Test
    fun `one Send follows the live Hermes setting and shows the actual receipt`() = runBlocking<Unit> {
        gateway.sessionAuthority = true
        gateway.busyMode = "interrupt"
        val chat = runningChat(fromComposer = true)
        val draft = ChatDraft().apply { text = "change direction" }
        compose.setContent { HermesTheme { Screen(chat, draft) } }
        compose.onNodeWithContentDescription(app.getString(R.string.common_send)).performClick()
        withTimeout(5_000) { checkNotNull(chat.submitCompletion).join() }
        val redirect = gateway.calls.single { it.first == "session.redirect" }.second
        assertThat(redirect["execution_generation"]).isEqualTo(JsonPrimitive(7L))
        assertThat(redirect.string("text")).isEqualTo("change direction")
        assertThat(gateway.count("prompt.submit")).isEqualTo(1)
        compose.onNodeWithText("Redirected by Hermes").assertExists()
        gateway.busyMode = "queue"
        gateway.receipt = JsonObject(mapOf("status" to JsonPrimitive("queued"), "admission_id" to JsonPrimitive("next")))
        compose.onNode(hasSetTextAction()).performTextInput("then continue")
        compose.onNodeWithContentDescription(app.getString(R.string.common_send)).performClick()
        withTimeout(5_000) { checkNotNull(chat.submitCompletion).join() }
        compose.onNodeWithText("Queued on server").assertExists()
        assertThat(gateway.count("prompt.submit")).isEqualTo(2)
        assertThat(gateway.count("session.interrupt")).isEqualTo(0)
        chat.close()
    }

    @Test
    fun `excess pictures are refused before publishing a local turn or staging bytes`() = runBlocking<Unit> {
        gateway.sessionAuthority = true
        gateway.connect()
        val chat = chat(null)
        val pictures = List(11) { LocalAttachment("$it.jpg", "image/jpeg", byteArrayOf(1)) }
        try {
            assertThat(chat.send("caption", pictures, fromComposer = true)).isFalse()
            assertThat(chat.state.value.error).isNotEmpty()
            assertThat(chat.state.value.observations).isEmpty()
            assertThat(chat.submitCompletion).isNull()
            assertThat(gateway.count("prompt.submit")).isEqualTo(0)
            assertThat(gateway.count("image.attach_bytes")).isEqualTo(0)
        } finally {
            chat.close()
        }
    }

    @Test
    fun `repeated shares must fit one draft budget`() {
        val picture = LocalAttachment("same.png", "image/png", ByteArray(1))
        val existing = List(9) { picture }
        assertThat((existing + picture).fitsDraft()).isTrue()
        assertThat((existing + existing).fitsDraft()).isFalse()
        val large = LocalAttachment("large.png", "image/png", ByteArray(3 * 1024 * 1024))
        assertThat(List(9) { large }.fitsDraft()).isFalse()
    }

    @Test
    fun `unknown size streams cannot exceed the remaining attachment budget`() {
        val data = byteArrayOf(1, 2, 3)
        assertThat(data.inputStream().readBounded(3)).isEqualTo(data)
        assertThat(data.inputStream().readBounded(2)).isNull()
        assertThat(data.inputStream().readBounded(0)).isNull()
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
        compose.onNodeWithTag("transcript").performScrollToIndex(40)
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
    fun `a legacy photo stays in the draft until the preceding worker has started`() = runBlocking<Unit> {
        gateway.connect()
        val chat = chat("s1")
        withTimeout(5_000) { chat.state.first { it.model == "live-model" && !it.loading } }
        chat.submitAndWait("first")
        assertThat(chat.state.value.items.filterIsInstance<ChatItem.User>().single().delivery).isEqualTo(Delivery.SENT)
        val photo = LocalAttachment("private.png", "image/png", byteArrayOf(1))
        val draft = ChatDraft().apply { text = "only for second"; attachments = listOf(photo) }
        compose.setContent { HermesTheme { Screen(chat, draft) } }
        val send = compose.onNodeWithContentDescription(app.getString(R.string.common_send))
        send.performTouchInput { click(center) }
        compose.waitForIdle()
        assertThat(draft.text).isEqualTo("only for second")
        assertThat(draft.attachments).containsExactly(photo)
        assertThat(chat.state.value.error).isNotEmpty()
        assertThat(gateway.count("image.attach_bytes")).isEqualTo(0)
        assertThat(gateway.count("prompt.submit")).isEqualTo(1)
        gateway.start("first")
        gateway.deliver()
        assertThat(gateway.count("image.attach_bytes")).isEqualTo(0)
        send.performTouchInput { click(center) }
        withTimeout(5_000) { checkNotNull(chat.submitCompletion).join() }
        assertThat(gateway.count("image.attach_bytes")).isEqualTo(1)
        assertThat(gateway.calls.filter { it.first == "prompt.submit" }.map { it.second.string("text") })
            .containsExactly("first", "only for second").inOrder()
        assertThat(draft.attachments).isEmpty()
        chat.close()
    }

    @Test
    fun `starting the first legacy worker does not release photo staging for a queued text`() = runBlocking<Unit> {
        gateway.connect()
        val chat = chat("s1")
        withTimeout(5_000) { chat.state.first { it.model == "live-model" && !it.loading } }
        chat.submitAndWait("first")
        gateway.receipt = buildJsonObject { put("status", "queued") }
        chat.submitAndWait("next")
        gateway.start("first")
        gateway.deliver()
        val photo = listOf(LocalAttachment("third.png", "image/png", byteArrayOf(1)))
        assertThat(chat.send("third", photo, fromComposer = true)).isFalse()
        gateway.complete()
        gateway.deliver()
        assertThat(chat.send("third", photo, fromComposer = true)).isFalse()
        assertThat(gateway.count("image.attach_bytes")).isEqualTo(0)
        gateway.start("next")
        gateway.deliver()
        assertThat(chat.send("third", photo, fromComposer = true)).isTrue()
        withTimeout(5_000) { checkNotNull(chat.submitCompletion).join() }
        assertThat(gateway.count("image.attach_bytes")).isEqualTo(1)
        assertThat(gateway.count("prompt.submit")).isEqualTo(3)
        chat.close()
    }

    @Test
    fun `a second photo cannot leave the composer while a legacy upload owns staging`() = runBlocking<Unit> {
        val chat = runningChat(fromComposer = true)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        gateway.beforeUpload = { entered.complete(Unit); release.await() }
        val photo = LocalAttachment("second.png", "image/png", byteArrayOf(2))
        try {
            chat.send("first upload", listOf(LocalAttachment("first.png", "image/png", byteArrayOf(1))), fromComposer = true)
            withTimeout(5_000) { entered.await() }
            val draft = ChatDraft().apply { text = "second upload"; attachments = listOf(photo) }
            compose.setContent { HermesTheme { Screen(chat, draft) } }
            compose.onNodeWithContentDescription(app.getString(R.string.common_send)).performTouchInput { click(center) }
            gateway.complete()
            gateway.deliver()
            release.complete(Unit)
            withTimeout(5_000) { checkNotNull(chat.submitCompletion).join() }
            assertThat(draft.text).isEqualTo("second upload")
            assertThat(draft.attachments).containsExactly(photo)
            assertThat(gateway.count("image.attach_bytes")).isEqualTo(1)
            assertThat(gateway.count("prompt.submit")).isEqualTo(2)
        } finally {
            release.complete(Unit)
            chat.close()
        }
    }

    @Test
    fun `a legacy worker failing before start releases photo staging`() = runBlocking<Unit> {
        gateway.connect()
        val chat = chat("s1")
        withTimeout(5_000) { chat.state.first { it.model == "live-model" && !it.loading } }
        chat.submitAndWait("first")
        gateway.event("message.complete", buildJsonObject {
            put("status", "error"); put("error", "initialization failed"); put("text", "initialization failed")
        })
        gateway.deliver()
        assertThat(chat.state.value.running).isFalse()
        val photo = listOf(LocalAttachment("second.png", "image/png", byteArrayOf(2)))
        assertThat(chat.send("second", photo, fromComposer = true)).isTrue()
        withTimeout(5_000) { checkNotNull(chat.submitCompletion).join() }
        assertThat(gateway.count("image.attach_bytes")).isEqualTo(1)
        assertThat(gateway.count("prompt.submit")).isEqualTo(2)
        chat.close()
    }

    @Test
    fun `a legacy error notice and its terminal frame cannot release a queued text worker twice`() = runBlocking<Unit> {
        gateway.connect()
        val chat = chat("s1")
        withTimeout(5_000) { chat.state.first { it.model == "live-model" && !it.loading } }
        chat.submitAndWait("first")
        gateway.receipt = buildJsonObject { put("status", "queued") }
        chat.submitAndWait("queued text")
        gateway.event("error", buildJsonObject { put("message", "initialization failed") })
        gateway.event("message.complete", buildJsonObject {
            put("status", "error"); put("error", "initialization failed"); put("text", "initialization failed")
        })
        gateway.deliver()
        gateway.receipt = buildJsonObject { put("status", "streaming") }
        chat.submitAndWait("new text")
        gateway.start("new text")
        gateway.deliver()
        val photo = listOf(LocalAttachment("private.png", "image/png", byteArrayOf(1)))
        assertThat(chat.send("photo", photo, fromComposer = true)).isFalse()
        assertThat(gateway.count("image.attach_bytes")).isEqualTo(0)
        gateway.complete()
        gateway.start("queued text")
        gateway.deliver()
        assertThat(chat.send("photo", photo, fromComposer = true)).isTrue()
        withTimeout(5_000) { checkNotNull(chat.submitCompletion).join() }
        assertThat(gateway.count("image.attach_bytes")).isEqualTo(1)
        assertThat(gateway.count("prompt.submit")).isEqualTo(4)
        chat.close()
    }

    @Test
    fun `files are submitted with their own prompt without stopping the reply`() = runBlocking<Unit> {
        val chat = runningChat()
        val draft = ChatDraft().apply {
            text = "follow-up"
            attachments = listOf(LocalAttachment("note.png", "image/png", ByteArray(1)))
        }
        compose.setContent { HermesTheme { Screen(chat, draft) } }
        compose.onNodeWithContentDescription(app.getString(R.string.common_send)).performTouchInput { click(center) }
        withTimeout(5_000) { checkNotNull(chat.submitCompletion).join() }
        assertThat(gateway.calls.map { it.first }.filter { it in setOf("image.attach_bytes", "prompt.submit") })
            .containsExactly("prompt.submit", "image.attach_bytes", "prompt.submit").inOrder()
        assertThat(gateway.count("session.interrupt")).isEqualTo(0)
        assertThat(draft.attachments).isEmpty()
        gateway.delta("first answer")
        withTimeout(5_000) { chat.state.first { state -> state.items.filterIsInstance<ChatItem.Assistant>().any { it.text == "first answer" && it.streaming } } }
        chat.close()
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
        assertThat(attempts.last()["queued"]).isNull()
        assertThat(gateway.count("session.interrupt")).isEqualTo(0)
        chat.close()
    }

    @Test
    fun `rapid follow-ups reach Hermes in order without waiting for completion`() = runBlocking<Unit> {
        assertFollowUpOrder(legacy = false)
    }

    @Test
    fun `an existing dashboard chat sends follow-ups in order without submission IDs`() = runBlocking<Unit> {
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
            compose.onNodeWithContentDescription(app.getString(R.string.common_send)).performClick()
        }
        withTimeout(5_000) { checkNotNull(chat.submitCompletion).join() }
        assertThat(attempts()).hasSize(3 * attemptsPerPrompt)
        gateway.complete()
        gateway.start("second")
        gateway.delta("second answer")
        withTimeout(5_000) { chat.state.first { s -> s.items.lastOrNull().let { it is ChatItem.Assistant && it.text == "second answer" && it.streaming } } }
        gateway.complete()
        gateway.deliver()
        val prompts = attempts().chunked(attemptsPerPrompt)
        assertThat(prompts.map { it.last().string("text") }).containsExactly("first", "second", "third").inOrder()
        val ids = prompts.map { checkNotNull(it.first().string("submission_id")) }
        assertThat(ids.toSet()).hasSize(3)
        prompts.forEach { pair ->
            assertThat(pair.last()["queued"]).isNull()
            if (legacy) assertThat(pair.last()).isEqualTo(JsonObject(pair.first() - "submission_id"))
        }
        assertThat(gateway.count("session.interrupt")).isEqualTo(0)
        chat.close()
    }

    @Test
    fun `lost receipt after acceptance keeps the row and never replays it on reconnect`() = runBlocking<Unit> {
        val chat = runningChat()
        val draft = ChatDraft().apply { text = "accepted once" }
        val accepted = mutableListOf<String?>()
        gateway.beforePrompt = { params ->
            accepted += params.string("text")
            gateway.drop()
            throw java.io.IOException("receipt lost")
        }
        compose.setContent { HermesTheme { Screen(chat, draft) } }
        compose.onNodeWithContentDescription(app.getString(R.string.common_send)).performClick()
        withTimeout(5_000) { checkNotNull(chat.submitCompletion).join() }
        compose.onNodeWithText(app.getString(R.string.chat_delivery_unknown)).assertExists()
        compose.onNode(hasSetTextAction()).performTextInput("still drafting")
        val before = chat.completedLoadCycles.get()
        gateway.finishWithoutEvent()
        gateway.connect()
        withTimeout(10_000) { while (chat.completedLoadCycles.get() == before) delay(5) }
        assertThat(accepted).containsExactly("accepted once")
        assertThat(gateway.count("prompt.submit")).isEqualTo(2)
        assertThat(draft.text).isEqualTo("still drafting")
        compose.onNodeWithText("accepted once").assertExists()
        chat.close()
    }

    @Test
    fun `a disconnect before dispatch leaves a visible failed row and preserves the new draft`() = runBlocking<Unit> {
        val chat = runningChat()
        val draft = ChatDraft().apply { text = "could not send" }
        compose.setContent { HermesTheme { Screen(chat, draft) } }
        gateway.drop()
        compose.onNodeWithContentDescription(app.getString(R.string.common_send)).performClick()
        compose.onNode(hasSetTextAction()).performTextInput("keep me")
        withTimeout(5_000) { checkNotNull(chat.submitCompletion).join() }
        compose.onNodeWithText("could not send").assertExists()
        compose.onNodeWithText(app.getString(R.string.chat_delivery_failed)).assertExists()
        assertThat(draft.text).isEqualTo("keep me")
        assertThat(gateway.count("prompt.submit")).isEqualTo(1)
        chat.close()
    }

    @Test
    fun `idle info before completion cannot move the streaming answer onto a follow-up`() = runBlocking<Unit> {
        val chat = runningChat()
        gateway.delta("first part")
        gateway.event("session.info", JsonObject(mapOf("running" to JsonPrimitive(false))))
        gateway.deliver()
        chat.send("second", emptyList(), fromComposer = true)
        withTimeout(5_000) { checkNotNull(chat.submitCompletion).join() }
        gateway.delta(" and last")
        gateway.complete()
        gateway.start("second")
        gateway.delta("second reply")
        gateway.deliver()
        val answers = chat.state.value.items.filterIsInstance<ChatItem.Assistant>()
        assertThat(answers.takeLast(2).map { it.text }).containsExactly("first part and last", "second reply").inOrder()
        assertThat(answers.dropLast(1).last().streaming).isFalse()
        chat.close()
    }

    @Test
    fun `a legacy refusal detaches the staged picture before the next text`() = runBlocking<Unit> {
        val chat = runningChat(fromComposer = true)
        gateway.beforePrompt = { throw RpcException(4002, "refused", null) }
        chat.send("picture", listOf(LocalAttachment("image.png", "image/png", byteArrayOf(1))), fromComposer = true)
        withTimeout(5_000) { checkNotNull(chat.submitCompletion).join() }
        gateway.beforePrompt = null
        chat.send("text", emptyList(), fromComposer = true)
        withTimeout(5_000) { checkNotNull(chat.submitCompletion).join() }
        assertThat(gateway.calls.single { it.first == "image.detach" }.second.string("path")).isEqualTo("uploads/test.png")
        assertThat(gateway.calls.filter { it.first == "prompt.submit" }.map { it.second.string("text") })
            .containsExactly("first", "picture", "text").inOrder()
        assertThat(chat.state.value.running).isTrue()
        chat.close()
    }

    @Test
    fun `nine pictures use one submission without retaining a second base64 batch`() = runBlocking<Unit> {
        gateway.sessionAuthority = true
        val chat = runningChat(fromComposer = true)
        try {
            gateway.uploadPath = { "uploads/${it.string("filename")}" }
            val pictures = List(9) { index -> LocalAttachment("$index.png", "image/png", ByteArray(300_000) { index.toByte() }) }
            assertThat(chat.send("caption", pictures, fromComposer = true)).isTrue()
            withTimeout(15_000) { checkNotNull(chat.submitCompletion).join() }
            val uploads = gateway.calls.filter { it.first == "image.attach_bytes" }
            assertThat(uploads.map { it.second.string("filename") }).isEqualTo(pictures.map { it.name })
            val sent = gateway.calls.filter { it.first == "prompt.submit" && it.second.string("text") == "caption" }.single()
            uploads.forEachIndexed { i, upload ->
                val bytes = java.util.Base64.getDecoder().decode(checkNotNull(upload.second.string("content_base64")))
                assertThat(bytes.contentEquals(pictures[i].bytes)).isTrue()
            }
            val refs = sent.second["attachments"] as kotlinx.serialization.json.JsonArray
            assertThat(refs.map { (it as JsonObject).string("path") }).isEqualTo(pictures.map { "uploads/${it.name}" })
            val files = chat.state.value.observations.flatMap { it.files }
            assertThat(files).hasSize(9)
            assertThat(files.sumOf { it.base64.length }).isLessThan(64 * 1024)
        } finally {
            chat.close()
        }
    }

    @Test
    fun `canonical files belong only to their submission and an unknown receipt is never retried`() = runBlocking<Unit> {
        gateway.sessionAuthority = true
        gateway.busyMode = "interrupt"
        val chat = runningChat(fromComposer = true)
        gateway.receipt = JsonObject(mapOf("status" to JsonPrimitive("unknown")))
        chat.send("photo", listOf(LocalAttachment("image.png", "image/png", byteArrayOf(1))), fromComposer = true)
        withTimeout(5_000) { checkNotNull(chat.submitCompletion).join() }
        val user = chat.state.value.observations.single { it.standalone }.items.single() as ChatItem.User
        assertThat(user.delivery).isEqualTo(Delivery.UNKNOWN)
        assertThat(gateway.count("session.redirect")).isEqualTo(0)
        gateway.busyMode = "queue"
        chat.send("other", emptyList(), fromComposer = true)
        withTimeout(5_000) { checkNotNull(chat.submitCompletion).join() }
        val prompts = gateway.calls.filter { it.first == "prompt.submit" }.map { it.second }
        assertThat(prompts).hasSize(3)
        assertThat(prompts[1]["attachments"].toString()).contains("uploads/test.png")
        assertThat(prompts[2].containsKey("attachments")).isFalse()
        assertThat(chat.state.value.running).isTrue()
        chat.close()
    }

    @Test
    fun `server pending echoes match identity not identical text`() = runBlocking<Unit> {
        gateway.sessionAuthority = true
        val chat = runningChat(fromComposer = true)
        gateway.receipt = JsonObject(mapOf("status" to JsonPrimitive("queued")))
        chat.send("same", emptyList(), fromComposer = true)
        withTimeout(5_000) { checkNotNull(chat.submitCompletion).join() }
        val id = checkNotNull(gateway.calls.last { it.first == "prompt.submit" }.second.string("submission_id"))
        val entries = listOf(id, "other").map { JsonObject(mapOf("input_id" to JsonPrimitive(it), "text" to JsonPrimitive("same"))) }
        gateway.event("session.info", JsonObject(mapOf("pending" to kotlinx.serialization.json.JsonArray(entries))))
        gateway.deliver()
        assertThat(chat.state.value.pending.map { it.submissionId }).containsExactly(id, "other")
        compose.setContent { HermesTheme { Screen(chat, ChatDraft()) } }
        // Both user bubbles parse their Markdown off the Compose clock.
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("same")).fetchSemanticsNodes().size >= 2 }
        compose.onAllNodes(hasText("same")).assertCountEquals(2)
        assertThat(gateway.count("prompt.submit")).isEqualTo(2)
        chat.close()
    }

    private suspend fun ChatController.submitAndWait(text: String, files: List<LocalAttachment> = emptyList()) {
        send(text, files, fromComposer = true)
        withTimeout(5_000) { checkNotNull(submitCompletion).join() }
    }

    private fun queuedReceipt(id: String) = buildJsonObject {
        put("status", "queued"); put("admission_id", id); put("authority_epoch", 3)
        put("ref", buildJsonObject { put("session_id", "live1") }); put("sequence", 2)
    }

    @Test
    fun `a queued cancellation event settles only its admission and not the executing answer`() = runBlocking<Unit> {
        gateway.sessionAuthority = true
        val chat = runningChat(fromComposer = true)
        gateway.receipt = queuedReceipt("cancel-this")
        chat.submitAndWait("cancel this")
        gateway.delta("still")
        gateway.event("message.complete", buildJsonObject {
            put("outcome", "cancelled"); put("text", ""); put("admission_id", "cancel-this")
        }, admission = "cancel-this", generation = null)
        gateway.delta(" running")
        gateway.deliver()
        val state = chat.state.value
        assertThat(state.running).isTrue()
        val answer = state.items.filterIsInstance<ChatItem.Assistant>().single()
        assertThat(answer.text).isEqualTo("still running")
        assertThat(answer.streaming).isTrue()
        assertThat((state.observations.last { it.standalone }.items.single() as ChatItem.User).delivery).isEqualTo(Delivery.CANCELLED)
        gateway.busyMode = "interrupt"
        chat.submitAndWait("redirect")
        assertThat(gateway.calls.single { it.first == "session.redirect" }.second["execution_generation"]).isEqualTo(JsonPrimitive(7L))
        chat.close()
    }

    @Test
    fun `completion and a queued start overtaking a running resume preserve both answers`() = runBlocking<Unit> {
        gateway.sessionAuthority = true
        val chat = runningChat(fromComposer = true)
        withTimeout(5_000) { checkNotNull(chat.loadCompletion).join() }
        gateway.delta("old answer")
        gateway.receipt = queuedReceipt("next")
        chat.submitAndWait("next prompt")
        val key = chat.state.value.observations.last { it.standalone }.items.single().key
        gateway.drop()
        gateway.afterResume = {
            gateway.afterResume = null
            gateway.complete()
            gateway.event("message.start", admission = "next", generation = 8L)
            gateway.deliver()
        }
        val before = chat.completedLoadCycles.get()
        gateway.connect()
        withTimeout(10_000) { while (chat.completedLoadCycles.get() == before) delay(5) }
        gateway.delta("new answer")
        gateway.deliver()
        val items = chat.state.value.items
        assertThat(items.map { it.key }).contains(key)
        val user = items[items.lastIndex - 1] as ChatItem.User
        assertThat(user.key).isEqualTo(key)
        assertThat(user.delivery).isEqualTo(Delivery.STARTED)
        val old = items[items.lastIndex - 2] as ChatItem.Assistant
        assertThat(old.text).isEqualTo("old answer")
        assertThat(old.streaming).isFalse()
        assertThat((items.last() as ChatItem.Assistant).text).isEqualTo("new answer")
        assertThat(chat.state.value.running).isTrue()
        chat.close()
    }

    @Test
    fun `a queued receipt on the previous connection matches its start after resume`() = runBlocking<Unit> {
        gateway.sessionAuthority = true
        val chat = runningChat(fromComposer = true)
        withTimeout(5_000) { checkNotNull(chat.loadCompletion).join() }
        gateway.receipt = queuedReceipt("survivor")
        chat.submitAndWait("survives")
        val key = chat.state.value.observations.last { it.standalone }.items.single().key
        val before = chat.completedLoadCycles.get()
        gateway.drop()
        gateway.connect()
        withTimeout(10_000) { while (chat.completedLoadCycles.get() == before) delay(5) }
        gateway.complete()
        gateway.event("message.start", admission = "survivor", generation = 8L)
        gateway.delta("new answer")
        gateway.deliver()
        val state = chat.state.value
        assertThat(state.items.map { it.key }).contains(key)
        val user = state.items[state.items.lastIndex - 1] as ChatItem.User
        assertThat(user.key).isEqualTo(key)
        assertThat(user.delivery).isEqualTo(Delivery.STARTED)
        assertThat((state.items.last() as ChatItem.Assistant).text).isEqualTo("new answer")
        chat.close()
    }

    @Test
    fun `a streaming receipt does not certify that the legacy worker claimed a photo`() = runBlocking<Unit> {
        gateway.connect()
        val session = server.session(app, scope, db)
        suspend fun open(): ChatController {
            val chat = ChatController(session, gateway, scope, strings, "s1")
            withTimeout(5_000) { chat.state.first { it.model == "live-model" && !it.loading } }
            return chat
        }
        val first = open()
        first.submitAndWait("photo", listOf(LocalAttachment("photo.png", "image/png", byteArrayOf(1))))
        assertThat(first.state.value.items.filterIsInstance<ChatItem.User>().single().delivery).isEqualTo(Delivery.SENT)
        first.close()
        val next = open()
        next.submitAndWait("different text")
        assertThat(gateway.calls.map { it.first }.filter { it in setOf("image.attach_bytes", "image.detach", "prompt.submit") })
            .containsExactly("image.attach_bytes", "prompt.submit", "image.detach", "prompt.submit").inOrder()
        assertThat(gateway.calls.single { it.first == "image.detach" }.second.string("path")).isEqualTo("uploads/test.png")
        assertThat(gateway.count("prompt.submit")).isEqualTo(2)
        next.close()
    }

    @Test
    fun `an internal RPC error without data leaves delivery unknown without replay`() = runBlocking<Unit> {
        gateway.sessionAuthority = true
        val chat = runningChat(fromComposer = true)
        gateway.beforePrompt = { throw RpcException(-32603, "Internal error", null) }
        chat.submitAndWait("possibly committed")
        val row = chat.state.value.observations.last { it.standalone }
        assertThat((row.items.single() as ChatItem.User).delivery).isEqualTo(Delivery.UNKNOWN)
        assertThat(gateway.count("prompt.submit")).isEqualTo(2)
        chat.close()
    }

    @Test
    fun `a late cancellation leaves a different running answer intact`() = runBlocking<Unit> {
        gateway.sessionAuthority = true
        gateway.connect()
        val chat = chat("s1")
        withTimeout(5_000) { chat.state.first { it.model == "live-model" && !it.loading } }
        gateway.beforePrompt = {
            gateway.event("message.start", admission = "other", generation = 8L)
            gateway.delta("other answer")
            gateway.deliver()
        }
        gateway.receipt = buildJsonObject { put("status", "terminal"); put("outcome", "cancelled") }
        chat.submitAndWait("cancel me")
        val state = chat.state.value
        assertThat(state.items.filterIsInstance<ChatItem.User>().single().delivery).isEqualTo(Delivery.CANCELLED)
        assertThat((state.items.last() as ChatItem.Assistant).text).isEqualTo("other answer")
        assertThat(state.running).isTrue()
        chat.close()
    }

    @Test
    fun `a delayed start already covered by resume cannot retarget a correction`() = runBlocking<Unit> {
        gateway.sessionAuthority = true
        gateway.busyMode = "interrupt"
        val chat = runningChat(fromComposer = true)
        withTimeout(5_000) { checkNotNull(chat.loadCompletion).join() }
        gateway.drop()
        val covered = gateway.latestSeq
        val before = chat.completedLoadCycles.get()
        gateway.connect()
        withTimeout(10_000) { while (chat.completedLoadCycles.get() == before) delay(5) }
        gateway.eventLate(gateway.transport.value, "message.start", buildJsonObject { put("execution_generation", 6L) }, covered)
        gateway.deliver()
        chat.submitAndWait("current")
        assertThat(gateway.calls.single { it.first == "session.redirect" }.second["execution_generation"]).isEqualTo(JsonPrimitive(7L))
        chat.close()
    }

    @Test
    fun `reopening a legacy chat detaches an unclaimed upload before sending text`() = runBlocking<Unit> {
        gateway.connect()
        val session = server.session(app, scope, db)
        suspend fun open(): ChatController {
            val chat = ChatController(session, gateway, scope, strings, "s1")
            withTimeout(5_000) { chat.state.first { it.model == "live-model" && !it.loading } }
            return chat
        }
        val first = open()
        gateway.beforePrompt = { throw java.io.IOException("lost before handler") }
        first.submitAndWait("photo", listOf(LocalAttachment("photo.png", "image/png", byteArrayOf(1))))
        assertThat(gateway.count("image.attach_bytes")).isEqualTo(1)
        first.close()
        gateway.beforePrompt = null
        val next = open()
        next.submitAndWait("unrelated")
        assertThat(gateway.calls.map { it.first }.filter { it in setOf("image.attach_bytes", "image.detach", "prompt.submit") })
            .containsExactly("image.attach_bytes", "prompt.submit", "image.detach", "prompt.submit").inOrder()
        assertThat(gateway.calls.single { it.first == "image.detach" }.second.string("path")).isEqualTo("uploads/test.png")
        next.close()
    }

    @Test
    fun `server pending status updates a locally queued bubble without duplicating it`() = runBlocking<Unit> {
        gateway.sessionAuthority = true
        val chat = runningChat(fromComposer = true)
        gateway.receipt = buildJsonObject { put("status", "queued") }
        chat.submitAndWait("local prompt")
        val id = checkNotNull(gateway.calls.last { it.first == "prompt.submit" }.second.string("submission_id"))
        val entry = buildJsonObject { put("input_id", id); put("text", "local prompt"); put("status", "started") }
        gateway.event("session.info", buildJsonObject { put("pending", kotlinx.serialization.json.JsonArray(listOf(entry))) })
        gateway.deliver()
        assertThat(chat.state.value.pending.single().delivery).isEqualTo(Delivery.STARTED)
        compose.setContent { HermesTheme { Screen(chat, ChatDraft()) } }
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("local prompt")).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodes(hasText("local prompt")).assertCountEquals(1)
        compose.onNodeWithText(app.getString(R.string.chat_delivery_started)).assertExists()
        compose.onNodeWithText(app.getString(R.string.chat_delivery_queued)).assertDoesNotExist()
        chat.close()
    }

    @Test
    fun `a lost legacy upload response cannot leak a picture into the next send`() = runBlocking<Unit> {
        val chat = runningChat(fromComposer = true)
        // SENT can be visible while the first submit still holds the legacy staging lock.
        withTimeout(5_000) { checkNotNull(chat.submitCompletion).join() }
        gateway.uploadFailure = java.io.IOException("upload reply lost")
        chat.submitAndWait("photo", listOf(LocalAttachment("photo.png", "image/png", byteArrayOf(1))))
        assertThat(gateway.count("image.attach_bytes")).isEqualTo(1)
        gateway.uploadFailure = null
        chat.submitAndWait("unrelated")
        assertThat(gateway.count("prompt.submit")).isEqualTo(1)
        assertThat(chat.state.value.observations.flatMap { it.files }.map { it.name }).contains("photo.png")
        chat.close()
    }

    @Test
    fun `post commit failures stay unknown and are not replayed`() = runBlocking<Unit> {
        val chat = runningChat(fromComposer = true)
        for (reason in listOf("storage_unavailable", "internal_error", "SESSION_OWNER_UNCONFIRMED")) {
            gateway.beforePrompt = { throw RpcException(4090, reason, buildJsonObject { put("reason", reason) }) }
            chat.submitAndWait(reason)
            val row = chat.state.value.observations.last { it.standalone }
            assertThat((row.items.single() as ChatItem.User).delivery).isEqualTo(Delivery.UNKNOWN)
        }
        assertThat(gateway.count("prompt.submit")).isEqualTo(4)
        chat.close()
    }

    @Test
    fun `a missing binding is replaced only for the next explicit send`() = runBlocking<Unit> {
        val chat = runningChat(fromComposer = true)
        val resumes = gateway.count("session.resume")
        gateway.beforePrompt = { throw RpcException(4001, "no such session", null) }
        chat.submitAndWait("expired")
        assertThat(gateway.count("prompt.submit")).isEqualTo(2)
        gateway.beforePrompt = null
        chat.submitAndWait("next")
        assertThat(gateway.count("session.resume")).isGreaterThan(resumes)
        assertThat(gateway.count("prompt.submit")).isEqualTo(3)
        chat.close()
    }

    @Test
    fun `start before admission reply places its user ahead of its own answer`() = runBlocking<Unit> {
        gateway.sessionAuthority = true
        val chat = runningChat(fromComposer = true)
        gateway.receipt = buildJsonObject {
            put("status", "queued"); put("admission_id", "admitted"); put("authority_epoch", 3)
            put("ref", buildJsonObject { put("session_id", "live1") }); put("sequence", 2)
        }
        gateway.beforePrompt = {
            gateway.complete()
            gateway.event("message.start", admission = "admitted", generation = 8L)
            gateway.delta("new answer")
            gateway.deliver()
        }
        chat.submitAndWait("second")
        val items = chat.state.value.items
        val user = items.filterIsInstance<ChatItem.User>().single { it.text == "second" }
        assertThat(user.delivery).isEqualTo(Delivery.STARTED)
        assertThat(items[items.lastIndex - 1]).isEqualTo(user)
        assertThat((items.last() as ChatItem.Assistant).text).isEqualTo("new answer")
        chat.close()
    }

    @Test
    fun `a later start claims only the matching admitted prompt once`() = runBlocking<Unit> {
        gateway.sessionAuthority = true
        val chat = runningChat(fromComposer = true)
        gateway.receipt = buildJsonObject {
            put("status", "queued"); put("admission_id", "mine"); put("authority_epoch", 3)
            put("ref", buildJsonObject { put("session_id", "live1") }); put("sequence", 2)
        }
        chat.submitAndWait("second")
        gateway.complete()
        gateway.event("message.start", admission = "other", generation = 8L)
        gateway.deliver()
        assertThat(chat.state.value.items.filterIsInstance<ChatItem.User>().any { it.text == "second" }).isFalse()
        gateway.complete()
        repeat(2) { gateway.event("message.start", admission = "mine", generation = 9L) }
        gateway.delta("my answer")
        gateway.deliver()
        val items = chat.state.value.items
        val user = items.filterIsInstance<ChatItem.User>().single { it.text == "second" }
        assertThat(user.delivery).isEqualTo(Delivery.STARTED)
        assertThat(items[items.lastIndex - 1]).isEqualTo(user)
        assertThat((items.last() as ChatItem.Assistant).text).isEqualTo("my answer")
        chat.close()
    }

    @Test
    fun `pending and terminal replies show their actual status`() = runBlocking<Unit> {
        gateway.sessionAuthority = true
        val chat = runningChat(fromComposer = true)
        val rows = listOf("started", "unknown", "queued").map { status -> buildJsonObject {
            put("input_id", status); put("text", status); put("status", status); put("admission_id", "id-$status")
        } }
        gateway.event("session.info", buildJsonObject { put("pending", kotlinx.serialization.json.JsonArray(rows)) })
        gateway.deliver()
        assertThat(chat.state.value.pending.map { it.delivery }).containsExactly(Delivery.STARTED, Delivery.UNKNOWN, Delivery.QUEUED).inOrder()
        gateway.receipt = buildJsonObject { put("status", "terminal"); put("outcome", "cancelled") }
        chat.submitAndWait("cancelled")
        val row = chat.state.value.observations.last { it.standalone }
        assertThat((row.items.single() as ChatItem.User).delivery).isEqualTo(Delivery.valueOf("CANCELLED"))
        chat.close()
    }

    @Test
    fun `a newer busy generation overtaking resume selects the current correction target`() = runBlocking<Unit> {
        gateway.sessionAuthority = true
        gateway.busyMode = "interrupt"
        val chat = runningChat(fromComposer = true)
        gateway.drop()
        gateway.afterResume = {
            gateway.afterResume = null
            gateway.event("message.start", generation = 8L)
            gateway.event("session.info", buildJsonObject { put("running", true); put("execution_generation", 9L) })
            gateway.deliver()
        }
        val before = chat.completedLoadCycles.get()
        gateway.connect()
        withTimeout(10_000) { while (chat.completedLoadCycles.get() == before) delay(5) }
        chat.submitAndWait("change")
        assertThat(gateway.calls.single { it.first == "session.redirect" }.second["execution_generation"]).isEqualTo(JsonPrimitive(9L))
        chat.close()
    }

    @Test
    fun `two steers stay between the updates they separate`() = runBlocking<Unit> {
        gateway.sessionAuthority = true
        gateway.busyMode = "steer"
        val chat = runningChat(fromComposer = true)
        suspend fun steer(text: String) {
            gateway.deliver()
            gateway.correction = buildJsonObject {
                put("status", "queued"); put("execution_generation", 7L); put("text", text)
            }
            chat.submitAndWait(text)
        }
        fun visible() = displayedItems(chat.state.value).flatMap { item ->
            when (item) {
                is ChatItem.User -> listOf(item.text)
                is ChatItem.Assistant -> item.parts.filterIsInstance<Part.Text>().map { it.text }
                else -> emptyList()
            }
        }.dropWhile { it != "first" }
        gateway.event("message.interim", buildJsonObject { put("text", "progress") })
        steer("one")
        gateway.delta("middle")
        steer("two")
        gateway.delta("end")
        gateway.deliver()
        val expected = listOf("first", "progress", "one", "middle", "two", "end")
        assertThat(visible()).containsExactlyElementsIn(expected).inOrder()
        gateway.complete()
        gateway.deliver()
        assertThat(visible()).containsExactlyElementsIn(expected).inOrder()
        assertThat(gateway.count("session.steer")).isEqualTo(2)
        assertThat(gateway.count("prompt.submit")).isEqualTo(1)
        chat.close()
    }

    @Test
    fun `redirects stay in the stored turn after refresh and reopen`() = runBlocking<Unit> {
        gateway.sessionAuthority = true
        gateway.busyMode = "interrupt"
        gateway.connect()
        val session = server.session(app, scope, db)
        suspend fun open(): ChatController {
            val chat = ChatController(session, gateway, scope, strings, "s1")
            withTimeout(10_000) { while (chat.completedLoadCycles.get() == 0L) delay(5) }
            return chat
        }
        val chat = open()
        chat.submitAndWait("first")
        val id = checkNotNull(gateway.calls.single { it.first == "prompt.submit" }.second.string("submission_id"))
        gateway.start("first")
        gateway.delta("before")
        gateway.deliver()
        chat.submitAndWait("change")
        gateway.delta("after")
        gateway.complete()
        gateway.deliver()
        server.messages = """{"session_id":"s1","profile":"synthetic","messages":[
            {"id":1,"role":"user","content":"first","display_metadata":{"submission_id":"$id"}},
            {"id":2,"role":"assistant","content":"before"},
            {"id":3,"role":"user","display_kind":"steer","display_content":"change","content":"wrapped"},
            {"id":4,"role":"assistant","content":"after"},
            {"id":5,"role":"user","content":"change"},
            {"id":6,"role":"assistant","content":"later"}]}"""
        fun checkOrder(current: ChatController) {
            val items = displayedItems(current.state.value)
            assertThat(items.map { if (it is ChatItem.User) it.text else (it as ChatItem.Assistant).text })
                .containsExactly("first", "before", "change", "after", "change", "later").inOrder()
            assertThat((items[2] as ChatItem.User).delivery).isEqualTo(Delivery.REDIRECTED)
            assertThat((items[4] as ChatItem.User).delivery).isEqualTo(Delivery.SENT)
        }
        chat.refreshHistory()
        withTimeout(10_000) { chat.state.first { it.historyRefresh > 0 } }
        checkOrder(chat)
        chat.close()
        val reopened = open()
        checkOrder(reopened)
        assertThat(gateway.count("session.redirect")).isEqualTo(1)
        reopened.close()
    }

    @Test
    fun `send boundary survives delayed delivery and late reasoning`() = runBlocking<Unit> {
        val chat = runningChat(fromComposer = true)
        gateway.delta("before")
        gateway.deliver()
        gateway.receipt = buildJsonObject { put("status", "redirected") }
        var pending: List<ChatItem> = emptyList()
        gateway.beforePrompt = {
            gateway.delta("after")
            gateway.deliver()
            pending = displayedItems(chat.state.value).takeLast(3)
        }
        chat.submitAndWait("new direction")
        assertThat((pending[1] as? ChatItem.User)?.delivery).isEqualTo(Delivery.SENDING)
        gateway.event("reasoning.available", buildJsonObject { put("text", "late") })
        gateway.deliver()
        val rows = displayedItems(chat.state.value)
        assertThat(rows.filterIsInstance<ChatItem.Assistant>().map { it.text }).containsExactly("before", "after").inOrder()
        assertThat((rows[rows.lastIndex - 1] as ChatItem.User).delivery).isEqualTo(Delivery.REDIRECTED)
        chat.close()
    }

    @Test
    fun `a rewritten final and history without interim rows keep both corrections in place`() = runBlocking<Unit> {
        gateway.sessionAuthority = true
        gateway.busyMode = "interrupt"
        val chat = runningChat(fromComposer = true)
        gateway.event("message.interim", buildJsonObject { put("text", "progress") })
        gateway.deliver()
        chat.submitAndWait("one")
        gateway.delta("draft")
        gateway.deliver()
        chat.submitAndWait("two")
        gateway.event("message.complete", buildJsonObject { put("text", "replacement") })
        gateway.deliver()
        val state = chat.state.value
        val prompt = state.items.filterIsInstance<ChatItem.User>().single()
        val final = ChatItem.Assistant("a2", listOf(Part.Text("replacement")), false)
        val stored = listOf(prompt.copy(key = "u1", rowId = 1L), final)
        for (snapshot in listOf(state, state.copy(items = stored, storedHistory = stored))) {
            val rows = displayedItems(snapshot)
            assertThat(rows.flatMap { item -> when (item) {
                is ChatItem.User -> listOf(item.text)
                is ChatItem.Assistant -> item.parts.filterIsInstance<Part.Text>().map { it.text }
                else -> emptyList()
            } }).containsExactly("first", "progress", "one", "draft", "two", "replacement").inOrder()
            assertThat(rows.map { it.key }).containsNoDuplicates()
        }
        chat.close()
    }

    @Test
    fun `same steer text at a later boundary does not absorb a local correction`() = runBlocking<Unit> {
        gateway.sessionAuthority = true
        gateway.busyMode = "interrupt"
        val chat = runningChat(fromComposer = true)
        gateway.delta("before")
        gateway.deliver()
        chat.submitAndWait("again")
        val state = chat.state.value
        val prompt = state.items.filterIsInstance<ChatItem.User>().single()
        val stored = listOf(
            prompt.copy(key = "u1", rowId = 1L),
            ChatItem.Assistant("a2", listOf(Part.Text("before")), false),
            ChatItem.Assistant("a3", listOf(Part.Text("later")), false),
            ChatItem.User("u4", "again", emptyList(), rowId = 4L, steer = true),
            ChatItem.Assistant("a5", listOf(Part.Text("after")), false),
        )
        val rows = displayedItems(state.copy(items = stored, storedHistory = stored))
        assertThat(rows.filterIsInstance<ChatItem.User>().map { it.delivery })
            .containsExactly(Delivery.SENT, Delivery.REDIRECTED, Delivery.SENT).inOrder()
        chat.close()
    }

    @Test
    fun `a live text prefix spans multiple saved answer rows`() = runBlocking<Unit> {
        gateway.sessionAuthority = true
        gateway.busyMode = "interrupt"
        val chat = runningChat(fromComposer = true)
        gateway.delta("before")
        gateway.delta("middle")
        gateway.deliver()
        chat.submitAndWait("change")
        gateway.delta("end")
        gateway.complete()
        gateway.deliver()
        val state = chat.state.value
        val prompt = state.items.filterIsInstance<ChatItem.User>().single()
        val stored = listOf(prompt.copy(key = "u1", rowId = 1L)) + listOf("before", "middle", "end").mapIndexed { i, text ->
            ChatItem.Assistant("a${i + 2}", listOf(Part.Text(text)), false)
        }
        val rows = displayedItems(state.copy(items = stored, storedHistory = stored))
        assertThat(rows.map { if (it is ChatItem.User) it.text else (it as ChatItem.Assistant).text })
            .containsExactly("first", "before", "middle", "change", "end").inOrder()
        chat.close()
    }

    @Test
    fun `redirect checkpoint from history is not a second user message`() = runBlocking<Unit> {
        gateway.sessionAuthority = true
        gateway.busyMode = "interrupt"
        val chat = runningChat(fromComposer = true)
        gateway.delta("before")
        gateway.deliver()
        chat.submitAndWait("change")
        gateway.delta("after")
        gateway.complete()
        gateway.deliver()
        val state = chat.state.value
        val prompt = state.items.filterIsInstance<ChatItem.User>().single()
        val redirect = ChatApi.message(buildJsonObject {
            put("id", 3); put("role", "user"); put("content", "change")
            put("api_content", "[Context from the interrupted assistant response]\n" +
                "[This response was interrupted by a user correction.]\n\nVisible response before the interruption:\n\nbefore\n\nchange")
        })
        val stored = listOf(prompt.copy(key = "u1", rowId = 1L),
            ChatItem.Assistant("a2", listOf(Part.Text("before")), false),
            transcriptOf(listOf(redirect)).single(),
            ChatItem.Assistant("a4", listOf(Part.Text("after")), false))
        val rows = displayedItems(state.copy(items = stored, storedHistory = stored))
        assertThat(rows.map { if (it is ChatItem.User) it.text else (it as ChatItem.Assistant).text })
            .containsExactly("first", "before", "change", "after").inOrder()
        assertThat((rows[2] as ChatItem.User).delivery).isEqualTo(Delivery.REDIRECTED)
        chat.close()
    }

    private fun correction(prompt: ChatItem.User, answer: ChatItem.Assistant, text: String, delivery: Delivery = Delivery.STEERED) =
        LocalObservation(profile = "test", lineage = "test", session = "s1", generation = 1L, standalone = true,
            items = listOf(ChatItem.User("local:$text", text, emptyList(), delivery = delivery, submissionId = text)),
            point = correctionPoint(listOf(prompt, answer.copy(key = "stream", streaming = true))))

    @Test
    fun `old corrections stay with their history page instead of following a newer live answer`() {
        val prompt = ChatItem.User("u1", "first", emptyList(), rowId = 1L, time = 10.0)
        val before = ChatItem.Assistant("a2", listOf(Part.Text("before")), false, time = 12.0)
        val legacy = correction(prompt, before, "one", Delivery.REDIRECTED).copy(point = null, created = 20_000L)
        val detached = correction(prompt.copy(key = "old-local", rowId = null), before, "two").copy(created = 30_000L)
        val newer = ChatItem.User("u7", "next", emptyList(), rowId = 7L, time = 100.0)
        val live = ChatItem.Assistant("live", listOf(Part.Text("working")), true, time = 101.0)
        val recent = ChatState(items = listOf(newer, live), storedHistory = listOf(newer), hasEarlier = true,
            observations = listOf(legacy, detached))
        val earlier = listOf(prompt, before,
            ChatItem.User("u3", "one", emptyList(), rowId = 3L, time = 20.5, steer = true),
            ChatItem.Assistant("a4", listOf(Part.Text("middle")), false, time = 24.0),
            ChatItem.User("u5", "two", emptyList(), rowId = 5L, time = 30.5, steer = true),
            ChatItem.Assistant("a6", listOf(Part.Text("after")), false, time = 35.0))
        val loaded = recent.copy(storedHistory = earlier + newer, hasEarlier = false)
        assertThat(listOf(recent, loaded).map { state -> displayedItems(state).map { it.key } })
            .containsExactly(listOf("u7", "live"), listOf("u1", "a2", "u3", "a4", "u5", "a6", "u7", "live")).inOrder()
    }

    @Test
    fun `unanchored display keeps distinct submissions and does not borrow another client receipt`() {
        val prompt = ChatItem.User("u1", "first", emptyList(), rowId = 1L, time = 10.0)
        val live = ChatItem.Assistant("live", listOf(Part.Text("working")), true, time = 100.0)
        val legacy = correction(prompt, live, "again", Delivery.REDIRECTED).copy(point = null, created = 20_000L)
        val other = ChatItem.User("u2", "again", emptyList(), rowId = 2L, steer = true, time = 20.5)
        val queued = ChatItem.User("pending:other", "again", emptyList(), delivery = Delivery.QUEUED, submissionId = "other")
        for (row in listOf(other.copy(steer = false), other.copy(submissionId = "other"), other.copy(time = 80.0))) {
            val state = ChatState(items = listOf(prompt, row, live), storedHistory = listOf(prompt, row),
                observations = listOf(legacy), pending = listOf(queued))
            val shown = displayedItems(state)
            assertThat(shown.take(4).map { it.key }).containsExactly("u1", "local:again", "u2", "live").inOrder()
            assertThat(shown[2]).isEqualTo(row)
            assertThat(shown.count { it is ChatItem.User && it.submissionId == "other" }).isEqualTo(1)
        }
    }

    @Test
    fun `cached and fetched partial pages defer the same earlier correction`() {
        val prompt = ChatItem.User("u7", "next", emptyList(), rowId = 7L, time = 100.0)
        val live = ChatItem.Assistant("live", emptyList(), true, time = 101.0)
        val legacy = correction(prompt, live, "old").copy(point = null, created = 20_000L)
        val cached = ChatState(items = listOf(prompt), hasEarlier = true, observations = listOf(legacy))
        assertThat(displayedItems(cached)).containsExactly(prompt)
        assertThat(displayedItems(cached.copy(storedHistory = cached.items))).containsExactly(prompt)
    }

    @Test
    fun `an optimistic send cannot mask the stored neighbor of an old correction`() {
        val prompt = ChatItem.User("u1", "first", emptyList(), rowId = 1L, time = 10.0)
        val echo = ChatItem.User("u2", "old", emptyList(), rowId = 2L, time = 20.5, steer = true)
        val live = ChatItem.Assistant("live", emptyList(), true)
        val legacy = correction(prompt, live, "old").copy(point = null, created = 20_000L)
        val sending = correction(prompt, live, "new", Delivery.SENDING).copy(
            point = correctionPoint(listOf(prompt)), created = 50_000L,
            items = listOf(ChatItem.User("local:new", "new", emptyList(), time = 50.0,
                delivery = Delivery.SENDING, submissionId = "new")))
        val shown = displayedItems(ChatState(items = listOf(prompt), storedHistory = listOf(prompt, echo),
            observations = listOf(legacy, sending)))
        assertThat(shown.map { it.key }).containsExactly("u1", "u2", "local:new")
        assertThat(shown).contains(echo)
    }

    @Test
    fun `saved reasoning after a correction stays below it`() {
        val prompt = ChatItem.User("u1", "first", emptyList(), rowId = 1L)
        val before = ChatItem.Assistant("a2", listOf(Part.Reasoning("old"), Part.Text("before")), false)
        val after = ChatItem.Assistant("a3", listOf(Part.Reasoning("new"), Part.Text("after")), false)
        val rows = displayedItems(ChatState(items = listOf(prompt, before, after),
            observations = listOf(correction(prompt, before, "one"))))
        assertThat(rows.map { it.key }).containsExactly("u1", "a2", "local:one", "a3").inOrder()
        assertThat((rows.last() as ChatItem.Assistant).parts).isEqualTo(after.parts)
    }

    @Test
    fun `an echo before acknowledgement keeps one pending correction`() {
        val prompt = ChatItem.User("u1", "first", emptyList(), rowId = 1L)
        val before = ChatItem.Assistant("a2", listOf(Part.Text("before")), false)
        val echo = ChatItem.User("u3", "one", emptyList(), rowId = 3L, steer = true)
        val rows = displayedItems(ChatState(items = listOf(prompt, before, echo),
            observations = listOf(correction(prompt, before, "one", Delivery.SENDING))))
        assertThat(rows).hasSize(3)
        assertThat((rows.last() as ChatItem.User).delivery).isEqualTo(Delivery.SENDING)
    }

    @Test
    fun `a resumed correction can anchor to the preceding stored steer`() {
        val prompt = ChatItem.User("u1", "first", emptyList(), rowId = 1L)
        val before = ChatItem.Assistant("a2", listOf(Part.Text("before")), false)
        val one = ChatItem.User("u3", "one", emptyList(), rowId = 3L, steer = true)
        val middle = ChatItem.Assistant("a4", listOf(Part.Text("middle")), false)
        val two = ChatItem.User("u5", "two", emptyList(), rowId = 5L, steer = true)
        val rows = displayedItems(ChatState(items = listOf(prompt, before, one, middle, two),
            observations = listOf(correction(prompt, before, "one"), correction(one, middle, "two"))))
        assertThat(rows.filterIsInstance<ChatItem.User>().map { it.delivery })
            .containsExactly(Delivery.SENT, Delivery.STEERED, Delivery.STEERED).inOrder()
    }

    @Test
    fun `redirect checkpoint ignores outer whitespace trimmed by the server`() {
        val prompt = ChatItem.User("u1", "first", emptyList(), rowId = 1L)
        val before = ChatItem.Assistant("a2", listOf(Part.Text("before")), false)
        val live = before.copy(parts = listOf(Part.Text("before\n")))
        val echo = ChatItem.User("u3", "one", emptyList(), rowId = 3L, steer = true)
        val rows = displayedItems(ChatState(items = listOf(prompt, before, echo),
            observations = listOf(correction(prompt, live, "one", Delivery.REDIRECTED))))
        assertThat(rows).hasSize(3)
        assertThat((rows.last() as ChatItem.User).delivery).isEqualTo(Delivery.REDIRECTED)
    }

    @Test
    fun `extra saved reasoning does not consume a later visible block`() {
        val prompt = ChatItem.User("u1", "first", emptyList(), rowId = 1L)
        val live = ChatItem.Assistant("stream", listOf(Part.Text("before"), Part.Reasoning("B"), Part.Text("middle")), true)
        val one = ChatItem.Assistant("a2", listOf(Part.Reasoning("A"), Part.Text("before")), false)
        val two = ChatItem.Assistant("a3", listOf(Part.Reasoning("B"), Part.Text("middleafter")), false)
        for (answers in listOf(listOf(one, two), listOf(one.copy(parts = one.parts + two.parts)))) {
            val rows = displayedItems(ChatState(items = listOf(prompt) + answers,
                observations = listOf(correction(prompt, live, "change"))))
            val before = rows.takeWhile { it.key != "local:change" }.filterIsInstance<ChatItem.Assistant>()
            assertThat(before.flatMap { it.parts }).containsExactly(Part.Reasoning("A"), Part.Text("before"),
                Part.Reasoning("B"), Part.Text("middle")).inOrder()
            assertThat((rows.last() as ChatItem.Assistant).parts).containsExactly(Part.Text("after"))
        }
    }

    @Test
    fun `queued steer is a live correction not a queued prompt`() = runBlocking<Unit> {
        gateway.sessionAuthority = true
        gateway.busyMode = "steer"
        val chat = runningChat(fromComposer = true)
        gateway.correction = JsonObject(mapOf(
            "status" to JsonPrimitive("queued"), "execution_generation" to JsonPrimitive(7L), "text" to JsonPrimitive("note"),
        ))
        chat.send("note", emptyList(), fromComposer = true)
        withTimeout(5_000) { checkNotNull(chat.submitCompletion).join() }
        val row = chat.state.value.observations.single { it.standalone }
        assertThat((row.items.single() as ChatItem.User).delivery).isEqualTo(Delivery.STEERED)
        assertThat(row.bindings.none { it.admissible }).isTrue()
        assertThat(gateway.count("prompt.submit")).isEqualTo(1)
        assertThat(chat.state.value.running).isTrue()
        chat.close()
    }

    @Test
    fun `steer uses the active generation and retries only a proven non-delivery`() = runBlocking<Unit> {
        gateway.sessionAuthority = true
        gateway.busyMode = "steer"
        val chat = runningChat(fromComposer = true)
        gateway.correction = JsonObject(mapOf("status" to JsonPrimitive("rejected")))
        chat.send("ambiguous", emptyList(), fromComposer = true)
        withTimeout(5_000) { checkNotNull(chat.submitCompletion).join() }
        assertThat(gateway.count("prompt.submit")).isEqualTo(1)
        gateway.correction = JsonObject(mapOf(
            "status" to JsonPrimitive("rejected"), "delivered" to JsonPrimitive(false),
            "execution_generation" to JsonPrimitive(7L), "text" to JsonPrimitive("next"),
        ))
        chat.send("next", emptyList(), fromComposer = true)
        withTimeout(5_000) { checkNotNull(chat.submitCompletion).join() }
        assertThat(gateway.count("session.steer")).isEqualTo(2)
        assertThat(gateway.calls.filter { it.first == "prompt.submit" }.map { it.second.string("text") }).containsExactly("first", "next").inOrder()
        assertThat(chat.state.value.running).isTrue()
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
