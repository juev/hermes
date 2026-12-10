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
import java.util.concurrent.CountDownLatch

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

    private fun approvalWithoutChoices(id: String = "p2", generation: Long = 8) = buildJsonObject {
        put("kind", "approval")
        put("prompt_id", id)
        put("execution_generation", generation)
        put("command", "rm -rf build")
        put("description", "recursive delete")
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

            val old = gateway.transport.value
            gateway.drop()
            gateway.connect()
            val fresh = gateway.transport.value
            withTimeout(5_000) { while (gateway.count("session.resume") < 2) delay(10) }
            delay(100)

            val resumed = chat.state.value.prompt as Prompt.Approval
            assertThat(resumed.request.id).isEqualTo("p1")
            assertThat(resumed.request.params.long("execution_generation")).isEqualTo(9)

            // A stale settlement from the connection before the rejoin closes nothing.
            gateway.event("approval.settled", buildJsonObject { put("prompt_id", "p1"); put("execution_generation", 8) })
            gateway.deliver()
            assertThat(chat.state.value.prompt).isNotNull()

            // The restored card must answer over the new connection, not the retired one.
            chat.answerApproval(resumed, "once")
            withTimeout(5_000) { while (gateway.count("approval.respond") == 0) delay(10) }
            val params = gateway.calls.first { it.first == "approval.respond" }.second
            assertThat(params.string("session_id")).isEqualTo("live1")
            assertThat(params.string("prompt_id")).isEqualTo("p1")
            assertThat(params.long("execution_generation")).isEqualTo(9)
            assertThat(params.string("choice")).isEqualTo("once")
            assertThat(gateway.callTransports).contains("approval.respond" to fresh)
            assertThat(gateway.callTransports).doesNotContain("approval.respond" to old)
            chat.until { it.prompt == null }
        } finally {
            chat.close()
        }
    }

    @Test
    fun `a settlement with no open card is still a tombstone against a replayed request`() = runBlocking<Unit> {
        val chat = opened()
        try {
            gateway.event("approval.settled", buildJsonObject { put("prompt_id", "p2"); put("execution_generation", 4) })
            gateway.deliver()
            assertThat(chat.state.value.prompt).isNull()

            gateway.event("approval.request", approval(id = "p2", generation = 4))
            gateway.deliver()
            assertThat(chat.state.value.prompt).isNull()
        } finally {
            chat.close()
        }
    }

    @Test
    fun `an approval with empty or missing choices is rejected instead of inventing once and deny`() = runBlocking<Unit> {
        val chat = opened()
        try {
            gateway.event("approval.request", approval(id = "empty", generation = 1, choices = emptyList()))
            gateway.deliver()
            assertThat(chat.state.value.prompt).isNull()

            gateway.event("approval.request", approvalWithoutChoices())
            gateway.deliver()
            assertThat(chat.state.value.prompt).isNull()
        } finally {
            chat.close()
        }
    }

    @Test
    fun `a stale answer completion does not clear the newer approval binding`() = runBlocking<Unit> {
        val chat = opened()
        try {
            gateway.event("approval.request", approval(generation = 7))
            chat.until { it.prompt != null }

            gateway.holdApprovalResponse()
            chat.answerApproval("once")
            withTimeout(5_000) { while (gateway.count("approval.respond") == 0) delay(10) }

            // The same prompt id moves to a newer execution generation while the old answer is in flight.
            gateway.event("approval.request", approval(generation = 8))
            chat.until { (it.prompt as? Prompt.Approval)?.canonical?.generation == 8L }

            gateway.releaseApprovalResponse()
            gateway.deliver()
            delay(200)

            val prompt = chat.state.value.prompt as? Prompt.Approval
            assertThat(prompt?.canonical?.generation).isEqualTo(8)
            assertThat(prompt?.request?.params?.long("execution_generation")).isEqualTo(8)
        } finally {
            gateway.releaseApprovalResponse()
            chat.close()
        }
    }

    @Test
    fun `several canonical approvals wait and settlement of the shown one displays the next`() = runBlocking<Unit> {
        val chat = opened()
        try {
            gateway.event("approval.request", approval(id = "p1", generation = 1, command = "first"))
            gateway.event("approval.request", approval(id = "p2", generation = 2, command = "second"))
            chat.until { (it.prompt as? Prompt.Approval)?.request?.id == "p1" }

            gateway.event("approval.settled", buildJsonObject { put("prompt_id", "p1"); put("execution_generation", 1) })
            val second = chat.until { (it.prompt as? Prompt.Approval)?.request?.id == "p2" }.prompt as Prompt.Approval
            assertThat(second.command).isEqualTo("second")
            assertThat(second.choices).containsExactly("once", "deny").inOrder()

            gateway.event("approval.settled", buildJsonObject { put("prompt_id", "p2"); put("execution_generation", 2) })
            chat.until { it.prompt == null }
        } finally {
            chat.close()
        }
    }

    @Test
    fun `a stale card callback cannot answer the approval shown after it`() = runBlocking<Unit> {
        val chat = opened()
        try {
            gateway.event("approval.request", approval(id = "p1", generation = 1))
            val first = chat.until { it.prompt is Prompt.Approval }.prompt as Prompt.Approval
            gateway.event("approval.request", approval(id = "p2", generation = 2))
            gateway.event("approval.settled", buildJsonObject { put("prompt_id", "p1"); put("execution_generation", 1) })
            chat.until { (it.prompt as? Prompt.Approval)?.request?.id == "p2" }

            // The sheet that drew p1 is gone; its delayed tap must not approve p2.
            chat.answerApproval(first, "once")
            chat.cancelPrompt(first)
            gateway.deliver()
            assertThat(gateway.count("approval.respond")).isEqualTo(0)
            assertThat((chat.state.value.prompt as Prompt.Approval).request.id).isEqualTo("p2")

            val second = chat.state.value.prompt as Prompt.Approval
            chat.answerApproval(second, "once")
            withTimeout(5_000) { while (gateway.count("approval.respond") == 0) delay(10) }
            val params = gateway.calls.first { it.first == "approval.respond" }.second
            assertThat(params.string("prompt_id")).isEqualTo("p2")
            assertThat(params.long("execution_generation")).isEqualTo(2)
        } finally {
            chat.close()
        }
    }

    @Test
    fun `a settlement that arrives before the resume snapshot does not open the prompt`() = runBlocking<Unit> {
        gateway.canonicalApproval("p1", 9)
        gateway.connect()
        val gate = CountDownLatch(1)
        gateway.activeListGate = gate
        val chat = chat()
        try {
            gateway.awaitEventCollector()
            chat.until { it.loading }
            gateway.event("approval.settled", buildJsonObject { put("prompt_id", "p1"); put("execution_generation", 9) })
            gateway.deliver()
            gate.countDown()
            chat.until { !it.loading }
            delay(100)
            assertThat(chat.state.value.prompt).isNull()
        } finally {
            gate.countDown()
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
