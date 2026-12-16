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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

    private val writes = CopyOnWriteArrayList<RecordedRequest>()
    private val agentReads = CopyOnWriteArrayList<String>()
    private val longNote = "x".repeat(1200) + "tail"
    private val agentsPath = "/home/h/work/AGENTS.md"
    private val memory = "memory:memory:0:51fcc7f0efee"
    private val sibling = "memory:memory:1:19f8a7196cea"
    private val user = "memory:profile:2:52f2e90a9fc9"
    @Volatile private var stale = false
    @Volatile private var missingSoul = false
    @Volatile private var staleAgents = false
    @Volatile private var missingAgents = false
    @Volatile private var truncatedAgents = false

    private fun openEditor(activeStatus: Int = 200, failWrite: Int = 0) {
        http.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                fun reply(body: String) = MockResponse.Builder().body(body).build()
                if (request.method != "GET" && (path.startsWith("/api/learning/") || path.startsWith("/api/profiles/") ||
                        path.startsWith("/api/plugins/") || path.startsWith("/api/git/") || path.startsWith("/api/fs/"))) {
                    writes += request
                    if (writes.size == failWrite) return MockResponse.Builder().code(400).build()
                    return reply("""{"ok":true}""")
                }
                return when (path) {
                    "/api/profiles/active" -> if (activeStatus != 200) MockResponse.Builder().code(activeStatus).build()
                        else reply("""{"active":"default","current":"work"}""")
                    "/api/profiles" -> reply("""{"profiles":[{"name":"default","path":"/home/h"},{"name":"work","path":"/home/h/work","is_default":false}]}""")
                    "/api/fs/read-text" -> {
                        val path = request.url.queryParameter("path").orEmpty()
                        agentReads += "${request.url.queryParameter("profile")} ${path}"
                        val text = if (staleAgents) "changed AGENTS.md" else "original AGENTS.md"
                        if (path != agentsPath || missingAgents) MockResponse.Builder().code(404).build()
                        else reply("""{"text":"$text","truncated":$truncatedAgents,"binary":false,"byteSize":18}""")
                    }
                    "/api/profiles/work/soul" -> if (missingSoul) reply("""{"content":"","exists":false}""")
                        else reply("""{"content":"original SOUL.md","exists":true}""")
                    "/api/learning/graph" -> if (stale) reply("""{"nodes":[]}""") else reply("""{"nodes":[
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
    }

    private fun awaitText(text: String) = compose.waitUntil(5_000) {
        compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
    }

    @Test
    fun `save one profile file without submitting or replacing another draft`() {
        openEditor()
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

    @Test
    fun `delimiter on the last line cannot consume the next entry`() {
        openEditor()
        awaitText("original MEMORY.md")
        compose.onNodeWithText("original MEMORY.md").performScrollTo().performTextReplacement("first\n§")
        compose.onNodeWithText("Save MEMORY.md").performScrollTo().performClick()
        val invalid = "Keep each entry nonempty and unique. Do not put § on a line by itself."
        compose.waitUntil(5_000) { writes.isNotEmpty() || compose.onAllNodes(hasText(invalid)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(invalid).assertExists()
        assertThat(writes).isEmpty()
        compose.onNodeWithText(longNote).assertExists()
    }

    @Test
    fun `pasted byte order marks cannot erase a memory entry`() {
        openEditor()
        awaitText("original USER.md")
        var current = "original USER.md"
        for (replacement in listOf("\uFEFF", "\u0085\uFEFFtext")) {
            compose.onNodeWithText(current).performScrollTo().performTextReplacement(replacement)
            compose.onNodeWithText("Save USER.md").performScrollTo().performClick()
            val warning = "Remove the invisible byte order mark at the start of the entry."
            compose.waitUntil(5_000) { writes.isNotEmpty() || compose.onAllNodes(hasText(warning)).fetchSemanticsNodes().isNotEmpty() }
            assertThat(writes).isEmpty()
            compose.onNodeWithText(warning).assertExists()
            current = replacement
        }
    }

    @Test
    fun `a missing instructions file is not an empty editable document`() {
        missingSoul = true
        openEditor()
        awaitText("original USER.md")
        awaitText("No entries available to edit.")
        compose.onNodeWithText("Save SOUL.md").assertIsNotEnabled()
    }

    @Test
    fun `a profile access error is not a missing endpoint`() {
        openEditor(activeStatus = 403)
        val failure = hasText("Could not load this file. Check access and refresh.")
        val missing = hasText("This server does not provide access to this section.")
        compose.waitUntil(5_000) { compose.onAllNodes(failure or missing).fetchSemanticsNodes().isNotEmpty() }
        assertThat(compose.onAllNodes(failure).fetchSemanticsNodes()).isNotEmpty()
        assertThat(writes).isEmpty()
    }

    @Test
    fun `a refreshed graph cannot retarget a stale draft`() {
        openEditor()
        awaitText("original USER.md")
        stale = true
        compose.onNodeWithText("original USER.md").performScrollTo().performTextReplacement("pending")
        compose.onNodeWithText("Save USER.md").performScrollTo().performClick()
        awaitText("The profile or entry changed, or the text duplicates another entry. Copy your edits before refreshing.")
        compose.onNodeWithText("pending").assertExists()
        assertThat(writes).isEmpty()
    }

    @Test
    fun `a partial save keeps the failed draft and retries only it`() {
        openEditor(failWrite = 2)
        awaitText(longNote)
        compose.onNodeWithText(longNote).performScrollTo().performTextReplacement("shorter")
        compose.onNodeWithText("original MEMORY.md").performScrollTo().performTextReplacement("pending")
        compose.onNodeWithText("Save MEMORY.md").performScrollTo().performClick()
        awaitText("Only some edits were confirmed. Copy the remaining drafts before refreshing.")
        compose.onNodeWithText("pending").assertExists()
        compose.onNodeWithText("Save MEMORY.md").performScrollTo().performClick()
        awaitText("Saved on the server")
        assertThat(writes.map { Json.parseToJsonElement(it.body!!.utf8()).jsonObject.getValue("id").jsonPrimitive.content })
            .containsExactly(sibling, memory, memory).inOrder()
    }

    @Test
    fun `instructions are written to the dashboard profile not the sticky default`() {
        openEditor()
        awaitText("original SOUL.md")
        compose.onNodeWithText("original SOUL.md").performScrollTo().performTextReplacement("updated")
        compose.onNodeWithText("Save SOUL.md").performScrollTo().performClick()
        awaitText("Saved on the server")
        val saved = writes.single()
        assertThat(saved.method).isEqualTo("PUT")
        assertThat(saved.url.encodedPath).isEqualTo("/api/profiles/work/soul")
        assertThat(Json.parseToJsonElement(saved.body!!.utf8())).isEqualTo(Json.parseToJsonElement("""{"content":"updated"}"""))
    }

    @Test
    fun `deleting SOUL during editing prevents recreation`() {
        openEditor()
        awaitText("original SOUL.md")
        compose.onNodeWithText("original SOUL.md").performScrollTo().performTextReplacement("new")
        missingSoul = true
        compose.onNodeWithText("Save SOUL.md").performScrollTo().performClick()
        awaitText("The profile or entry changed, or the text duplicates another entry. Copy your edits before refreshing.")
        assertThat(writes).isEmpty()
    }

    @Test
    fun `AGENTS file is saved for the dashboard profile through the profile file API`() {
        openEditor()
        awaitText("original AGENTS.md")
        compose.onNodeWithText("original AGENTS.md").performScrollTo().performTextReplacement("updated AGENTS.md")
        compose.onNodeWithText("Save AGENTS.md").performScrollTo().performClick()
        awaitText("Saved on the server")
        val saved = writes.single()
        assertThat(saved.method).isEqualTo("POST")
        assertThat(saved.url.encodedPath).isEqualTo("/api/fs/write-text")
        assertThat(saved.url.queryParameter("profile")).isEqualTo("work")
        assertThat(Json.parseToJsonElement(saved.body!!.utf8())).isEqualTo(
            Json.parseToJsonElement("""{"path":"$agentsPath","content":"updated AGENTS.md"}"""),
        )
        // Read at load and again immediately before the write, both for the profile's own path.
        assertThat(agentReads).containsExactly("work $agentsPath", "work $agentsPath").inOrder()
    }

    @Test
    fun `a deleted AGENTS file is not recreated on save`() {
        openEditor()
        awaitText("original AGENTS.md")
        compose.onNodeWithText("original AGENTS.md").performScrollTo().performTextReplacement("new")
        missingAgents = true
        compose.onNodeWithText("Save AGENTS.md").performScrollTo().performClick()
        awaitText("The profile or entry changed, or the text duplicates another entry. Copy your edits before refreshing.")
        compose.onNodeWithText("new").assertExists()
        assertThat(writes).isEmpty()
    }

    @Test
    fun `a stale AGENTS file is not overwritten`() {
        openEditor()
        awaitText("original AGENTS.md")
        compose.onNodeWithText("original AGENTS.md").performScrollTo().performTextReplacement("mine")
        staleAgents = true
        compose.onNodeWithText("Save AGENTS.md").performScrollTo().performClick()
        awaitText("The profile or entry changed, or the text duplicates another entry. Copy your edits before refreshing.")
        compose.onNodeWithText("mine").assertExists()
        assertThat(writes).isEmpty()
    }

    @Test
    fun `a missing AGENTS file is not an empty editable document`() {
        missingAgents = true
        openEditor()
        awaitText("original SOUL.md")
        awaitText("No entries available to edit.")
        compose.onNodeWithText("Save AGENTS.md").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun `a truncated AGENTS file cannot be edited`() {
        truncatedAgents = true
        openEditor()
        awaitText("Could not load this file. Check access and refresh.")
        compose.onNodeWithText("Save AGENTS.md").performScrollTo().assertIsNotEnabled()
        assertThat(writes).isEmpty()
    }

    @Test
    fun `profile entry normalizes pasted line endings before submission`() {
        openEditor()
        awaitText("original USER.md")
        compose.onNodeWithText("original USER.md").performScrollTo().performTextReplacement("line one\r\nline two\rthree")
        compose.onNodeWithText("Save USER.md").performScrollTo().performClick()
        awaitText("Saved on the server")
        val saved = writes.single()
        assertThat(saved.method).isEqualTo("PUT")
        assertThat(saved.url.encodedPath).isEqualTo("/api/learning/node")
        assertThat(Json.parseToJsonElement(saved.body!!.utf8())).isEqualTo(
            Json.parseToJsonElement("""{"id":"$user","profile":"work","content":"line one\nline two\nthree"}"""),
        )
    }
}
