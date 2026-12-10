package org.evsyukov.hermes.ui.chat

import android.app.Application
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.evsyukov.hermes.AppStrings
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
 * The messages before the ones on the screen are one target above the oldest row: reachable with a
 * finger and with a screen reader, saying what it does, and a page that could not be read keeps the
 * transcript as it is and offers the same target again.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = "w411dp-h891dp", application = Application::class)
class LoadEarlierTest {
    @get:Rule
    val compose = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val db = Room.inMemoryDatabaseBuilder(app, CacheDatabase::class.java).allowMainThreadQueries().build()
    private val resources = ChatTestResources()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val strings = AppStrings(app.resources)
    private val backend = PagedChat(total = 120)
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
        val profile = ServerProfile("load-earlier", "Load earlier", wire.url("/").toString())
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
        runBlocking { withTimeout(10_000) { chat.state.first { !it.loading && it.items.size == 50 } } }
        compose.waitForIdle()
    }

    private fun scrollToEarlier() = compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag("load-earlier"))

    @Test
    fun `the earlier messages target loads the page above the oldest message`() {
        show()
        scrollToEarlier()

        compose.onNodeWithTag("load-earlier").assertIsDisplayed().assertHasClickAction().assertHeightIsAtLeast(48.dp)
        assertThat(backend.requests).hasSize(1)

        compose.onNodeWithTag("load-earlier").performClick()

        compose.waitUntil(10_000) { chat.state.value.items.size == 100 }
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("m21"))
        compose.onNodeWithText("m21").assertIsDisplayed()
        assertThat(chat.state.value.items.map { it.key }.distinct()).hasSize(100)
    }

    @Test
    fun `a page that failed keeps the transcript and offers the target again`() {
        show()
        backend.failure = 500
        scrollToEarlier()

        compose.onNodeWithTag("load-earlier").performClick()

        compose.waitUntil(10_000) { chat.state.value.earlierError != null }
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("m119"))
        compose.onNodeWithText("m119").assertIsDisplayed()
        scrollToEarlier()
        compose.onNodeWithTag("load-earlier-failed").assertIsDisplayed()
        compose.onNodeWithTag("load-earlier").assertHasClickAction()

        backend.failure = null
        compose.onNodeWithTag("load-earlier").performClick()

        compose.waitUntil(10_000) { chat.state.value.items.size == 100 }
        assertThat(chat.state.value.earlierError).isNull()
    }

    private object PlainCipher : TokenCipher {
        override fun encrypt(plain: String) = plain
        override fun decrypt(sealed: String) = sealed
    }
}
