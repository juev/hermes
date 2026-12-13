package org.evsyukov.hermes.ui.chat

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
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

/** A reader can scroll straight to the first message without a separate paging action. */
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

    @Test
    fun `scrolling reaches the first message without a load button`() {
        compose.setContent { HermesTheme { Screen(ChatDraft()) } }
        compose.waitUntil(10_000) { chat.state.value.items.size == 120 }
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("m1"))
        compose.onNodeWithText("m1").assertIsDisplayed()
        compose.onNodeWithTag("load-earlier").assertDoesNotExist()
        assertThat(chat.state.value.items.map { it.key }.distinct()).hasSize(120)
    }

    private object PlainCipher : TokenCipher {
        override fun encrypt(plain: String) = plain
        override fun decrypt(sealed: String) = sealed
    }
}
