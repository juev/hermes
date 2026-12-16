package org.evsyukov.hermes.ui.settings

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.evsyukov.hermes.data.server.ServerProfile
import org.evsyukov.hermes.ui.DraftNavigationTest
import org.evsyukov.hermes.ui.clearSyntheticServers
import org.evsyukov.hermes.ui.theme.HermesTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h800dp", application = Application::class)
class ProfileFilesTest {
    private val fixture = DraftNavigationTest()
    private val http = MockWebServer()
    @get:Rule(order = 0) val server = object : org.junit.rules.ExternalResource() {
        override fun before() = http.start()
        override fun after() = http.close()
    }
    @get:Rule(order = 1) val lifetime = fixture.lifetime
    @get:Rule(order = 2) val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `save one profile file without submitting or replacing another draft`() {
        val writes = CopyOnWriteArrayList<RecordedRequest>()
        val longNote = "x".repeat(1200) + "tail"
        val memory = "memory:memory:0:51fcc7f0efee"
        val sibling = "memory:memory:1:19f8a7196cea"
        val user = "memory:profile:2:52f2e90a9fc9"
        http.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                fun reply(body: String) = MockResponse.Builder().body(body).build()
                if (request.method != "GET" && (path.startsWith("/api/learning/") || path.startsWith("/api/profiles/") ||
                        path.startsWith("/api/plugins/") || path.startsWith("/api/git/"))) {
                    writes += request
                    return reply("""{"ok":true}""")
                }
                return when (path) {
                    "/api/profiles/active" -> reply("""{"active":"default","current":"work"}""")
                    "/api/profiles/work/soul" -> reply("""{"content":"original SOUL.md","exists":true}""")
                    "/api/learning/graph" -> reply("""{"nodes":[
                        {"kind":"skill","id":"skip"},
                        {"kind":"memory","memorySource":"memory","id":"$memory"},
                        {"kind":"memory","memorySource":"memory","id":"$sibling"},
                        {"kind":"memory","memorySource":"profile","id":"$user"}],
                        "memory":[{"body":"preview only"}]}""")
                    "/api/learning/node" -> {
                        val id = request.url.queryParameter("id")
                        val text = when (id) {
                            memory -> "original MEMORY.md"
                            sibling -> longNote
                            user -> "original USER.md"
                            else -> return MockResponse.Builder().code(404).build()
                        }
                        reply("""{"ok":true,"kind":"memory","id":"$id","content":"$text"}""")
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }
        }
        fixture.acquireContainer()
        val app = fixture.container
        val profile = ServerProfile("settings", "Home", http.url("/").toString())
        runBlocking(Dispatchers.Default) {
            app.servers.clearSyntheticServers()
            app.servers.save(profile)
            withTimeout(10_000) { app.connection.filterNotNull().first { it.session.profile == profile } }
        }
        compose.setContent { HermesTheme { SettingsScreen(app, {}, {}, { false }) } }
        compose.onNodeWithText("Instructions and memory").performScrollTo().performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText("original USER.md")).fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodes(hasText("original MEMORY.md")).fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodes(hasText("original SOUL.md")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(longNote).assertExists()
        compose.onNodeWithText("original USER.md").performScrollTo().performTextReplacement("not yet")
        compose.onNodeWithText("original MEMORY.md").performScrollTo().performTextReplacement("first\nsecond\n")
        compose.onNodeWithText("Save MEMORY.md").performScrollTo().performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("Saved on the server")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Save MEMORY.md").assertIsNotEnabled()
        compose.onNodeWithText("not yet").assertExists()
        compose.onNodeWithText("original SOUL.md").assertExists()
        val saved = writes.single()
        assertThat(saved.method).isEqualTo("PUT")
        assertThat(saved.url.encodedPath).isEqualTo("/api/learning/node")
        assertThat(Json.parseToJsonElement(saved.body!!.utf8())).isEqualTo(
            Json.parseToJsonElement("""{"id":"$memory","profile":"work","content":"first\nsecond"}"""),
        )
    }
}
