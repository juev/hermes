package org.evsyukov.hermes.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Lightbulb
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import org.evsyukov.hermes.R
import java.io.File
import java.time.LocalDate
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.evsyukov.hermes.chat.Attachment
import org.evsyukov.hermes.chat.ChatItem
import org.evsyukov.hermes.chat.CommandState
import org.evsyukov.hermes.chat.ConnectionOp
import org.evsyukov.hermes.chat.DayLabel
import org.evsyukov.hermes.chat.Delivery
import org.evsyukov.hermes.chat.Invocation
import org.evsyukov.hermes.chat.LocalAttachment
import org.evsyukov.hermes.chat.ObservationFile
import org.evsyukov.hermes.chat.Part
import org.evsyukov.hermes.chat.ToolRun
import org.evsyukov.hermes.chat.formatDay
import org.evsyukov.hermes.chat.isSilentReply
import org.evsyukov.hermes.chat.replyText
import org.evsyukov.hermes.chat.stripCitations
import org.evsyukov.hermes.ui.common.MarkdownText
import org.evsyukov.hermes.ui.common.keepLineBreaks
import org.evsyukov.hermes.ui.theme.ChatTheme

/** What a message can ask the screen to do. */
class MessageActions(
    val copy: (String) -> Unit,
    val share: (String) -> Unit,
    val speak: (String) -> Unit,

    val regenerate: (() -> Unit)?,
    val edit: (ChatItem.User) -> Unit,
    val openFile: (String) -> Unit,
    /** Downloads a file of the server for an inline picture; null while it cannot. */
    val loadFile: suspend (String) -> File?,
    val openLocal: (LocalAttachment) -> Unit = {},
    val remoteFilesEnabled: Boolean = true,
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun UserBubble(item: ChatItem.User, last: Boolean, actions: MessageActions, files: List<ObservationFile> = emptyList()) {
    val colors = ChatTheme.colors
    val haptics = LocalHapticFeedback.current
    var menu by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(start = 48.dp, end = 16.dp, top = 8.dp, bottom = 8.dp), horizontalAlignment = Alignment.End) {
        if (item.attachments.isNotEmpty()) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(item.attachments.size) { index ->
                    val attachment = item.attachments[index]
                    val local = files.getOrNull(index)
                    key(attachment.path, index, local) { AttachmentThumb(attachment, actions, local) }
                }
            }
            Spacer(Modifier.size(6.dp))
        }
        item.invocation?.let { InvocationChip(it) }
        if (item.text.isNotBlank()) {
            Box {
                // What the user wrote reads as Markdown; the message a reply answers comes first as a quote.
                val quote = item.quote?.let { q -> q.lines().joinToString("\n") { "> $it" } + "\n\n" }.orEmpty()
                MarkdownText(
                    quote + keepLineBreaks(item.text),
                    inBubble = true,
                    modifier = Modifier
                        .clip(RoundedCornerShape(22.dp))
                        .background(colors.userBubble)
                        .combinedClickable(onClick = {}, onLongClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            menu = true
                        })
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                )
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.common_copy)) }, leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) }, onClick = { menu = false; actions.copy(item.text) })
                    if (last) {
                        DropdownMenuItem(text = { Text(stringResource(R.string.chat_edit)) }, leadingIcon = { Icon(Icons.Outlined.Edit, null) }, onClick = { menu = false; actions.edit(item) })
                    }
                    DropdownMenuItem(text = { Text(stringResource(R.string.common_share)) }, leadingIcon = { Icon(Icons.Outlined.Share, null) }, onClick = { menu = false; actions.share(item.text) })
                }
            }
        }
        if (item.delivery != Delivery.SENT) {
            Spacer(Modifier.size(4.dp))
            val note = when (item.delivery) {
                Delivery.SENDING -> R.string.chat_delivery_sending
                Delivery.QUEUED -> R.string.chat_delivery_queued
                Delivery.REDIRECTED -> R.string.chat_delivery_redirected
                Delivery.STEERED -> R.string.chat_delivery_steered
                Delivery.STARTED -> R.string.chat_delivery_started
                Delivery.CANCELLED -> R.string.chat_delivery_cancelled
                Delivery.UNKNOWN -> R.string.chat_delivery_unknown
                else -> R.string.chat_delivery_failed
            }
            Text(
                stringResource(note),
                color = if (item.delivery == Delivery.FAILED) colors.dangerText else colors.faintText,
                fontSize = 11.sp,
                modifier = Modifier.padding(end = 4.dp),
            )
        }
    }
}

