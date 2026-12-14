package org.evsyukov.hermes.ui

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.os.Looper
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import org.evsyukov.hermes.AppStrings
import org.evsyukov.hermes.MainActivity
import org.evsyukov.hermes.background.Notifications
import org.evsyukov.hermes.chat.ChatController
import org.evsyukov.hermes.chat.ChatItem
import org.evsyukov.hermes.chat.Delivery
import org.evsyukov.hermes.chat.LiveGateway
import org.evsyukov.hermes.chat.LiveServer
import org.evsyukov.hermes.chat.TranscriptRow
import org.evsyukov.hermes.data.cache.ReadingPosition
import org.evsyukov.hermes.data.remote.HermesJson
import org.evsyukov.hermes.data.server.ServerProfile
import org.evsyukov.hermes.data.settings.Settings
import org.evsyukov.hermes.ui.chat.ChatDraft
import org.evsyukov.hermes.ui.chat.ChatScreen
import org.evsyukov.hermes.ui.chat.readingIndex
import org.evsyukov.hermes.ui.theme.HermesTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = "w411dp-h891dp", application = Application::class)
class ReadingPositionTest {
    @get:Rule val compose = createComposeRule()

    @Test fun `exact server row takes priority over a retained live copy`() {
        val answer = ChatItem.Assistant("a11", emptyList(), streaming = false)
        val stored = TranscriptRow.Message(answer)
        val live = TranscriptRow.Message(answer.copy(key = "live:1", alternateRowIds = listOf(11L)))
        val saved = ReadingPosition("a11", 37)
        assertThat(listOf(live).readingIndex(saved)).isEqualTo(0)
        assertThat(listOf(live, stored).readingIndex(saved)).isEqualTo(1)
        assertThat(listOf(stored, live).readingIndex(saved)).isEqualTo(0)
    }

    @Test fun `reopen inside a completed live answer after another turn`() = liveAnswer(ReadingCase.REOPEN)

    @Test fun `an incoming card keeps the reader on the retained live copy`() = liveAnswer(ReadingCase.LIVE)

    @Test fun `an incoming card keeps the reader on the stored copy`() = liveAnswer(ReadingCase.STORED)

    @Test fun `an incoming card keeps the reader inside a reply without a receipt`() = liveAnswer(ReadingCase.LEGACY)

    private enum class ReadingCase { REOPEN, LIVE, STORED, LEGACY }

