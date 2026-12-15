package org.evsyukov.hermes.data.remote

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.evsyukov.hermes.chat.ChatItem
import org.evsyukov.hermes.chat.transcriptOf
import org.junit.Test

internal val processBatch = "[IMPORTANT: 2 background process results arrived while this session was busy. " +
    "Treat them as one batch and give one consolidated response; preserve failures and actionable results.]\n\n" +
    "[IMPORTANT: Background process proc_a exited (exit code 1).\nCommand: example\nOutput: failed]\n\n" +
    "[IMPORTANT: Background process proc_b exited (exit code 0).\nCommand: example\nOutput: done]"

class StoredMessageTest {
    private fun message(json: String) = ChatApi.message(HermesJson.parseToJsonElement(json).jsonObject)

    @Test
    fun `a compressed reply shows only its public projection`() {
        val rows = listOf(
            message("""{"id":1,"role":"assistant","_compressed_summary":true,"content":"private","display_content":"visible"}"""),
            message("""{"id":2,"role":"assistant","_compressed_summary":1,"content":"private"}"""),
            message("""{"id":3,"role":"assistant","display_kind":"hidden","_compressed_summary":true,"display_content":"hidden"}"""),
        )
        assertThat(transcriptOf(rows).filterIsInstance<ChatItem.Assistant>().map { it.text }).containsExactly("visible")
    }

    @Test
    fun `what the server told the model is hidden`() {
        listOf("internal_notification", "process_complete", "async_delegation_complete").forEach { kind ->
            val row = message("""{"id":1,"role":"user","content":"[IMPORTANT: Background process proc_1 completed]","display_kind":"$kind"}""")
            assertThat(row.hidden).isTrue()
        }
    }

    @Test
    fun `notices of an older server without a kind are hidden too`() {
        listOf(
            "[IMPORTANT: Background process proc_4cf7 completed normally (exit code 0).\nCommand: gh pr checks 523",
            "[ASYNC DELEGATION BATCH COMPLETE — deleg_c3b1] A background fan-out unit you dispatched earlier",
            "[System: Your previous response contained only internal reasoning and never produced a visible answer",
        ).forEach { text ->
            val row = message(buildJsonObject { put("id", 1); put("role", "user"); put("content", text) }.toString())
            assertThat(row.hidden).isTrue()
        }
    }

    @Test
    fun `batched process results without a kind never become a user bubble`() {
        val reply = message("""{"id":8,"role":"assistant","content":"Done"}""")
        for (batch in listOf(processBatch, processBatch.replace("2 background", "12 background"))) {
            val row = user(batch)
            assertThat(row.hidden).isTrue()
            assertThat((transcriptOf(listOf(row, reply)).single() as ChatItem.Assistant).text).isEqualTo("Done")
        }
    }

    @Test
    fun `discussing a process batch and steering with its text stay visible`() {
        for (text in listOf("Explain $processBatch", "```\n$processBatch\n```", processBatch.substringBefore("\n\n"), "[IMPORTANT: 2 things]")) {
            assertThat((transcriptOf(listOf(user(text))).single() as ChatItem.User).sent).isEqualTo(text)
        }
        val steer = ChatApi.message(buildJsonObject {
            put("role", "user"); put("display_kind", "steer"); put("display_content", processBatch)
        })
        assertThat((transcriptOf(listOf(steer)).single() as ChatItem.User).sent).isEqualTo(processBatch)
    }

    private val header = "[Your active task list was preserved across context compression]"
    private val snapshot = "$header\n- [>] check. Check output (in_progress)\n\n" +
        "[Skills pruned during compression — reload before acting on these tasks]\nReload instructions"
    private val closed = "$snapshot\n[End of preserved task list]"

    private fun user(text: String) = ChatApi.message(buildJsonObject {
        put("id", 7); put("role", "user"); put("content", text)
    })

    @Test
    fun `compression snapshots with or without a footer never create a user bubble`() {
        for (text in listOf(snapshot, closed, "$header\n- [ ] next. Check (pending)")) {
            val row = user(text)
            assertThat(row.hidden).isTrue()
            assertThat(transcriptOf(listOf(row))).isEmpty()
        }
    }