/**
 * The skills or the cron run a message was expanded into: their names in a chip, and the text the
 * model got under it on a tap.
 */
@Composable
private fun InvocationChip(invocation: Invocation) {
    val colors = ChatTheme.colors
    var open by remember { mutableStateOf(false) }
    val names = invocation.skills.joinToString(" · ")
    val label = if (invocation.cron) listOf(stringResource(R.string.chat_cron_run), names).filter { it.isNotEmpty() }.joinToString(" · ") else names
    Column(horizontalAlignment = Alignment.End) {
        Row(
            Modifier.clip(RoundedCornerShape(14.dp)).border(1.dp, colors.composerBorder, RoundedCornerShape(14.dp))
                .clickable { open = !open }.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(if (invocation.cron) Icons.Outlined.Schedule else Icons.AutoMirrored.Outlined.MenuBook, null, tint = colors.faintText, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(label, color = colors.secondaryText, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 240.dp))
            Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, tint = colors.faintText, modifier = Modifier.size(16.dp))
        }
        AnimatedVisibility(open) {
            Box(
                Modifier.padding(top = 6.dp).clip(RoundedCornerShape(14.dp)).background(colors.userBubble)
                    .heightIn(max = 360.dp).verticalScroll(rememberScrollState()).padding(12.dp),
            ) {
                SelectionContainer { MarkdownText(invocation.full, aside = true, inBubble = true) }
            }
        }
        Spacer(Modifier.size(6.dp))
    }
}

/** A cron report the server filed into the chat: on the side of the agent, under the name of the job. */
@Composable
fun CronReportMessage(item: ChatItem.CronReport) {
    if (item.text.isSilentReply()) return
    val colors = ChatTheme.colors
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Schedule, stringResource(R.string.chat_cron_report), tint = colors.faintText, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(item.job, color = colors.secondaryText, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        val text = remember(item.text) { stripCitations(item.text) }
        if (text.isNotBlank()) SelectionContainer { MarkdownText(keepLineBreaks(text), Modifier.fillMaxWidth().padding(vertical = 4.dp)) }
    }
}

/** A chat command and its outcome: output, refusal or state — not an assistant turn. */
@Composable
fun CommandCard(item: ChatItem.Command) {
    val colors = ChatTheme.colors
    val tint = when (item.state) {
        CommandState.REFUSED, CommandState.FAILED -> colors.danger
        CommandState.PENDING -> colors.faintText
        CommandState.OK -> colors.secondaryText
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Terminal, null, tint = tint, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                buildString {
                    append('/').append(item.name)
                    if (item.arg.isNotBlank()) append(' ').append(item.arg)
                },
                color = colors.secondaryText, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
        if (item.output.isNotBlank()) {
            Text(item.output, color = tint, fontSize = 13.sp, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp))
        }
    }
}

@Composable
private fun AttachmentThumb(attachment: Attachment, actions: MessageActions, local: ObservationFile?) {
    val colors = ChatTheme.colors
    if (attachment.image && local != null && local.name == attachment.name && local.mime?.startsWith("image/") == true) {
        val scope = rememberCoroutineScope()
        val model by produceState<Any?>(local.image?.model, local) {
            if (value == null && !local.external) value = withContext(Dispatchers.Default) {
                try { Base64.getDecoder().decode(local.base64) } catch (_: IllegalArgumentException) { null }
            }
        }
        AsyncImage(
            model, attachment.name, contentScale = ContentScale.Crop,
            modifier = Modifier.size(96.dp).clip(RoundedCornerShape(14.dp)).clickable(enabled = model != null) {
                scope.launch {
                    val bytes = when (val data = model) {
                        is ByteArray -> data
                        is File -> withContext(Dispatchers.IO) {
                            try { data.readBytes() } catch (_: java.io.IOException) { null }
                        }
                        else -> null
                    }
                    if (bytes != null) actions.openLocal(LocalAttachment(local.name, local.mime, bytes))
                }
            },
        )
        return
    }
    val onServer = attachment.path.startsWith("/") || attachment.path.contains('/')
    if (attachment.image && onServer) {
        val file by produceState<File?>(null, attachment.path, actions.remoteFilesEnabled) {
            if (actions.remoteFilesEnabled && value == null) value = actions.loadFile(attachment.path)
        }
        Box(
            Modifier.size(96.dp).clip(RoundedCornerShape(14.dp)).background(colors.userBubble)
                .clickable(enabled = actions.remoteFilesEnabled) { actions.openFile(attachment.path) },
            contentAlignment = Alignment.Center,
        ) {
            val loaded = file
            if (loaded != null) AsyncImage(loaded, attachment.name, contentScale = ContentScale.Crop, modifier = Modifier.size(96.dp))
            else Icon(Icons.AutoMirrored.Outlined.InsertDriveFile, null, tint = colors.faintText)
        }
    } else {
        FileChip(attachment.name, enabled = onServer && actions.remoteFilesEnabled) { actions.openFile(attachment.path) }
    }
}

