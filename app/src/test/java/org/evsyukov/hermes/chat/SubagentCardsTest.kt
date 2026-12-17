package org.evsyukov.hermes.chat

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.evsyukov.hermes.AppStrings
import org.evsyukov.hermes.data.auth.TokenCipher
import org.evsyukov.hermes.data.cache.ResponseCache
import org.evsyukov.hermes.data.remote.RpcException
import org.evsyukov.hermes.data.server.ServerProfile
import org.evsyukov.hermes.data.server.ServerSession
import org.evsyukov.hermes.data.server.ServerStore
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * `subagent.*` frames of a running parent become one stable card per child: updated in place, latest
 * tool preview only, terminal once the server says so. A child that finishes after its parent's
 * answer ended changes its card and nothing else — no new reply, no busy composer.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class SubagentCardsTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val db = LiveServer.database(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gateway = LiveGateway()
    private val server = LiveServer(gateway)
    private val strings = AppStrings(context.resources)
    private lateinit var cache: ResponseCache
    private lateinit var home: ServerProfile
    private lateinit var store: ServerStore

    @Before
    fun setUp() {
        db.openHelper.writableDatabase
        cache = ResponseCache(db.responses(), scope, { Long.MAX_VALUE })
        home = ServerProfile("subagent-cards-home", "Home", server.http.url("/").toString())
        store = ServerStore(context, PlainCipher, scope)
        runBlocking { store.save(home, makeActive = true) }
    }

    @After
    fun tearDown() {
        val owner = scope.coroutineContext.job
        server.finish(owner, listOf("close server" to { server.close() }, "close database" to { db.close() }))
    }

    private fun chat() = ChatController(
        ServerSession(home, OkHttpClient(), store, strings, cache),
        gateway, scope, strings, "s1",
    ).also { it.continuationProducers }

    private suspend fun ChatController.until(condition: (ChatState) -> Boolean): ChatState =
        withTimeout(10_000) { state.first(condition) }

    /** A joined chat with the parent turn under way, the moment child events can arrive. */
    private suspend fun liveTurn(): ChatController {
        gateway.connect()
        gateway.start("delegate")
        val chat = chat()
        chat.until { (it.items.lastOrNull() as? ChatItem.Assistant)?.streaming == true && !it.loading }
        withTimeout(10_000) {
            checkNotNull(chat.loadCompletion).await()
            gateway.awaitEventCollector()
        }
        return chat
    }

    /** Waits for the reconnect's actual load, not just the next READY or published history. */
    private suspend fun ChatController.reconnect() {
        val previous = loadCompletion
        gateway.drop()
        gateway.connect()
        withTimeout(10_000) {
            while (loadCompletion === previous) delay(10)
            checkNotNull(loadCompletion).await()
        }
    }

    private fun roster(vararg ids: String) = buildJsonObject {
        put("subagents", JsonArray(ids.map { child(it, "Roster goal").with("status" to "running") }))
    }

    private fun child(id: String, goal: String, index: Int = 0, count: Int = 1): JsonObject = buildJsonObject {
        put("subagent_id", id)
        put("goal", goal)
        put("task_index", index)
        put("task_count", count)
    }

    private fun JsonObject.with(vararg fields: Pair<String, String>): JsonObject = buildJsonObject {
        this@with.forEach { (key, value) -> put(key, value) }
        fields.forEach { (key, value) -> put(key, value) }
    }

    @Test
    fun `parallel children keep separate cards and only the latest tool of a child is shown`() = runBlocking<Unit> {
        val chat = liveTurn()
        try {
            val docs = child("sub-a", "Read the docs", index = 0, count = 2)
            val issues = child("sub-b", "Fetch the issues", index = 1, count = 2)
            gateway.event("subagent.spawn_requested", docs)
            gateway.event("subagent.spawn_requested", issues)
            var state = chat.until { it.subagents.size == 2 && it.subagents.all { card -> card.status == SubagentStatus.QUEUED } }
            assertThat(state.subagents.map { it.goal }).containsExactly("Read the docs", "Fetch the issues").inOrder()

            gateway.event("subagent.start", docs)
            gateway.event("subagent.start", issues)
            state = chat.until { it.subagents.all { card -> card.status == SubagentStatus.RUNNING } }
            assertThat(state.subagents.map { it.id }).containsExactly("sub-a", "sub-b").inOrder()
            val turnKey = (state.items.last() as ChatItem.Assistant).key
            assertThat(state.subagents.map { it.anchor }).containsExactly(turnKey, turnKey).inOrder()

            gateway.event("subagent.tool", docs.with("tool_name" to "terminal", "tool_preview" to "rg --files", "text" to "rg --files"))
            state = chat.until { state -> state.subagents.first { it.id == "sub-a" }.toolName == "terminal" }
            assertThat(state.subagents.first { it.id == "sub-a" }.preview).isEqualTo("rg --files")
            // The other child has run nothing yet, so its card carries no preview of its sibling's tool.
            assertThat(state.subagents.first { it.id == "sub-b" }.preview).isNull()

            gateway.event("subagent.tool", docs.with("tool_name" to "read_file", "tool_preview" to "docs/protocol.md"))
            state = chat.until { state -> state.subagents.first { it.id == "sub-a" }.toolName == "read_file" }
            assertThat(state.subagents.first { it.id == "sub-a" }.preview).isEqualTo("docs/protocol.md")
            // One card, one latest preview: the earlier command is replaced, never accumulated.
            assertThat(state.subagents).hasSize(2)
            assertThat(state.subagents.joinToString(" ") { it.preview.orEmpty() }).doesNotContain("rg --files")

            gateway.event("subagent.complete", docs.with("status" to "completed"))
            state = chat.until { state -> state.subagents.first { it.id == "sub-a" }.terminal }
            val done = state.subagents.first { it.id == "sub-a" }
            assertThat(done.status).isEqualTo(SubagentStatus.COMPLETED)
            assertThat(done.preview).isEqualTo("docs/protocol.md")
            val running = state.subagents.first { it.id == "sub-b" }
            assertThat(running.status).isEqualTo(SubagentStatus.RUNNING)
            assertThat(running.terminal).isFalse()

            gateway.event("subagent.complete", issues.with("status" to "failed"))
            state = chat.until { state -> state.subagents.all { it.terminal } }
            assertThat(state.subagents.map { it.status }).containsExactly(SubagentStatus.COMPLETED, SubagentStatus.FAILED).inOrder()
        } finally {
            chat.close()
        }
    }

    @Test
    fun `a child can finish after its parent's answer without a new reply or a busy composer`() = runBlocking<Unit> {
        val chat = liveTurn()
        try {
            val docs = child("sub-a", "Read the docs")
            gateway.event("subagent.spawn_requested", docs)
            gateway.event("subagent.start", docs)
            gateway.event("subagent.tool", docs.with("tool_name" to "read_file", "tool_preview" to "README.md"))
            chat.until { it.subagents.single().preview == "README.md" }

            gateway.complete()
            val settled = chat.until { !it.running }
            val itemCount = settled.items.size
            val answerKeys = settled.items.filterIsInstance<ChatItem.Assistant>().map { it.key }

            // The parent is gone; the child reports again with nothing that belongs to an answer.
            gateway.event("subagent.tool", docs.with("tool_name" to "terminal", "tool_preview" to "cargo test"))
            gateway.event("subagent.complete", docs.with("status" to "completed"))

            val after = chat.until { it.subagents.single().terminal }
            assertThat(after.running).isFalse()
            assertThat(after.awaitingAnswer).isFalse()
            assertThat(after.items).hasSize(itemCount)
            assertThat(after.items.filterIsInstance<ChatItem.Assistant>().map { it.key }).isEqualTo(answerKeys)
            assertThat(after.subagents.single().status).isEqualTo(SubagentStatus.COMPLETED)
            assertThat(after.subagents.single().preview).isEqualTo("cargo test")
        } finally {
            chat.close()
        }
    }

    @Test
    fun `a terminal card keeps its status and preview when late child events arrive`() = runBlocking<Unit> {
        val chat = liveTurn()
        try {
            val docs = child("sub-a", "Read the docs")
            gateway.event("subagent.spawn_requested", docs)
            gateway.event("subagent.start", docs)
            gateway.event("subagent.tool", docs.with("tool_name" to "terminal", "tool_preview" to "ls"))
            gateway.event("subagent.complete", docs.with("status" to "timeout"))
            val done = chat.until { it.subagents.single().terminal }

            gateway.event("subagent.tool", docs.with("tool_name" to "read_file", "tool_preview" to "late.txt"))
            gateway.event("subagent.start", docs)
            gateway.event("subagent.progress", docs.with("text" to "late batch"))

            val after = chat.state.value
            assertThat(after.subagents).isEqualTo(done.subagents)
            assertThat(after.subagents.single().status).isEqualTo(SubagentStatus.TIMEOUT)
            assertThat(after.subagents.single().preview).isEqualTo("ls")
            assertThat(after.running).isTrue()
        } finally {
            chat.close()
        }
    }

    @Test
    fun `cards survive an ordinary history refresh and an unsupported roster on reconnect`() = runBlocking<Unit> {
        val chat = liveTurn()
        try {
            val docs = child("sub-a", "Read the docs")
            gateway.event("subagent.spawn_requested", docs)
            gateway.event("subagent.start", docs)
            gateway.event("subagent.tool", docs.with("tool_name" to "terminal", "tool_preview" to "ls"))
            val seen = chat.until { it.subagents.single().preview == "ls" }.subagents

            chat.refreshHistory()
            val refreshed = chat.until { it.historyRefresh > 0 }
            assertThat(refreshed.subagents).isEqualTo(seen)
            assertThat(gateway.count("subagent.list")).isEqualTo(0)
            val attempted = CompletableDeferred<Job>()
            gateway.subagentList = {
                attempted.complete(currentCoroutineContext().job)
                throw RpcException(-32601, "Method not found", null)
            }

            chat.reconnect()
            withTimeout(10_000) { attempted.await().join() }
            assertThat(chat.state.value.subagents).isEqualTo(seen)
            assertThat(chat.state.value.subagents.single().terminal).isFalse()
            assertThat(chat.state.value.resumeError).isNull()
        } finally {
            chat.close()
        }
    }

    @Test
    fun `reconnect removes a child whose completion was missed and keeps listed and terminal cards`() = runBlocking<Unit> {
        val chat = liveTurn()
        try {
            val missed = child("missed", "Finished offline")
            val live = child("live", "Still running")
            val done = child("done", "Known outcome")
            val queued = child("queued", "Not started")
            val fallback = JsonObject(child("unused", "No roster identity") - "subagent_id")
            gateway.event("subagent.start", missed)
            gateway.event("subagent.start", live)
            gateway.event("subagent.tool", live.with("tool_name" to "terminal", "tool_preview" to "ls"))
            gateway.event("subagent.complete", done.with("status" to "failed"))
            gateway.event("subagent.spawn_requested", queued)
            gateway.event("subagent.start", fallback)
            gateway.deliver()
            val before = chat.state.value.subagents
            assertThat(before.map { it.goal }).containsExactly("Finished offline", "Still running", "Known outcome", "Not started", "No roster identity").inOrder()
            gateway.complete()
            val idle = chat.until { !it.running }
            assertThat(idle.subagents).isEqualTo(before)

            gateway.subagentList = { roster("live", "never-seen") }
            chat.reconnect()
            // Join the continuations actually admitted by the completed reconnect before sampling the cards.
            withTimeout(10_000) { chat.continuationProducers.toList().forEach { it.join() } }
            assertThat(chat.state.value.subagents).isEqualTo(before.filterNot { it.id == "missed" })
            assertThat(gateway.calls.filter { it.first == "subagent.list" }.map { it.second })
                .containsExactly(buildJsonObject { put("session_id", "live1") })
            assertThat(gateway.callTransports.filter { it.first == "subagent.list" }.map { it.second })
                .containsExactly(chat.joinedTransport)
            assertThat(chat.state.value.running).isFalse()
        } finally {
            chat.close()
        }
    }

    @Test
    fun `a malformed roster is not evidence a card has ended`() = runBlocking<Unit> {
        val chat = liveTurn()
        try {
            gateway.event("subagent.start", child("existing", "Existing child"))
            val seen = chat.until { it.subagents.isNotEmpty() }.subagents
            val attempted = CompletableDeferred<Job>()
            gateway.subagentList = {
                attempted.complete(currentCoroutineContext().job)
                buildJsonObject {
                    put("subagents", JsonArray(listOf(child("unrelated", "Valid row"), buildJsonObject {
                        put("subagent_id", JsonPrimitive(42))
                    })))
                }
            }

            chat.reconnect()
            withTimeout(10_000) { attempted.await().join() }
            assertThat(chat.state.value.subagents).isEqualTo(seen)
        } finally {
            chat.close()
        }
    }

    @Test
    fun `an empty roster preserves events received while the roster was in flight`() = runBlocking<Unit> {
        val chat = liveTurn()
        val release = CompletableDeferred<Unit>()
        try {
            val updated = child("updated", "Still active")
            val completed = child("completed", "Finishes after reconnect")
            val stale = child("stale", "Completion was missed")
            val fresh = child("fresh", "Started after reconnect")
            gateway.event("subagent.start", updated)
            gateway.event("subagent.start", completed)
            gateway.event("subagent.start", stale)
            chat.until { it.subagents.size == 3 }
            val attempted = CompletableDeferred<Job>()
            gateway.subagentList = {
                val answer = roster()
                attempted.complete(currentCoroutineContext().job)
                release.await()
                answer
            }

            chat.reconnect()
            val attempt = withTimeout(10_000) { attempted.await() }
            gateway.event("subagent.start", updated) // An identical-looking live update still counts.
            gateway.event("subagent.complete", completed.with("status" to "timeout"))
            gateway.event("subagent.start", fresh)
            gateway.deliver()
            val before = chat.state.value.subagents
            assertThat(before.map { it.id }).containsExactly("updated", "completed", "stale", "fresh").inOrder()
            assertThat(before.first { it.id == "completed" }.status).isEqualTo(SubagentStatus.TIMEOUT)

            release.complete(Unit)
            withTimeout(10_000) { attempt.join() }
            assertThat(chat.state.value.subagents).isEqualTo(before.filterNot { it.id == "stale" })
        } finally {
            release.complete(Unit)
            chat.close()
        }
    }

    @Test
    fun `Send preserves a child completion received before its reconnect resume reply`() = runBlocking<Unit> {
        val chat = liveTurn()
        try {
            val done = child("done", "Completes during Send's resume")
            gateway.event("subagent.start", done)
            gateway.event("subagent.tool", done.with("tool_name" to "terminal", "tool_preview" to "ls"))
            gateway.event("subagent.start", child("missed", "No completion seen"))
            val seen = chat.until { it.subagents.size == 2 }.subagents.first()
            gateway.complete()
            chat.until { !it.running }

            val retired = chat.joinedTransport
            gateway.drop()
            gateway.establish() // READY, but only Send can join until the connection is announced.
            val current = gateway.transport.value
            gateway.afterResume = {
                gateway.foreign("subagent.complete", done.with("status" to "failed"))
                gateway.eventLate(retired, "subagent.complete", done.with("status" to "failed"))
                gateway.event("subagent.complete", done.with("status" to "completed"))
                gateway.deliver()
            }
            gateway.subagentList = { roster() }

            assertThat(chat.send("Next task", emptyList())).isTrue()
            withTimeout(10_000) {
                checkNotNull(chat.submitCompletion).join()
                chat.continuationProducers.toList().forEach { it.join() }
            }
            assertThat(gateway.callTransports.filter { it.second == current }.map { it.first })
                .containsAtLeast("session.resume", "subagent.list", "prompt.submit")
            assertThat(gateway.count("prompt.submit")).isEqualTo(1)
            assertThat(chat.state.value.subagents).containsExactly(seen.copy(terminal = true, status = SubagentStatus.COMPLETED))
        } finally {
            chat.close()
        }
    }

    @Test
    fun `a child completion survives a timed out resume and same transport retry`() = runBlocking<Unit> {
        val chat = liveTurn()
        try {
            val done = child("done", "Completes during the first resume")
            gateway.event("subagent.start", done)
            gateway.event("subagent.start", child("missed", "No completion seen"))
            val seen = chat.until { it.subagents.size == 2 }.subagents.first()
            var first = true
            gateway.afterResume = {
                if (first) {
                    first = false
                    gateway.event("subagent.complete", done.with("status" to "timeout"))
                    gateway.deliver()
                    withTimeout(0L) { awaitCancellation() }
                }
            }
            gateway.subagentList = { roster() }

            chat.reconnect()
            withTimeout(10_000) { chat.continuationProducers.toList().forEach { it.join() } }
            val current = gateway.transport.value
            assertThat(gateway.callTransports.filter { it.second == current }.map { it.first })
                .containsExactly("session.resume", "session.resume", "subagent.list").inOrder()
            assertThat(chat.state.value.resumeError).isNull()
            assertThat(chat.state.value.subagents).containsExactly(seen.copy(terminal = true, status = SubagentStatus.TIMEOUT))
        } finally {
            chat.close()
        }
    }

    @Test
    fun `a delayed roster from a retired transport cannot clear cards`() = runBlocking<Unit> {
        val chat = liveTurn()
        val release = CompletableDeferred<Unit>()
        try {
            val child = child("existing", "Continues")
            gateway.event("subagent.start", child)
            val seen = chat.until { it.subagents.isNotEmpty() }.subagents
            gateway.complete()
            chat.until { !it.running }
            gateway.hosted = false // Parent idle and absent from the generic active-session list.
            val attempted = CompletableDeferred<Job>()
            gateway.subagentList = {
                attempted.complete(currentCoroutineContext().job)
                release.await()
                roster()
            }

            chat.reconnect()
            val attempt = withTimeout(10_000) { attempted.await() }
            gateway.drop()
            release.complete(Unit)
            withTimeout(10_000) { attempt.join() }
            assertThat(chat.state.value.subagents).isEqualTo(seen)

            gateway.subagentList = { roster("existing") }
            chat.reconnect()
            withTimeout(10_000) { chat.continuationProducers.toList().forEach { it.join() } }
            assertThat(gateway.count("subagent.list")).isEqualTo(2)
            assertThat(chat.state.value.subagents).isEqualTo(seen)
        } finally {
            release.complete(Unit)
            chat.close()
        }
    }

    @Test
    fun `a tool name without a preview still shows the latest action`() = runBlocking<Unit> {
        val chat = liveTurn()
        try {
            val docs = child("sub-a", "Read the docs")
            gateway.event("subagent.spawn_requested", docs)
            gateway.event("subagent.start", docs)
            gateway.event("subagent.tool", docs.with("tool_name" to "terminal"))

            val card = chat.until { it.subagents.single().toolName == "terminal" }.subagents.single()
            assertThat(card.preview).isNull()
            assertThat(card.toolName).isEqualTo("terminal")
        } finally {
            chat.close()
        }
    }

    @Test
    fun `a completion without a reported status does not invent one`() = runBlocking<Unit> {
        val chat = liveTurn()
        try {
            val docs = child("sub-a", "Read the docs")
            gateway.event("subagent.spawn_requested", docs)
            gateway.event("subagent.start", docs)
            gateway.event("subagent.complete", docs)

            val done = chat.until { it.subagents.single().terminal }
            assertThat(done.subagents.single().status).isNull()
            assertThat(done.subagents.single().goal).isEqualTo("Read the docs")
        } finally {
            chat.close()
        }
    }

    private object PlainCipher : TokenCipher {
        override fun encrypt(plain: String) = plain
        override fun decrypt(sealed: String) = sealed
    }
}
