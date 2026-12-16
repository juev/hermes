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
        http.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                if (!path.startsWith("/api/plugins/hermes-profile-files/files/")) return MockResponse.Builder().body("{}").build()
                val name = path.substringAfterLast('/')
                if (request.method == "POST") {
                    writes += request
                    return MockResponse.Builder().body("""{"revision":"new","sync":"pushed"}""").build()
                }
                return MockResponse.Builder().body("""{"text":"original $name","revision":"old"}""").build()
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
        compose.onNodeWithText("original USER.md").performTextReplacement("not yet")
        compose.onNodeWithText("original MEMORY.md").performTextReplacement("first\nsecond\n")
        compose.onNodeWithText("Save MEMORY.md").performScrollTo().performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("Saved and pushed")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Save MEMORY.md").assertIsNotEnabled()
        compose.onNodeWithText("not yet").assertExists()
        compose.onNodeWithText("original SOUL.md").assertExists()
        val saved = writes.single()
        assertThat(saved.url.encodedPath).isEqualTo("/api/plugins/hermes-profile-files/files/MEMORY.md")
        assertThat(Json.parseToJsonElement(saved.body!!.utf8())).isEqualTo(
            Json.parseToJsonElement("""{"revision":"old","text":"first\nsecond\n"}"""),
        )
    }
}