@Composable
fun FileChip(name: String, enabled: Boolean = true, onClick: () -> Unit) {
    val colors = ChatTheme.colors
    Row(
        Modifier.clip(RoundedCornerShape(14.dp)).border(1.dp, colors.composerBorder, RoundedCornerShape(14.dp)).clickable(enabled = enabled, onClick = onClick).padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)).background(colors.contrast), contentAlignment = Alignment.Center) {
            Text(name.substringAfterLast('.', "").take(4).uppercase().ifEmpty { "FILE" }, color = colors.onContrast, fontSize = 9.sp)
        }
        Spacer(Modifier.width(10.dp))
        Text(name, color = colors.text, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 200.dp))
    }
}

@Composable
fun AssistantMessage(
    item: ChatItem.Assistant,
    last: Boolean,
    showReasoning: Boolean,
    status: String?,
    actions: MessageActions,
    connections: List<ConnectionOp> = emptyList(),
    connectionActions: ConnectionActions? = null,
) {
    val colors = ChatTheme.colors
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        if (item.parts.isEmpty() && item.streaming) {
            TypingDot(status)
        }
        val blocks = remember(item.parts) { blocksOf(item.parts) }
        blocks.forEachIndexed { index, block ->
            when (block) {
                is Block.Text -> {
                    val text = block.text
                    if (text.isNotBlank()) SelectionContainer { MarkdownText(keepLineBreaks(text), Modifier.fillMaxWidth().padding(vertical = 4.dp)) }
                }
                is Block.Work -> WorkLine(block, streaming = item.streaming && index == blocks.lastIndex, showReasoning = showReasoning)
            }
        }
        // The cards of the tools of this answer, outside a folded line of work.
        if (connectionActions != null) connections.forEach { ConnectionCard(it, connectionActions) }
        if (item.streaming && item.parts.isNotEmpty() && item.parts.last() !is Part.Text) TypingDot(status)
        val media = item.media
        if (media.isNotEmpty()) {
            Spacer(Modifier.size(6.dp))
            media.forEach { path -> key(path) { MediaCard(path, actions) } }
        }
        item.error?.let { error ->
            Row(
                Modifier.fillMaxWidth().padding(top = 8.dp).clip(RoundedCornerShape(12.dp)).background(colors.danger.copy(alpha = 0.12f)).padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Outlined.ErrorOutline, null, tint = colors.danger)
                Spacer(Modifier.width(8.dp))
                Text(error.ifBlank { stringResource(R.string.error_model) }, color = colors.text, fontSize = 14.sp, modifier = Modifier.weight(1f))
                val regenerate = actions.regenerate
                if (last && regenerate != null) IconButton(onClick = regenerate) { Icon(Icons.Outlined.Refresh, stringResource(R.string.chat_retry), tint = colors.text) }
            }
        }
        if (item.interrupted) Text(stringResource(R.string.chat_stopped), color = colors.faintText, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
        if (!item.streaming) {
            val text = remember(item.parts) {
                item.parts.filterIsInstance<Part.Text>().filterNot { it.interim }
                    .map { replyText(it.text) }.filter { it.isNotBlank() }.joinToString("\n\n")
            }
            if (text.isNotBlank()) ActionBar(text, last, actions)
        }
    }
}

@Composable
private fun ActionBar(text: String, last: Boolean, actions: MessageActions) {
    val tint = ChatTheme.colors.secondaryText
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1500)
            copied = false
        }
    }
    Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        SmallAction(if (copied) Icons.Outlined.Check else Icons.Outlined.ContentCopy, stringResource(R.string.common_copy), tint) {
            actions.copy(text)
            copied = true
        }
        SmallAction(Icons.AutoMirrored.Outlined.VolumeUp, stringResource(R.string.chat_read_aloud), tint) { actions.speak(text) }
        SmallAction(Icons.Outlined.Share, stringResource(R.string.common_share), tint) { actions.share(text) }
        val regenerate = actions.regenerate
        if (last && regenerate != null) SmallAction(Icons.Outlined.Refresh, stringResource(R.string.chat_regenerate), tint, regenerate)
    }
}

