package org.evsyukov.hermes.chat

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
import org.evsyukov.hermes.AppStrings
import org.evsyukov.hermes.data.remote.HermesJson
import org.evsyukov.hermes.data.remote.long
import org.evsyukov.hermes.data.remote.string
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * A canonical `hermes-gateway-v1` approval comes as an `approval.request` event, not as a
 * server-to-client JSON-RPC request: the same card opens, and its answer is the generation-bound
 * `approval.respond` call. Live delivery, settlement, resume recovery and the legacy request stay
 * separate paths, and a stale generation never answers or closes a newer prompt.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class CanonicalApprovalChatTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val db = LiveServer.database(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gateway = LiveGateway()
    private val server = LiveServer(gateway)

    @After
    fun tearDown() {
        val owner = scope.coroutineContext.job
        server.finish(owner, listOf("close server" to { server.close() }, "close database" to { db.close() }))
    }

    private fun chat(id: String = "s1") =
        ChatController(server.session(context, scope, db), gateway, scope, AppStrings(context.resources), id)

    private suspend fun ChatController.until(condition: (ChatState) -> Boolean): ChatState =
        withTimeout(5_000) { state.first(condition) }

    private fun approval(
        id: String = "p1",
        generation: Long = 7,
        command: String = "rm -rf build",
        description: String = "recursive delete",
        choices: List<String> = listOf("once", "deny"),
    ) = buildJsonObject {
        put("kind", "approval")
        put("prompt_id", id)
        put("execution_generation", generation)
        put("command", command)
        put("description", description)
        put("choices", JsonArray(choices.map(::JsonPrimitive)))
        put("timeout_s", 120)
    }

    private suspend fun opened(): ChatController {
        gateway.connect()
        val chat = chat()
        gateway.awaitEventCollector()
        chat.until { !it.loading && it.storedId == "s1" }
        // The resume answer is applied after the first history is shown; join before sending live frames.
        withTimeout(5_000) { while (chat.joinedTransport == 0L) delay(10) }
        return chat
    }

    @Test
    fun `a live approval request for the joined session opens the card with the server's choices`() = runBlocking<Unit> {
        val chat = opened()
        try {
            // Another live session of the same gateway asks: this chat must not take it.
            gateway.foreign("approval.request", approval(id = "other"))
            gateway.deliver()
            assertThat(chat.state.value.prompt).isNull()

            gateway.event("approval.request", approval(choices = listOf("once", "session", "always", "deny")))
            val prompt = chat.until { it.prompt is Prompt.Approval }.prompt as Prompt.Approval

            assertThat(prompt.request.id).isEqualTo("p1")
            assertThat(prompt.request.method).isEqualTo("approval")
            assertThat(prompt.request.params.string("execution_generation")).isEqualTo("7")
            assertThat(prompt.kind).isEqualTo(ApprovalKind.Command)
            assertThat(prompt.command).isEqualTo("rm -rf build")
            assertThat(prompt.description).isEqualTo("recursive delete")
            assertThat(prompt.choices).containsExactly("once", "session", "always", "deny").inOrder()
        } finally {
            chat.close()
        }
    }

    @Test
    fun `a choice sends approval respond with the exact session prompt and generation`() = runBlocking<Unit> {
        val chat = opened()
        try {
            gateway.event("approval.request", approval())
            chat.until { it.prompt != null }

            chat.answerApproval("once")

            withTimeout(5_000) { while (gateway.count("approval.respond") == 0) delay(10) }
            val params = gateway.calls.first { it.first == "approval.respond" }.second
            assertThat(params.string("session_id")).isEqualTo("live1")
            assertThat(params.string("prompt_id")).isEqualTo("p1")
            assertThat(params.long("execution_generation")).isEqualTo(7)
            assertThat(params.string("choice")).isEqualTo("once")
            assertThat(gateway.responses).isEmpty()
            chat.until { it.prompt == null }
        } finally {
            chat.close()
        }
    }

    @Test
    fun `a matching settlement clears the card while an older generation and a replay do not revive it`() = runBlocking<Unit> {
        val chat = opened()
        try {
            gateway.event("approval.request", approval(generation = 7))
            chat.until { it.prompt != null }

            // A settlement of the previous execution generation does not close this prompt.
            gateway.event("approval.settled", buildJsonObject { put("prompt_id", "p1"); put("execution_generation", 6) })
            gateway.deliver()
            assertThat(chat.state.value.prompt).isNotNull()

            gateway.event("approval.settled", buildJsonObject { put("prompt_id", "p1"); put("execution_generation", 7) })
            chat.until { it.prompt == null }

            // The same frame replayed after settlement must not open the card again.
            gateway.event("approval.request", approval(generation = 7))
            gateway.deliver()
            assertThat(chat.state.value.prompt).isNull()
        } finally {
            chat.close()
        }
    }

    @Test
    fun `rejoining restores the approval from resume prompts once and ignores a stale generation`() = runBlocking<Unit> {
        gateway.canonicalApproval("p1", 9)
        val chat = opened()
        try {
            val restored = chat.until { it.prompt is Prompt.Approval }.prompt as Prompt.Approval
            assertThat(restored.request.id).isEqualTo("p1")
            assertThat(restored.request.params.long("execution_generation")).isEqualTo(9)
            assertThat(gateway.listedOn.last()).contains("p1")

            gateway.drop()
            gateway.connect()
            withTimeout(5_000) { while (gateway.count("session.resume") < 2) delay(10) }
            delay(100)

            val resumed = chat.state.value.prompt as Prompt.Approval
            assertThat(resumed.request.id).isEqualTo("p1")
            assertThat(resumed.request.params.long("execution_generation")).isEqualTo(9)

            // A stale settlement from the connection before the rejoin closes nothing.
            gateway.event("approval.settled", buildJsonObject { put("prompt_id", "p1"); put("execution_generation", 8) })
            gateway.deliver()
            assertThat(chat.state.value.prompt).isNotNull()
        } finally {
            chat.close()
        }
    }

    @Test
    fun `a legacy approval request still opens the card and answers with the same rpc response`() = runBlocking<Unit> {
        val chat = opened()
        try {
            gateway.ask(
                "r1",
                "approval",
                buildJsonObject {
                    put("command", "rm -rf /tmp/x")
                    put("description", "dangerous")
                    put("choices", JsonArray(listOf(JsonPrimitive("once"), JsonPrimitive("deny"))))
                },
            )
            gateway.deliverRequests()
            val prompt = chat.until { it.prompt is Prompt.Approval }.prompt as Prompt.Approval
            assertThat(prompt.request.id).isEqualTo("r1")

            chat.answerApproval("once")
            chat.until { it.prompt == null }

            assertThat(gateway.responses).containsExactly(
                LiveGateway.Response("r1", HermesJson.parseToJsonElement("""{"choice":"once"}"""), null),
            )
            assertThat(gateway.count("approval.respond")).isEqualTo(0)
        } finally {
            chat.close()
        }
    }
}
