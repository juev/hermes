package org.evsyukov.hermes.ui.chat

import android.app.Application
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.room.Room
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
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.evsyukov.hermes.AppStrings
import org.evsyukov.hermes.R
import org.evsyukov.hermes.chat.ChatController
import org.evsyukov.hermes.chat.PagedChat
import org.evsyukov.hermes.chat.RestGateway
import org.evsyukov.hermes.data.auth.TokenCipher
import org.evsyukov.hermes.data.cache.CacheDatabase
import org.evsyukov.hermes.data.cache.ResponseCache
import org.evsyukov.hermes.data.server.ServerProfile
import org.evsyukov.hermes.data.server.ServerSession
import org.evsyukov.hermes.data.settings.Settings
import org.evsyukov.hermes.testing.ChatTestResources
import org.evsyukov.hermes.ui.theme.HermesTheme
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * A newest page can show nothing at all: the server's own notes are rows the chat does not draw, and
 * a page of them is still a page with rows above it. The screen then offers the messages before it
 * instead of the empty-chat greeting, or the rest of the history could not be reached.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = "w411dp-h891dp", application = Application::class)
class EarlierOnlyPageTest {
    @get:Rule
    val compose = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val db = Room.inMemoryDatabaseBuilder(app, CacheDatabase::class.java).allowMainThreadQueries().build()
    private val resources = ChatTestResources()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val strings = AppStrings(app.resources)

    /** Rows 71 and up are notes the server wrote for the model: nothing of them is drawn. */
    private val backend = PagedChat(total = 120).apply {
        rows = rows.mapIndexed { index, row ->
            if (index < 70) row
            else """{"id": ${index + 1}, "role": "user", "content": "a note", "display_kind": "hidden", "timestamp": ${index + 1}.0}"""
        }
    }
    private val wire = MockWebServer().also { it.dispatcher = backend; it.start() }
    private val chat = ChatController(session(), RestGateway(), scope, strings, "s1")

    @After
    fun tearDown() {
        chat.close()
        resources.finish(
            scope.coroutineContext.job,
            listOf("close server" to { wire.close() }, "close database" to { db.close() }),
        )
    }

    private fun session(): ServerSession {
        val profile = ServerProfile("earlier-only", "Earlier only", wire.url("/").toString())
        return ServerSession(profile, OkHttpClient(), resources.store(app, PlainCipher, scope, profile), strings, ResponseCache(db.responses(), scope, { Long.MAX_VALUE }))
    }

    @androidx.compose.runtime.Composable
    private fun Screen(draft: ChatDraft) = ChatScreen(
        controller = chat, settings = Settings(), serverName = "Home", connected = true,
        onMenu = {}, onNewChat = {}, openFile = {}, loadFile = { null }, loadModels = { error("not opened") },
        openLocal = {}, onShown = { controller, visible -> controller.setVisible(visible) }, draft = draft,
    )

    private fun show() {
        compose.setContent { HermesTheme { Screen(ChatDraft()) } }
        runBlocking { withTimeout(10_000) { chat.state.first { it.storedHistory != null && !it.loading } } }
        compose.waitForIdle()
    }

    @Test
    fun `a newest page that draws nothing still offers the messages above it`() {
        show()
        assertThat(chat.state.value.items).isEmpty()
        assertThat(chat.state.value.hasEarlier).isTrue()
        // The greeting would stand where the target belongs, and no page could ever be read.
        assertThat(compose.onAllNodesWithText(app.getString(R.string.chat_empty_title)).fetchSemanticsNodes()).isEmpty()

        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag("load-earlier"))
        compose.onNodeWithTag("load-earlier").assertIsDisplayed().assertHasClickAction()
        compose.onNodeWithTag("load-earlier").performClick()

        compose.waitUntil(10_000) { chat.state.value.items.size == 50 }
        assertThat(chat.state.value.items.first().key).isEqualTo("u21")
        assertThat(chat.state.value.items.map { it.key }.distinct()).hasSize(50)
    }

    private object PlainCipher : TokenCipher {
        override fun encrypt(plain: String) = plain
        override fun decrypt(sealed: String) = sealed
    }
}