@Composable
private fun SmallAction(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, tint: androidx.compose.ui.graphics.Color, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.size(36.dp)) { Icon(icon, label, tint = tint, modifier = Modifier.size(18.dp)) }
}

@Composable
private fun ReasoningBlock(text: String, streaming: Boolean, open: Boolean) {
    val colors = ChatTheme.colors
    var expanded by remember { mutableStateOf(open) }
    Column(Modifier.padding(vertical = 4.dp)) {
        Row(Modifier.clip(RoundedCornerShape(8.dp)).clickable { expanded = !expanded }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Lightbulb, null, tint = colors.faintText, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(if (streaming) R.string.chat_reasoning_live else R.string.chat_reasoning), color = colors.secondaryText, fontSize = 14.sp)
            Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, tint = colors.faintText, modifier = Modifier.size(18.dp))
        }
        AnimatedVisibility(expanded) {
            MarkdownText(keepLineBreaks(text.trim()), Modifier.padding(start = 22.dp, top = 4.dp), aside = true)
        }
    }
}

/**
 * One line for everything a turn did between two pieces of text: how many calls, which of them, and
 * whether it also thought. Opening it gives the runs and the reasoning back, each where it was produced.
 */
@Composable
private fun WorkLine(work: Block.Work, streaming: Boolean, showReasoning: Boolean) {
    val colors = ChatTheme.colors
    var expanded by remember { mutableStateOf(showReasoning) }
    val runs = work.runs
    val running = runs.any { !it.done }
    val pieces = mutableListOf<String>()
    if (runs.isNotEmpty()) {
        pieces += pluralStringResource(R.plurals.chat_work_runs, runs.size, runs.size)
        // The first three calls by name, as the desktop app counts them; the rest only in the number.
        val names = runs.take(3).joinToString(", ") { it.name }
        pieces += if (runs.size > 3) "$names +${runs.size - 3}" else names
    }
    if (work.reasoning) pieces += stringResource(R.string.chat_work_reasoning)
    Column(Modifier.padding(vertical = 2.dp)) {
        Row(Modifier.clip(RoundedCornerShape(8.dp)).clickable { expanded = !expanded }.padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            if (running) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.5.dp, color = colors.secondaryText)
            else Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, tint = colors.faintText, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                pieces.joinToString(" · "),
                color = colors.secondaryText, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        AnimatedVisibility(expanded) {
            Column(Modifier.padding(start = 12.dp)) {
                work.parts.forEachIndexed { index, part ->
                    when (part) {
                        is Part.Tool -> ToolRow(part.run)
                        is Part.Reasoning -> ReasoningBlock(part.text, streaming = streaming && index == work.parts.lastIndex, open = showReasoning)
                        is Part.Text -> Unit
                    }
                }
            }
        }
    }
}

/** The line that opens a day: the date between two thin rules, quiet enough to read past. */
@Composable
fun DaySeparator(day: LocalDate) {
    val colors = ChatTheme.colors
    val label = when (val words = formatDay(day, LocalDate.now(), LocalConfiguration.current.locales[0])) {
        DayLabel.Today -> stringResource(R.string.chat_day_today)
        DayLabel.Yesterday -> stringResource(R.string.chat_day_yesterday)
        is DayLabel.Date -> words.text
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f).height(1.dp).background(colors.divider))
        Text(label, color = colors.faintText, fontSize = 12.sp, maxLines = 1, modifier = Modifier.padding(horizontal = 10.dp))
        Box(Modifier.weight(1f).height(1.dp).background(colors.divider))
    }
}

