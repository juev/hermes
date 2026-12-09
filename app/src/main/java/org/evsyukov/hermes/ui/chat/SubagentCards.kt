package org.evsyukov.hermes.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.evsyukov.hermes.R
import org.evsyukov.hermes.chat.SubagentCard
import org.evsyukov.hermes.chat.SubagentStatus
import org.evsyukov.hermes.ui.theme.ChatTheme

/**
 * One delegated child of the running chat: its goal, whether it is queued, running or finished, and
 * at most the newest tool the server reported. It is a card of its own and stays in place while the
 * child works; its commands, output and reasoning are never collected here.
 */
@Composable
fun SubagentCardView(card: SubagentCard, modifier: Modifier = Modifier) {
    val colors = ChatTheme.colors
    val failed = card.status == SubagentStatus.FAILED || card.status == SubagentStatus.ERROR
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(14.dp))
            .border(1.dp, if (failed) colors.danger.copy(alpha = 0.5f) else colors.composerBorder, RoundedCornerShape(14.dp))
            .background(colors.background)
            .semantics(mergeDescendants = true) {}
            .testTag("subagent-card")
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Hub, null, tint = colors.faintText, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.chat_tool_delegate), color = colors.secondaryText, fontSize = 12.sp)
            if (card.taskCount > 1) {
                Spacer(Modifier.width(4.dp))
                Text("${card.taskIndex + 1}/${card.taskCount}", color = colors.faintText, fontSize = 12.sp)
            }
            Spacer(Modifier.weight(1f))
            if (card.status == SubagentStatus.RUNNING) {
                CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.5.dp, color = colors.secondaryText)
                Spacer(Modifier.width(6.dp))
            }
            Text(
                stringResource(subagentStatusLabel(card)),
                color = if (failed) colors.danger else colors.secondaryText,
                fontSize = 12.sp,
                maxLines = 1,
            )
        }
        if (card.goal.isNotBlank()) {
            Spacer(Modifier.size(4.dp))
            Text(card.goal, color = colors.text, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        // The server may name the tool without a preview; the latest action is still worth one line.
        val action = when {
            !card.toolName.isNullOrBlank() && !card.preview.isNullOrBlank() -> "${card.toolName} · ${card.preview}"
            !card.toolName.isNullOrBlank() -> card.toolName
            else -> card.preview
        }
        if (!action.isNullOrBlank()) {
            Spacer(Modifier.size(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Terminal, null, tint = colors.faintText, modifier = Modifier.size(13.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    action,
                    color = colors.faintText, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private fun subagentStatusLabel(card: SubagentCard): Int = when (card.status) {
    SubagentStatus.QUEUED -> R.string.chat_subagent_queued
    SubagentStatus.RUNNING -> R.string.chat_subagent_running
    SubagentStatus.COMPLETED -> R.string.chat_subagent_completed
    SubagentStatus.FAILED, SubagentStatus.ERROR -> R.string.chat_subagent_failed
    SubagentStatus.TIMEOUT -> R.string.chat_subagent_timed_out
    SubagentStatus.INTERRUPTED -> R.string.chat_subagent_interrupted
    null -> if (card.terminal) R.string.chat_subagent_finished else R.string.chat_subagent_running
}
