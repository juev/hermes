package org.evsyukov.hermes.chat

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.evsyukov.hermes.data.remote.string

/**
 * The latest known state of one delegated child, as the chat shows it: the goal the server reported,
 * where the child is in its lifecycle and, at most, the one tool call it last ran. The card is updated
 * in place and never keeps the commands, output or reasoning the child produced.
 */
data class SubagentCard(
    /** Stable identity of the child: its `subagent_id`, or the delegation/task pair the event names. */
    val id: String,
    val goal: String,
    val status: SubagentStatus?,
    /** The child reached a terminal status reported by the server; later events do not reopen it. */
    val terminal: Boolean = false,
    val taskIndex: Int = 0,
    val taskCount: Int = 1,
    val toolName: String? = null,
    /** The newest tool/command preview the server reported, one line, already sanitized by it. */
    val preview: String? = null,
    /**
     * The transcript key of the assistant turn that was open when the child first appeared: the card
     * stands under that turn and keeps that place as later messages arrive. Null for an event with no
     * open answer to attach to.
     */
    val anchor: String? = null,
)

/** The lifecycle of a delegated child, spliced from the server's canonical and older event names. */
enum class SubagentStatus { QUEUED, RUNNING, COMPLETED, FAILED, ERROR, TIMEOUT, INTERRUPTED }

/**
 * One `subagent.*` frame folded into the cards of a chat: the same child updates the same card, only
 * its newest tool is kept, and a child that reached a terminal status from the server is not reopened
 * by a late frame. Identity comes only from what the server reported (`subagent_id`, then the
 * delegation/task pair, then goal/task); nothing is correlated with the ordinary `delegate_task` tool
 * call, which has no shared identifier on the wire.
 */
internal fun applySubagentEvent(cards: List<SubagentCard>, type: String, payload: JsonObject, anchor: String? = null): List<SubagentCard> {
    if (!type.startsWith("subagent.")) return cards
    val kind = type.removePrefix("subagent.")
    val id = subagentIdentity(payload) ?: return cards
    val index = cards.indexOfFirst { it.id == id }
    val existing = cards.getOrNull(index)
    // The server said how the child ended; nothing that arrives later makes it run again.
    if (existing?.terminal == true) return cards

    val goal = payload.string("goal")?.trim().takeUnless { it.isNullOrEmpty() } ?: existing?.goal.orEmpty()
    val reported = subagentStatus(payload.string("status"))
    val terminalKinds = setOf("complete", "completed", "finished", "done", "failed", "error", "timeout", "timed_out", "interrupted", "cancelled", "canceled", "stopped")
    val status = when (kind) {
        "spawn_requested", "spawn", "queued" -> SubagentStatus.QUEUED
        "start", "started", "progress", "thinking" -> SubagentStatus.RUNNING
        "tool", "tool_started" -> SubagentStatus.RUNNING
        "complete", "completed", "finished", "done" -> reported?.takeIf { it.terminal } ?: existing?.status?.takeIf { it.terminal }
        "failed" -> reported?.takeIf { it.terminal } ?: SubagentStatus.FAILED
        "error" -> SubagentStatus.ERROR
        "timeout", "timed_out" -> SubagentStatus.TIMEOUT
        "interrupted", "cancelled", "canceled", "stopped" -> SubagentStatus.INTERRUPTED
        else -> return cards
    }
    // A queued frame that arrives after the child started must not put it back in the queue.
    val keep = existing ?: SubagentCard(id, goal, status, taskIndex = payload.index("task_index"), taskCount = payload.count("task_count"), anchor = anchor)
    val effective = if (existing != null && existing.status == SubagentStatus.RUNNING && status == SubagentStatus.QUEUED) existing.status else status
    // Only a tool frame moves the preview; progress/thinking frames carry no command and never
    // accumulate. A tool without a preview clears the previous command instead of showing a stale one.
    val toolName: String?
    val preview: String?
    if (kind == "tool" || kind == "tool_started") {
        toolName = payload.string("tool_name")?.trim()?.takeUnless { it.isEmpty() }
        preview = (payload.string("tool_preview") ?: payload.string("text"))?.let(::oneLine)?.takeUnless { it.isEmpty() }
    } else {
        toolName = existing?.toolName
        preview = existing?.preview
    }
    val updated = keep.copy(
        goal = goal,
        status = effective,
        terminal = kind in terminalKinds,
        taskIndex = payload.index("task_index").takeIf { it > 0 } ?: keep.taskIndex,
        taskCount = payload.count("task_count").takeIf { it > 1 } ?: keep.taskCount,
        toolName = toolName,
        preview = preview,
    )
    return if (index >= 0) cards.toMutableList().also { it[index] = updated } else cards + updated
}

private fun subagentIdentity(payload: JsonObject): String? {
    payload.string("subagent_id")?.trim()?.takeUnless { it.isEmpty() }?.let { return it }
    val index = payload.index("task_index")
    payload.string("delegation_id")?.trim()?.takeUnless { it.isEmpty() }?.let { return "delegation:$it:$index" }
    val goal = payload.string("goal")?.trim().orEmpty()
    return if (goal.isEmpty()) null else "goal:$goal:$index"
}

internal fun JsonObject.rosterSubagentId(): String? =
    (this["subagent_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

/** The entire live list must be usable before absence of an ID means anything. */
internal fun liveSubagentIds(result: JsonElement): Set<String>? {
    val rows = (result as? JsonObject)?.get("subagents") as? JsonArray ?: return null
    val ids = HashSet<String>()
    for (row in rows) {
        val id = (row as? JsonObject)?.rosterSubagentId() ?: return null
        if (!ids.add(id)) return null
    }
    return ids
}

private fun subagentStatus(status: String?): SubagentStatus? = when (status?.trim()?.lowercase()) {
    "queued" -> SubagentStatus.QUEUED
    "running", "started" -> SubagentStatus.RUNNING
    "completed", "complete", "done", "success", "succeeded" -> SubagentStatus.COMPLETED
    "failed", "failure" -> SubagentStatus.FAILED
    "error" -> SubagentStatus.ERROR
    "timeout", "timed_out", "timed-out" -> SubagentStatus.TIMEOUT
    "interrupted", "cancelled", "canceled", "stopped" -> SubagentStatus.INTERRUPTED
    else -> null
}

private val SubagentStatus?.terminal: Boolean
    get() = this == SubagentStatus.COMPLETED || this == SubagentStatus.FAILED || this == SubagentStatus.ERROR ||
        this == SubagentStatus.TIMEOUT || this == SubagentStatus.INTERRUPTED

private fun JsonObject.index(key: String): Int = string(key)?.toIntOrNull()?.coerceAtLeast(0) ?: 0

private fun JsonObject.count(key: String): Int = string(key)?.toIntOrNull()?.coerceAtLeast(1) ?: 1

/** The server already sanitizes child previews; the card still shows one bounded line of it. */
private fun oneLine(text: String): String = text.lineSequence().firstOrNull()?.trim()?.take(200).orEmpty()