@Composable
private fun ToolRow(run: ToolRun) {
    val colors = ChatTheme.colors
    var expanded by remember { mutableStateOf(false) }
    Column(Modifier.padding(vertical = 2.dp)) {
        Row(
            Modifier.clip(RoundedCornerShape(8.dp)).clickable { expanded = !expanded }.padding(vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (run.done) {
                Icon(Icons.Outlined.Build, null, tint = colors.faintText, modifier = Modifier.size(15.dp))
            } else {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.5.dp, color = colors.secondaryText)
            }
            Spacer(Modifier.width(8.dp))
            Text(toolTitle(run), color = colors.secondaryText, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            run.durationSeconds?.let { Text("  " + stringResource(R.string.chat_seconds, it), color = colors.faintText, fontSize = 12.sp) }
        }
        AnimatedVisibility(expanded) {
            Column(
                Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 6.dp).clip(RoundedCornerShape(10.dp)).background(colors.codeBackground).padding(10.dp)
                    .heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
            ) {
                val args = run.args.takeIf { it.isNotBlank() && it != "{}" }
                val summary = run.summary?.takeIf { it.isNotBlank() }
                val output = run.output
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (args == null && summary == null && output == null) Printed(stringResource(R.string.chat_no_details))
                        args?.let { Printed(it) }
                        summary?.let { Text(it, color = colors.secondaryText, fontSize = 13.sp) }
                        // Prose a tool returned reads as Markdown; what a program printed keeps its characters.
                        output?.let { if (it.markdown) MarkdownText(it.text, aside = true) else Printed(it.text) }
                    }
                }
            }
        }
    }
}

@Composable
private fun Printed(text: String) {
    Text(
        text,
        color = ChatTheme.colors.secondaryText, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
        modifier = Modifier.horizontalScroll(rememberScrollState()),
    )
}

/** A short human title for a tool call: the context the server gave, or the tool name. */
@Composable
private fun toolTitle(run: ToolRun): String {
    val title = when (run.name) {
        "terminal" -> R.string.chat_tool_terminal
        "web_search" -> R.string.chat_tool_web_search
        "web_extract" -> R.string.chat_tool_web_extract
        "read_file" -> R.string.chat_tool_read_file
        "write_file" -> R.string.chat_tool_write_file
        "patch" -> R.string.chat_tool_patch
        "search_files" -> R.string.chat_tool_search_files
        "browser_navigate" -> R.string.chat_tool_browser
        "memory" -> R.string.chat_tool_memory
        "skill_view", "skills_list" -> R.string.chat_tool_skills
        "todo" -> R.string.chat_tool_todo
        "delegate_task" -> R.string.chat_tool_delegate
        "vision_analyze" -> R.string.chat_tool_vision
        else -> null
    }
    val name = if (title != null) stringResource(title) else run.name
    return if (run.context.isNotBlank()) "$name · ${run.context}" else name
}

@Composable
private fun MediaCard(path: String, actions: MessageActions) {
    val name = path.substringAfterLast('/')
    val image = name.substringAfterLast('.').lowercase() in setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")
    if (image) {
        val file by produceState<File?>(null, path, actions.remoteFilesEnabled) {
            if (actions.remoteFilesEnabled && value == null) value = actions.loadFile(path)
        }
        Box(
            Modifier.padding(vertical = 4.dp).clip(RoundedCornerShape(16.dp)).background(ChatTheme.colors.userBubble)
                .clickable(enabled = actions.remoteFilesEnabled) { actions.openFile(path) }
                .widthIn(max = 320.dp).heightIn(min = 120.dp, max = 400.dp),
            contentAlignment = Alignment.Center,
        ) {
            val loaded = file
            if (loaded != null) AsyncImage(loaded, name, contentScale = ContentScale.Fit)
            else if (actions.remoteFilesEnabled) CircularProgressIndicator(Modifier.size(24.dp))
            else Icon(Icons.AutoMirrored.Outlined.InsertDriveFile, name, tint = ChatTheme.colors.faintText)
        }
    } else {
        Box(Modifier.padding(vertical = 4.dp)) { FileChip(name, enabled = actions.remoteFilesEnabled) { actions.openFile(path) } }
    }
}

/** The answer that has not begun yet: the typing dot and what the app waits for. */
@Composable
fun PendingReply(status: String?) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) { TypingDot(status) }
}

@Composable
private fun TypingDot(status: String?) {
    val transition = rememberInfiniteTransition(label = "typing")
    val alpha by transition.animateFloat(0.3f, 1f, infiniteRepeatable(tween(600), RepeatMode.Reverse), label = "alpha")
    Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(12.dp).alpha(alpha).clip(CircleShape).background(ChatTheme.colors.text))
        status?.let {
            Spacer(Modifier.width(10.dp))
            Text(it, color = ChatTheme.colors.faintText, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