    private fun liveAnswer(case: ReadingCase) {
        val retained = case == ReadingCase.LIVE || case == ReadingCase.STORED
        val app = ApplicationProvider.getApplicationContext<Application>()
        val gateway = LiveGateway()
        val server = LiveServer(gateway)
        val db = LiveServer.database(app)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val session = server.session(app, scope, db)
            fun controller() = ChatController(session, gateway, scope, AppStrings(app.resources), "s1")
            runBlocking {
                gateway.connect()
                gateway.start("Earlier")
                gateway.delta("First answer")
                gateway.complete()
            }
            val first = controller()
            val draft = ChatDraft()
            var current by mutableStateOf<ChatController?>(first)
            compose.setContent {
                val chat = current ?: return@setContent
                HermesTheme {
                    ChatScreen(chat, Settings(), "Home", true, {}, {}, {}, { null }, { error("not opened") },
                        {}, { c, shown -> c.setVisible(shown) }, remember(chat) { if (chat === first) draft else ChatDraft() })
                }
            }
            val answer = "Long reply" + " more words".repeat(400)
            runBlocking {
                withTimeout(10_000) {
                    first.state.first { !it.loading && it.items.lastOrNull()?.key == "a2" }
                    gateway.awaitEventCollector()
                    if (retained) {
                        // LiveGateway acknowledges the submit without a row ID, so both copies survive reload.
                        first.send("Next", emptyList())
                        first.state.first { (it.items.lastOrNull() as? ChatItem.User)?.delivery == Delivery.SENT }
                    }
                    gateway.start("Next")
                    gateway.delta(answer)
                    gateway.complete(receipt = case != ReadingCase.LEGACY)
                    gateway.deliver()
                    first.state.first { (it.items.lastOrNull() as? ChatItem.Assistant)?.let { row ->
                        !row.streaming && row.text == answer && row.key.startsWith("live")
                    } == true }
                }
            }
            val list = compose.onNodeWithTag("transcript")
            val liveKey = first.state.value.items.last().key
            fun index(key: String) = list.fetchSemanticsNode().config[SemanticsProperties.IndexForKey](key)
            val answers = compose.onAllNodesWithText("Long reply", substring = true)
            if (retained) {
                first.reload()
                compose.waitUntil(10_000) { !first.state.value.loading && index("a4") >= 0 }
                assertThat(index(liveKey)).isEqualTo(0)
                assertThat(index("a4")).isGreaterThan(0)
                if (case == ReadingCase.STORED) {
                    // Compose the stored Markdown before placing its measured row at the edge.
                    list.performScrollToIndex(index("a4"))
                    compose.waitUntil(10_000) { answers.fetchSemanticsNodes().isNotEmpty() }
                    list.performScrollToIndex(index("a4"))
                }
            }
            fun visibleAnswer() = answers.fetchSemanticsNodes().indices.map { answers[it] }.singleOrNull { it.isDisplayed() }
            fun offset(): Float {
                try {
                    compose.waitUntil(10_000) { visibleAnswer() != null }
                } catch (failure: Throwable) {
                    val nodes = answers.fetchSemanticsNodes().map { it.boundsInRoot }
                    throw AssertionError("Expected one visible answer: $nodes, position=${first.readingPosition}", failure)
                }
                val text = checkNotNull(visibleAnswer()).assertIsDisplayed()
                return list.fetchSemanticsNode().boundsInRoot.bottom - text.fetchSemanticsNode().positionInRoot.y
            }
            if (case == ReadingCase.LEGACY) {
                offset()
                runBlocking {
                    gateway.start("Later")
                    gateway.delta("Later reply" + " extra words".repeat(400))
                    gateway.complete(receipt = true)
                    gateway.deliver()
                }
                compose.waitUntil(10_000) { compose.onNodeWithText("Later reply", substring = true).isDisplayed() }
                list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 37f) }
                compose.waitForIdle()
                assertThat(first.readingPosition).isEqualTo(ReadingPosition("a6", 37))
                assertThat(index(liveKey)).isGreaterThan(0)
                list.performScrollToIndex(index(liveKey))
                offset() // The first placement can be clamped while Markdown is still a placeholder.
                list.performScrollToIndex(index(liveKey))
            }
            val before = offset()
            list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 137f) }
            compose.waitForIdle()
            val expected = offset()
            assertThat(expected).isNotEqualTo(before)
            if (case == ReadingCase.LEGACY) {
                assertThat(compose.onNodeWithText("Later reply", substring = true).isDisplayed()).isFalse()
            }
            if (case != ReadingCase.REOPEN) {
                if (retained) assertThat(first.readingPosition).isEqualTo(ReadingPosition("a4", 137))
                val beforeCard = index(liveKey)
                val card = HermesJson.parseToJsonElement("""{"op_id":"op9","seq":1,"deadline_at":1800000000,"timeout_seconds":600,"tool_call_id":"call_9","targets":[
                    {"name":"mail","kind":"connector","action":"connect","state":"initiated","connect_url":"https://connect.example/mail"}]}""")
                runBlocking {
                    gateway.event("connection.request", card.jsonObject)
                    gateway.deliver()
                }
                compose.waitUntil(10_000) { index("connection:op9") == 0 }
                assertThat(offset()).isEqualTo(expected)
                val liveIndex = index(liveKey)
                assertThat(liveIndex).isEqualTo(beforeCard + 1)
                if (retained) assertThat(index("a4")).isGreaterThan(liveIndex)
                val expectedIndex = if (case == ReadingCase.STORED) index("a4") else liveIndex
                compose.runOnIdle { first.close(); current = null }
                compose.waitForIdle()
                // Same text and offset on the other copy would mask a jump. Check the actual list row too.
                assertThat(draft.scrollIndex).isEqualTo(expectedIndex)
                assertThat(draft.scrollOffset).isEqualTo(137)
                if (case == ReadingCase.LEGACY) {
                    val saved = runBlocking { session.ReadingPlace(session.owner(), "s1").read() }
                    assertThat(saved?.key).isNotEqualTo("a4")
                }
                return
            }
            compose.runOnIdle { first.close(); current = null }
            compose.waitForIdle()
            runBlocking {
                assertThat(session.ReadingPlace(session.owner(), "s1").read()).isEqualTo(ReadingPosition("a4", 137))
                gateway.start("Later")
                gateway.delta("New answer")
                gateway.complete()
            }
            val next = controller()
            compose.runOnIdle { current = next }
            runBlocking { withTimeout(10_000) { next.state.first { !it.loading && it.items.lastOrNull()?.key == "a6" } } }
            assertThat(offset()).isEqualTo(expected)
            compose.runOnIdle { next.close(); current = null }
            compose.waitForIdle()
        } finally {
            server.finish(scope.coroutineContext.job, listOf("close server" to { server.close() }, "close database" to { db.close() }))
        }
    }

    private fun history(count: Int) = (1..count).joinToString(",", """{"session_id":"s1","messages":[""", "]}") { id ->
        val role = if (id % 2 == 0) "assistant" else "user"
        val text = if (id == 21) "Reading here" + "\\nmore text".repeat(5) else "Message $id"
        """{"id":$id,"role":"$role","content":"$text","timestamp":$id}"""
    }

    @Test fun `reopen the same visible message and offset after new replies and a cold start`() {
        var active by mutableStateOf<MainViewModel?>(null)
        compose.setContent {
            val vm = active ?: return@setContent
            val chat by vm.chat.collectAsState()
            val controller = chat ?: return@setContent
            val draft = vm.draftOf(controller) ?: return@setContent
            HermesTheme {
                ChatScreen(controller, Settings(), "Home", true, {}, {}, {}, { null }, { error("not opened") },
                    {}, vm::chatShown, draft)
            }
        }
        val list = compose.onNodeWithTag("transcript")
        // Markdown can publish its text after the item provider has already indexed the row.
        fun visible(text: String) = compose.onNodeWithText(text, substring = true).also { node ->
            try {
                compose.waitUntil(10_000) { node.isDisplayed() }
            } catch (failure: Throwable) {
                val semantics = list.fetchSemanticsNode().config
                val scroll = semantics[SemanticsProperties.VerticalScrollAxisRange]
                val target = semantics[SemanticsProperties.IndexForKey]("u21")
                throw AssertionError("Not visible: $text; target=$target, scroll=${scroll.value()}/${scroll.maxValue()}", failure)
            }
            node.assertIsDisplayed()
        }
        fun offset(): Float {
            val row = visible("Reading here")
            return list.fetchSemanticsNode().boundsInRoot.bottom - row.fetchSemanticsNode().boundsInRoot.top
        }
        val cold = DraftNavigationTest()
        fun open(fixture: DraftNavigationTest, vm: MainViewModel, count: Int, id: String = "s1") {
            fixture.onMain {
                vm.openChat(id)
                val opened = checkNotNull(vm.chat.value)
                check(opened.state.value.storedId == "s1")
                vm.chatShown(opened, true)
            }
            compose.runOnIdle { active = vm }
            // The controller can publish before the lazy list has applied the refresh.
            // Check the list's key map, not whether the row under test is visible.
            val chat = checkNotNull(vm.chat.value)
            try {
                compose.waitUntil(10_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    val state = chat.state.value
                    if ((state.storedHistory ?: state.items).lastOrNull()?.key != "a$count") return@waitUntil false
                    val listNode = compose.onAllNodesWithTag("transcript").fetchSemanticsNodes().singleOrNull()
                        ?: return@waitUntil false
                    listNode.config[SemanticsProperties.IndexForKey]("a$count") >= 0
                }
            } catch (failure: Throwable) {
                val state = chat.state.value
                throw AssertionError("Waiting for $count: current=${vm.chat.value === chat}, " +
                    "items=${state.items.size}, stored=${state.storedHistory?.size}, loading=${state.loading}, " +
                    "last=${state.items.lastOrNull()?.key}, requests=${cold.server.requests.map { it.url.encodedPath }}", failure)
            }
            compose.waitForIdle()
        }
        cold.runFixture {
            val server = cold.server
            val profile = ServerProfile("reader", "Home", server.http.url("/").toString())
            val first = DraftNavigationTest()
            var expected = 0f
            first.runFixture {
                server.messages = history(40)
                val vm = first.start(profile)
                open(first, vm, 40)
                visible("Message 40")
                list.performScrollToIndex(19)
                val before = offset()
                list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 37f) }
                compose.waitForIdle()
                expected = offset()
                assertThat(expected).isNotEqualTo(before)
                compose.runOnIdle { check(vm.newChat()) }
                compose.waitForIdle()
                server.messages = history(44)
                open(first, vm, 44)
                assertThat(offset()).isEqualTo(expected)
                compose.runOnIdle { active = null }
                compose.waitForIdle()
                first.resetSharedServers = {} // Only hand off a successful fixture to the next app.
            }
            // New app container, draft memory, controller and Room connection, same stored profile.
            server.messages = history(48)
            val app = ApplicationProvider.getApplicationContext<Application>()
            shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            Notifications(app).answer("s1", "Chat", "New reply", error = false)
            val posted = shadowOf(app.getSystemService(NotificationManager::class.java)).getNotification("chat", "s1".hashCode())
            val intent = shadowOf(checkNotNull(posted).contentIntent).savedIntent
            assertThat(intent.component?.className).isEqualTo(MainActivity::class.java.name)
            val vm = cold.resume(profile)
            open(cold, vm, 48, checkNotNull(intent.getStringExtra(MainActivity.EXTRA_CHAT)))
            assertThat(offset()).isEqualTo(expected)

            // A refresh of the open controller must not follow incoming replies while reading.
            val reading = vm.chat.value
            server.messages = history(50)
            open(cold, vm, 50)
            assertThat(vm.chat.value).isSameInstanceAs(reading)
            assertThat(offset()).isEqualTo(expected)

            // A failed read must not erase the anchor, and retrying the same rows must restore it.
            compose.runOnIdle { check(vm.newChat()) }
            compose.waitForIdle()
            val session = checkNotNull(cold.container.connection.value).session
            val place = session.ReadingPlace(session.owner(), "s1")
            lateinit var position: ReadingPosition
            cold.onMain { position = checkNotNull(place.read()) }
            val database = cold.container.cacheDatabase
            runBlocking(Dispatchers.IO) {
                database.openHelper.writableDatabase.execSQL(
                    "UPDATE parts SET text = '{' WHERE server = ? AND request GLOB 'history:*:position:*:s1'",
                    arrayOf(profile.id),
                )
            }
            open(cold, vm, 50)
            visible("Message 50")
            val retry = checkNotNull(vm.chat.value)
            assertThat(retry.state.value.error).isNotNull()
            cold.onMain {
                place.save(position)
                retry.reload()
            }
            compose.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                retry.readingPosition == position
            }
            assertThat(offset()).isEqualTo(expected)

            list.performScrollToIndex(0)
            visible("Message 50")
            compose.runOnIdle { check(vm.newChat()) }
            compose.waitForIdle()
            server.messages = history(52)
            open(cold, vm, 52)
            visible("Message 52")
            assertThat(list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()).isEqualTo(0f)
            compose.runOnIdle { active = null }
            compose.waitForIdle()
        }
    }
}