package org.evsyukov.hermes.ui

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.os.Looper
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.evsyukov.hermes.MainActivity
import org.evsyukov.hermes.background.Notifications
import org.evsyukov.hermes.data.cache.ReadingPosition
import org.evsyukov.hermes.data.server.ServerProfile
import org.evsyukov.hermes.data.settings.Settings
import org.evsyukov.hermes.ui.chat.ChatScreen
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
