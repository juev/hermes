package org.evsyukov.hermes.ui.chat

import android.app.Application
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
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

/** Even a page with no visible rows must start automatic backfill. */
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

    @Test
    fun `a hidden newest page still reaches the first visible message`() {
        compose.setContent { HermesTheme { Screen(ChatDraft()) } }
        compose.waitUntil(10_000) { chat.state.value.items.size == 70 }
        assertThat(compose.onAllNodesWithText(app.getString(R.string.chat_empty_title)).fetchSemanticsNodes()).isEmpty()
        assertThat(chat.state.value.items.first().key).isEqualTo("u1")
        assertThat(chat.state.value.items.map { it.key }.distinct()).hasSize(70)
    }

    private object PlainCipher : TokenCipher {
        override fun encrypt(plain: String) = plain
        override fun decrypt(sealed: String) = sealed
    }
}