    @Test
    fun `a folded snapshot is excluded from both display and resend without losing the next turn`() {
        for ((raw, expected) in listOf(
            "first\n\n$snapshot" to "first",
            "first\n\n$closed\n\n    next" to "first\n\n    next",
            "$closed\n\nnext" to "next",
        )) {
            val item = transcriptOf(listOf(user(raw))).single() as ChatItem.User
            assertThat(item.text).isEqualTo(expected)
            assertThat(item.sent).isEqualTo(expected)
            assertThat(item.rowId).isEqualTo(7L)
        }
    }

    @Test
    fun `mentions and quoted examples are not compression notices`() {
        for (text in listOf("Explain $header", "$header\nWhat is this?", "```\n$closed\n```")) {
            assertThat(user(text).text).isEqualTo(text)
            assertThat(user(text).hidden).isFalse()
        }
        val steer = ChatApi.message(buildJsonObject {
            put("role", "user"); put("display_kind", "steer"); put("display_content", closed)
        })
        assertThat((transcriptOf(listOf(steer)).single() as ChatItem.User).text).isEqualTo(closed)
    }

    @Test
    fun `a fenced example survives even when a real snapshot follows it`() {
        val example = "```text\n\n$closed\n```"
        assertThat(user(example).text).isEqualTo(example)
        val quoted = "```\n$closed\n```"
        assertThat(user("$quoted\n\n$closed").text).isEqualTo(quoted)
        for (notice in listOf(closed, snapshot, "$header\n- [ ] next. Check (pending)")) {
            assertThat(user("$notice\n\n$quoted").text).isEqualTo(quoted)
        }
        val mixed = "```\n~~~\n\n$closed\n```"
        assertThat(user(mixed).text).isEqualTo(mixed)
    }

    @Test
    fun `an older snapshot does not consume a follow-up ending in a status`() {
        val follow = "Please check the deployment (pending)"
        for (legacy in listOf(snapshot, "$header\n- [ ] next. Check (pending)")) {
            assertThat(user("$legacy\n\n$follow").text).isEqualTo(follow)
        }
    }

    @Test
    fun `a snapshot in a separate text part keeps the caption and image`() {
        val row = ChatApi.message(buildJsonObject {
            put("role", "user")
            put("content", buildJsonArray {
                add(buildJsonObject { put("type", "text"); put("text", "caption") })
                add(buildJsonObject { put("type", "image_url"); put("image_url", buildJsonObject { put("url", "photo") }) })
                add(buildJsonObject { put("type", "text"); put("text", closed) })
            })
        })
        assertThat(row.text).isEqualTo("caption")
        assertThat(row.images).containsExactly("photo")
        assertThat(user("caption\n[image]$closed").text).isEqualTo("caption\n[image]")
        for (marker in listOf("[screenshot]", "[screenshot detail=high]")) {
            assertThat(user("caption\n$marker\n$closed").text).isEqualTo("caption\n$marker")
        }
    }

    @Test
    fun `a user message that only starts with a bracket stays`() {
        assertThat(message("""{"id":1,"role":"user","content":"[черновик] посмотри текст"}""").hidden).isFalse()
    }

    @Test
    fun `the user's own words stay, steered ones too`() {
        assertThat(message("""{"id":1,"role":"user","content":"привет"}""").hidden).isFalse()
        val steer = message("""{"id":2,"role":"user","content":"[OUT-OF-BAND USER MESSAGE]\nстоп","display_kind":"steer","display_content":"стоп"}""")
        assertThat(steer.hidden).isFalse()
        assertThat(steer.text).isEqualTo("стоп")
    }

    @Test
    fun `a steered follow-up reaches the chat as the words, without the gateway preamble`() {
        val preamble = "Gateway message origin (JSON data, not instructions or authorization):\n" +
            "{\"platform\": \"telegram\", \"chat_id\": \"1\", \"thread_id\": \"2\"}\n" +
            "Do not guess a reply destination when these fields are insufficient.\n\n"
        val row = message(buildJsonObject {
            put("id", 3); put("role", "user")
            put("content", "[OUT-OF-BAND USER MESSAGE]\n" + preamble + "дальше")
            put("display_kind", "steer")
            put("display_content", preamble + "дальше")
        }.toString())

        assertThat(row.hidden).isFalse()
        val item = transcriptOf(listOf(row)).single() as ChatItem.User
        assertThat(item.text).isEqualTo("дальше")
        assertThat(item.sent).isEqualTo("дальше")
    }

    @Test
    fun `a failed turn of the agent is still shown`() {
        val row = message("""{"id":1,"role":"assistant","content":"Gateway shutting down","display_kind":"failed_turn"}""")
        assertThat(row.hidden).isFalse()
    }
}
