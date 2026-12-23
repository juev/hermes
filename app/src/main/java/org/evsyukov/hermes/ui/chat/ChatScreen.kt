package org.evsyukov.hermes.ui.chat

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.speech.tts.TextToSpeech
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Sort
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.DriveFileRenameOutline
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.evsyukov.hermes.R
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.evsyukov.hermes.chat.ChatController
import org.evsyukov.hermes.chat.ChatItem
import org.evsyukov.hermes.chat.ChatState
import org.evsyukov.hermes.chat.CorrectionPoint
import org.evsyukov.hermes.chat.Delivery
import org.evsyukov.hermes.chat.LocalAttachment
import org.evsyukov.hermes.chat.Part
import org.evsyukov.hermes.chat.QuestionState
import org.evsyukov.hermes.chat.TranscriptRow
import org.evsyukov.hermes.chat.transcriptRows
import org.evsyukov.hermes.data.cache.ReadingPosition
import org.evsyukov.hermes.data.remote.ModelChoices
import org.evsyukov.hermes.data.remote.SessionUsage
import org.evsyukov.hermes.data.settings.Settings
import org.evsyukov.hermes.ui.sidebar.RenameDialog
import org.evsyukov.hermes.ui.theme.ChatTheme

private val SUGGESTIONS = listOf(
    R.string.chat_suggestion_load,
    R.string.chat_suggestion_cron,
    R.string.chat_suggestion_news,
    R.string.chat_suggestion_plan,
)

internal fun displayedItems(state: ChatState): List<ChatItem> {
    val storedHistory = state.storedHistory
    val transcript = if (storedHistory == null) state.items else {
        val storedKeys = storedHistory.mapTo(HashSet()) { it.key }
        val working = state.items.associateBy { it.key }
        // A server echo can arrive before the completion receipt. Keep the local evidence intact.
        val local = state.items.filterIsInstance<ChatItem.User>()
            .filter { it.rowId == null && it.submissionId != null }.associateBy { it.submissionId }
        storedHistory.map { item ->
            val echo = if (item is ChatItem.User && item.submissionId != null) local[item.submissionId] else null
            if (echo != null) storedKeys += echo.key
            echo?.takeUnless { it.delivery == Delivery.SENT } ?: working[item.key] ?: item
        } + state.items.filterNot { it.key in storedKeys }
    }
    // Keep corrections out of the working stream: tool completions and the final text still
    // update one answer. Only the screen splits it, at Send rather than at a delayed receipt.
    val outgoing = state.observations.filter { it.standalone && !it.reconciled }
        .sortedWith(compareBy({ it.created }, { it.keys.firstOrNull()?.substringAfterLast(':')?.toLongOrNull() }))
    if (outgoing.isEmpty() && state.pending.isEmpty()) return transcript
    val seen = transcript.filterIsInstance<ChatItem.User>().mapNotNullTo(HashSet()) { it.submissionId }
    val pending = state.pending.associateBy { it.submissionId }
    fun latest(user: ChatItem.User): ChatItem.User {
        if (user.delivery != Delivery.QUEUED) return user
        return pending[user.submissionId]?.let { user.copy(delivery = it.delivery) } ?: user
    }
    val rows = transcript.mapTo(mutableListOf()) { if (it is ChatItem.User) latest(it) else it }
    val cuts = mutableMapOf<String, MutableList<Pair<CorrectionPoint, ChatItem.User>>>()
    val detached = mutableListOf<Pair<ChatItem.User, Double>>()
    for (observation in outgoing) {
        val user = observation.items.singleOrNull() as? ChatItem.User ?: continue
        if (user.submissionId?.let(seen::add) != true) continue
        val point = observation.point
        if (user.delivery !in inlineDeliveries) {
            rows += latest(user)
            continue
        }
        val sent = user.time ?: observation.created / 1000.0
        if (point == null) {
            if (user.delivery == Delivery.SENDING) rows += user else detached += user to sent
            continue
        }
        val prompt = rows.indexOfFirst { row ->
            row is ChatItem.User && (point.prompt != null && (row.submissionId == point.prompt || row.key == point.prompt) ||
                point.userRow != null && row.rowId == point.userRow)
        }
        val live = rows.firstOrNull { it.key == point.answer } as? ChatItem.Assistant
        val stored = if (prompt < 0) emptyList() else rows.asSequence().drop(prompt + 1)
            .takeWhile { it is ChatItem.Assistant || it is ChatItem.User && it.delivery in inlineDeliveries }
            .toList()
        // Unlike submissions, a steer has no ID. Require the same prompt and boundary, not just matching words.
        val echo = prompt + 1 + stored.size
        val candidate = rows.getOrNull(echo) as? ChatItem.User
        val answers = stored.filterIsInstance<ChatItem.Assistant>()
        if (prompt >= 0 && candidate != null && candidate.steer && candidate.submissionId == null &&
            candidate.text == user.text.trim() && point.matches(answers)) {
            // Keep the stored anchor for subsequent corrections, and the actual local delivery state.
            rows[echo] = user.copy(key = candidate.key, rowId = candidate.rowId)
            continue
        }
        // A saved turn can span multiple assistant bubbles. Consume only the exact prefix already shown.
        var cut: CorrectionPoint = point
        var answer = live ?: answers.firstOrNull()
        if (live == null) for (next in answers.drop(1)) {
            val previous = answer?.parts.orEmpty().filterIsInstance<Part.Text>().joinToString("") { it.text }
            if (previous.isEmpty() || !cut.prefix.joinToString("") { it.text }.startsWith(previous)) break
            var consumed = previous.length
            val remaining = cut.prefix.mapNotNull { part ->
                val rest = part.text.drop(consumed)
                consumed = (consumed - part.text.length).coerceAtLeast(0)
                if (rest.isEmpty()) null else part.copy(text = rest)
            }
            cut = cut.copy(prefix = remaining)
            answer = next
        }
        val target = answer ?: rows.firstOrNull {
            point.finalRow != null && it is ChatItem.Assistant && (it.key == "a${point.finalRow}" || point.finalRow in it.alternateRowIds)
        }
        when {
            target != null -> cuts.getOrPut(target.key) { mutableListOf() } += cut to user
            prompt >= 0 -> rows.add(echo, user)
            user.delivery == Delivery.SENDING -> rows += user
            else -> detached += user to sent
        }
    }
    // Resolve saved boundaries first. A legacy receipt must not claim an anchored correction.
    if (detached.isNotEmpty()) {
        // Cached pages populate items before storedHistory. Optimistic inserts aren't page neighbors.
        val history = storedHistory ?: state.items
        val pageStart = if (state.hasEarlier) history.firstNotNullOfOrNull { it.time } else null
        val available = rows.filterIsInstance<ChatItem.User>().filter { it.steer && it.submissionId == null }
            .mapTo(mutableSetOf()) { it.key }
        for ((user, sent) in detached) {
            if (pageStart != null && sent < pageStart) continue
            val slot = history.indexOfFirst { (it.time ?: Double.NEGATIVE_INFINITY) > sent }
                .let { if (it < 0) history.size else it }
            // Keep the server row unchanged: an ID-less echo can't identify the sending client.
            val echo = listOfNotNull(history.getOrNull(slot), history.getOrNull(slot - 1)).singleOrNull {
                it is ChatItem.User && it.key in available && it.rowId != null && it.text == user.text.trim() &&
                    it.time?.let { time -> kotlin.math.abs(time - sent) <= 5.0 } == true
            }
            if (echo != null) available.remove(echo.key)
            else {
                val next = rows.indexOfFirst { (it.time ?: Double.NEGATIVE_INFINITY) > sent }
                if (next < 0) rows += user else rows.add(next, user)
            }
        }
    }
    rows += state.pending.filter { it.submissionId?.let(seen::add) == true }
    if (cuts.isEmpty()) return rows
    return buildList {
        for (row in rows) {
            val points = cuts[row.key]
            if (row !is ChatItem.Assistant || points == null) add(row)
            else addAnswer(row, points)
        }
    }
}

private val inlineDeliveries = setOf(Delivery.SENDING, Delivery.REDIRECTED, Delivery.STEERED)

private fun CorrectionPoint.matches(answers: List<ChatItem.Assistant>): Boolean {
    val parts = answers.flatMap { it.parts }
    // Hermes trims the checkpoint, not the streamed deltas.
    val checkpoint = parts.filterIsInstance<Part.Text>().joinToString("") { it.text }
    return checkpoint.trim() == prefix.joinToString("") { it.text }.trim() &&
        parts.filterIsInstance<Part.Tool>().map { it.run.id }.toSet() == tools
}

private fun MutableList<ChatItem>.addAnswer(answer: ChatItem.Assistant, points: List<Pair<CorrectionPoint, ChatItem.User>>) {
    // Peel off continuations backwards. Only the tail owns streaming, errors and retry.
    val at = size
    var parts = answer.parts
    var key = answer.key
    for ((point, user) in points.asReversed()) {
        val before = mutableListOf<Part>()
        val after = mutableListOf<Part>()
        val prefix = ArrayDeque(point.prefix)
        // History can add reasoning before saved text. Only trailing blocks can span the cut.
        val stored = answer.key != point.answer
        var reasoning = if (stored) point.reasoning.size - point.trailingReasoning else 0
        for (part in parts) when (part) {
            is Part.Tool -> if (part.run.id in point.tools) before += part else after += part
            is Part.Reasoning -> {
                val length = if (stored && prefix.isNotEmpty()) part.text.length
                    else point.reasoning.getOrNull(reasoning++) ?: 0
                if (length > 0) before += Part.Reasoning(part.text.take(length))
                if (length < part.text.length) after += Part.Reasoning(part.text.drop(length))
            }
            is Part.Text -> {
                // Final rendering may replace the draft, and stored history can omit interim text.
                val index = prefix.indexOfFirst { part.text.startsWith(it.text) }
                if (index < 0) after += part else {
                    repeat(index) { before += prefix.removeFirst() }
                    val shown = prefix.removeFirst()
                    before += shown
                    if (part.text.length > shown.text.length) after += part.copy(text = part.text.drop(shown.text.length))
                }
            }
        }
        before += prefix
        if (key == answer.key) add(at, answer.copy(parts = after, time = user.time ?: answer.time))
        else if (after.isNotEmpty()) add(at, ChatItem.Assistant(key, after, false, time = user.time))
        add(at, user)
        parts = before
        key = "before:${user.key}"
    }
    if (parts.isNotEmpty()) add(at, ChatItem.Assistant(key, parts, false, time = answer.time))
}

@Composable
fun ChatScreen(
    controller: ChatController,
    settings: Settings,
    serverName: String,
    connected: Boolean,
    onMenu: () -> Unit,
    onNewChat: () -> Unit,
    openFile: (String) -> Unit,
    loadFile: suspend (String) -> File?,
    loadModels: suspend () -> ModelChoices,
    openLocal: (LocalAttachment) -> Unit,
    /** The screen of [controller] came up in an app in front (true) or went away (false). */
    onShown: (ChatController, Boolean) -> Unit,
    /** The words, files and place of [controller], kept by the app while the chat is open. */
    draft: ChatDraft,
    shared: Shared? = null,
    onSharedTaken: () -> Unit = {},
    showReconnectWarning: Boolean = false,
    retryAccess: (() -> Unit)? = null,
    canUseServerNow: () -> Boolean = { connected },
    remoteFilesEnabled: Boolean = connected,
    refreshModels: suspend () -> ModelChoices = loadModels,
    withModelAccess: (() -> Unit) -> Boolean = { action -> canUseServerNow().also { if (it) action() } },
) {
    // Below STARTED — the app in the background — the screen takes no new state; it takes the
    // latest when it comes back, not every step in between.
    val state by androidx.compose.runtime.key(controller) { controller.state.collectAsStateWithLifecycle() }
    // The chat works on its transcript only while this screen is up in an app in front; a screen
    // over it or another chat disposes this one, and the chat stops as well.
    LifecycleStartEffect(controller) {
        onShown(controller, true)
        onStopOrDispose { onShown(controller, false) }
    }
    val colors = ChatTheme.colors
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var models by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<ChatItem.User?>(null) }
    var localError by remember { mutableStateOf<String?>(null) }

    // A chat opens to read it, as in ChatGPT: the keyboard waits for a tap on the field.
    val focus = LocalFocusManager.current
    LaunchedEffect(controller) { focus.clearFocus() }
    DisposableEffect(controller) {
        controller.commandUi = { action ->
            when (action) {
                "new" -> onNewChat()
                "models" -> models = true
            }
        }
        onDispose { controller.commandUi = null }
    }

    val tts = remember { mutableStateOf<TextToSpeech?>(null) }
    DisposableEffect(Unit) { onDispose { tts.value?.shutdown() } }

    // The list is laid out from the bottom: a chat opens at its end, and a growing answer or the
    // keyboard keeps the last message in view without scrolling by hand.
    // Only an unsaved chat has no stable message address yet.
    val listState = remember(controller) {
        if (state.storedId == null) LazyListState(draft.scrollIndex, draft.scrollOffset) else LazyListState()
    }
    DisposableEffect(controller) {
        onDispose {
            controller.capturePosition?.invoke()
            controller.capturePosition = null
            draft.scrollIndex = listState.firstVisibleItemIndex
            draft.scrollOffset = listState.firstVisibleItemScrollOffset
        }
    }
    val atBottom by remember(controller) { derivedStateOf { !listState.canScrollBackward } }
    // The rows are reversed with their day separators, so a separator stays above the messages of its day.
    val displayedItems = remember(state.items, state.storedHistory, state.observations, state.pending, state.hasEarlier) {
        displayedItems(state)
    }
    val reversed = remember(displayedItems, state.questions, state.subagents) {
        transcriptRows(displayedItems, questions = state.questions, subagents = state.subagents).asReversed()
    }
    // Only the last message of the chat can be answered again, and only the last of the user edited.
    val lastAnswer = (state.items.lastOrNull() as? ChatItem.Assistant)?.key
    val lastUser = state.items.lastOrNull { it is ChatItem.User }?.key
    // A new message or question joins the reader who is at the end; one who scrolled up stays put, and
    // a screen that comes back to the messages it showed keeps its place. The place is read while the
    // new rows are still only in composition: the list lays them out by keeping the row the reader saw
    // at the edge, so a position read after that layout is the kept row, not where the reader was.
    val atEnd: Boolean by remember(controller) { derivedStateOf { listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0 } }
    val wasAtEnd = atEnd

    val threshold = with(LocalDensity.current) { 96.dp.toPx() }
    val pull = remember(controller) {
        PullForNewChat(
            threshold,
            onTrigger = onNewChat,
            onArmed = { if (settings.haptics) haptics.performHapticFeedback(HapticFeedbackType.LongPress) },
        )
    }
    pull.enabled = settings.pullForNewChat && state.items.isNotEmpty()

    fun onServer(action: () -> Unit) { if (canUseServerNow()) action() }

    fun send(text: String = draft.text.trim()) {
        if (!canUseServerNow() || text.isEmpty() && draft.attachments.isEmpty()) return
        if (settings.haptics) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        if (!controller.send(text, draft.attachments, fromComposer = true)) return
        draft.text = ""
        draft.attachments = emptyList()
        draft.fromShare = false
    }

    // A share fills the field of the empty new chat and offers quick actions until a message goes.
    val shareSkipped = stringResource(R.string.share_skipped)
    LaunchedEffect(controller, shared) {
        val current = controller.state.value
        if (shared == null || current.storedId != null || current.items.isNotEmpty()) return@LaunchedEffect
        draft.text = listOf(draft.text.trim(), shared.text).filter { it.isNotEmpty() }.joinToString("\n")
        val combined = draft.attachments + shared.attachments
        if (combined.fitsDraft()) draft.attachments = combined
        else localError = shareSkipped
        draft.fromShare = true
        onSharedTaken()
    }
    val quickActions = draft.fromShare && state.items.isEmpty() && (draft.text.isNotBlank() || draft.attachments.isNotEmpty())

    // The server gives the phone no link back from the browser; coming back to the app is the sign.
    LifecycleResumeEffect(controller, connected) {
        onServer { controller.browserReturned() }
        onPauseOrDispose {}
    }
    fun openUrl(url: String) = CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(context, Uri.parse(url))
    val connectionActions = ConnectionActions(
        answer = { opId, answers -> onServer { controller.answerConnection(opId, answers) } },
        proceed = { opId -> onServer { controller.continueConnection(opId) } },
        retry = { opId, name -> onServer { controller.retryConnection(opId, name) } },
        reinstall = { opId, name -> onServer { controller.reinstallPlugin(opId, name) } },
        openLink = { opId, name, url ->
            onServer { controller.linkOpened(opId, name); openUrl(url) }
        },
        directory = {
            if (!canUseServerNow()) throw CancellationException()
            controller.connectorDirectory()
        },
        connectApp = { app -> if (canUseServerNow()) controller.connectApp(app) else null },
        openUrl = ::openUrl,
        connected = connected,
        canUseServerNow = canUseServerNow,
    )
    // A card stands under the answer whose tool opened it; one whose answer is not in the chat stands at the end.
    val cardsOf = remember(displayedItems, state.connections) {
        val owners = displayedItems.filterIsInstance<ChatItem.Assistant>().flatMap { item ->
            item.parts.filterIsInstance<Part.Tool>().map { it.run.id to item.key }
        }.toMap()
        state.connections.groupBy { owners[it.toolCallId] }
    }

    // A question that waits off the screen is announced over the chat rather than scrolled to: the
    // reader of older messages stays where they are until they ask for it. A sliver at the edge does
    // not count as seen.
    val waitingKeys = remember(state.questions) { state.questions.filter { it.state == QuestionState.PENDING }.map { "question:${it.id}" }.toSet() }
    val seenPart = with(LocalDensity.current) { 48.dp.toPx() }
    val questionKeys = state.questions.mapTo(HashSet()) { "question:${it.id}" }
    val questionInView by remember(questionKeys) { derivedStateOf {
        val layout = listState.layoutInfo
        layout.visibleItemsInfo.any { item -> item.key in questionKeys && minOf(item.offset + item.size, layout.viewportEndOffset) > maxOf(item.offset, layout.viewportStartOffset) }
    } }
    val questionAway by remember(waitingKeys) {
        derivedStateOf {
            val layout = listState.layoutInfo
            waitingKeys.isNotEmpty() && layout.visibleItemsInfo.none { item ->
                val shown = minOf(item.offset + item.size, layout.viewportEndOffset) - maxOf(item.offset, layout.viewportStartOffset)
                item.key in waitingKeys && shown >= minOf(item.size.toFloat(), seenPart)
            }
        }
    }
    // The rows before the transcript in the list: the waiting reply and the cards no answer holds.
    val leading = (if (state.awaitingAnswer) 1 else 0) + cardsOf[null].orEmpty().size +
        (if (state.observationStorageError) 1 else 0)
    val shownRows = reversed.size + leading
    val chatId = state.storedId
    // The visible row may have no server ID, or share one with another copy.
    var screenPosition by remember(controller, chatId) { mutableStateOf<Pair<String, Int>?>(null) }
    // Even a partially failed backfill can restore a hidden anchor without changing visible rows.
    LaunchedEffect(controller, chatId, state.readingReady, state.hasEarlier, state.earlierError, reversed, leading) {
        controller.capturePosition = null
        if (reversed.isEmpty() || !state.readingReady) return@LaunchedEffect
        val seen = draft.shownItems
        draft.shownItems = shownRows
        val saved = controller.readingTarget()
        val last = displayedItems.lastOrNull()
        val localPrompt = (last as? ChatItem.User)?.takeIf { it.rowId == null }?.key
        val sent = localPrompt != null && localPrompt != draft.lastLocalPrompt && seen >= 0
        draft.lastLocalPrompt = localPrompt
        var pending = false
        if (!listState.isScrollInProgress) {
            val position = screenPosition?.let { (key, offset) ->
                val index = reversed.indexOfFirst { rowKey(it) == key }
                if (index >= 0) index to offset else null
            } ?: saved?.let { reversed.readingIndex(it) to it.offset }
            if (position != null && !sent) {
                val (index, offset) = position
                pending = index < 0
                if (!pending) {
                    val target = leading + index
                    val key = rowKey(reversed[index])
                    fun anchor() = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == target && it.key == key }
                    // The saved offset can scroll past a Markdown placeholder before its text is measured.
                    if (anchor() == null) listState.scrollToItem(target)
                    snapshotFlow { listState.isScrollInProgress || (anchor()?.size ?: 0) > offset }.first { it }
                    if (!listState.isScrollInProgress && anchor()?.offset != -offset) {
                        listState.scrollToItem(target, offset)
                        pending = anchor()?.offset != -offset
                    }
                }
            } else if (sent || wasAtEnd && seen != shownRows) listState.scrollToItem(0)
        }
        if (chatId == null) return@LaunchedEffect
        fun capture() {
            val layout = listState.layoutInfo
            if (pending || layout.visibleItemsInfo.isEmpty()) return
            if (!listState.canScrollBackward) {
                screenPosition = null
                controller.rememberPosition(chatId, null)
                return
            }
            for (row in layout.visibleItemsInfo) {
                if (row.index < listState.firstVisibleItemIndex) continue
                val entry = reversed.getOrNull(row.index - leading) ?: continue
                val listKey = rowKey(entry)
                if (listKey != row.key) continue
                if (row.index == listState.firstVisibleItemIndex) screenPosition = listKey to -row.offset
                val item = (entry as? TranscriptRow.Message)?.item ?: continue
                val key = when {
                    ReadingPosition.storedKey.matches(item.key) -> item.key
                    item is ChatItem.Assistant && item.key.startsWith("live") && !item.streaming -> {
                        val id = item.alternateRowIds.singleOrNull() ?: continue
                        "a$id"
                    }
                    else -> continue
                }
                controller.rememberPosition(chatId, ReadingPosition(key, -row.offset))
                return
            }
        }
        controller.capturePosition = ::capture
        // A partial page isn't a move to the end. Wait for backfill or a deliberate scroll.
        snapshotFlow { if (listState.isScrollInProgress) null else listState.layoutInfo }.collect { layout ->
            if (layout == null) pending = false else capture()
        }
    }
    val waitingAt = reversed.indexOfFirst { it is TranscriptRow.Ask && it.card.state == QuestionState.PENDING }.let { if (it < 0) -1 else leading + it }
    // A card settled by its own button gets shorter: its end, with how it ended, stays in view rather
    // than slipping under the edge of the list.
    fun keepEndInView(id: String) {
        val at = reversed.indexOfFirst { it is TranscriptRow.Ask && it.card.id == id }.takeIf { it >= 0 }?.let { leading + it } ?: return
        if (at == listState.firstVisibleItemIndex && listState.firstVisibleItemScrollOffset > 0) scope.launch { listState.scrollToItem(at) }
    }
    val questionActions = QuestionActions(
        answer = { id, answers ->
            onServer { controller.answerQuestion(id, answers); keepEndInView(id) }
        },
        cancel = { id ->
            onServer { controller.cancelQuestion(id); keepEndInView(id) }
        },
    )

    val localFiles = remember(state.observations) { state.observations.flatMap { it.files }.groupBy { it.userKey } }
    val actions = MessageActions(
        copy = { text -> scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Hermes", text))) } },
        share = { text -> context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null)) },
        speak = { text ->
            val engine = tts.value
            if (engine != null) {
                if (engine.isSpeaking) engine.stop() else engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "hermes")
            } else {
                tts.value = TextToSpeech(context) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        tts.value?.language = Locale.getDefault()
                        tts.value?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "hermes")
                    }
                }
            }
        },
        regenerate = if (connected) ({ onServer { controller.regenerate() } }) else null,
        edit = { onServer { editing = it } },
        openFile = openFile,
        loadFile = loadFile,
        openLocal = openLocal,
        remoteFilesEnabled = remoteFilesEnabled,
    )

    Column(Modifier.fillMaxSize().background(colors.background).statusBarsPadding().imePadding()) {
        ChatHeader(
            title = state.title.ifBlank { serverName },
            model = state.model,
            usage = state.usage,
            modelPending = state.modelPending,
            canRename = state.storedId != null,
            onMenu = onMenu,
            onNewChat = onNewChat,
            onModels = { onServer { models = true } },
            onRename = { onServer { renaming = true } },
            onRefreshHistory = { onServer { controller.refreshHistory() } },
            connected = connected,
        )
        if (showReconnectWarning) ReconnectBanner(onRetry = retryAccess)
        if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))

        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (reversed.isEmpty() && !state.awaitingAnswer && cardsOf[null].isNullOrEmpty() &&
                !state.observationStorageError && !state.loading && !state.hasEarlier) {
                // A suggestion would replace what was shared, so the quick actions stand in for them.
                // A page of hidden rows is not an empty chat while earlier messages are loading.
                EmptyChat(serverName, suggestions = !quickActions) { draft.text = it }
            } else {
                LazyColumn(
                    state = listState,
                    reverseLayout = true,
                    modifier = Modifier.fillMaxSize().nestedScroll(pull).offset { IntOffset(0, -pull.distance.roundToInt()) }.testTag("transcript"),
                    contentPadding = PaddingValues(vertical = 8.dp),
                ) {
                    if (state.observationStorageError) {
                        item(key = "observation-disclosure") { Column {
                            Text(stringResource(R.string.chat_local_unsaved), color = colors.danger, modifier = Modifier.padding(16.dp))
                        } }
                    }
                    // The turn runs without an open answer, e.g. while the socket connects or the agent starts.
                    if (state.awaitingAnswer) {
                        item(key = "pending") { PendingReply(if (state.connecting) stringResource(R.string.chat_connecting) else state.status) }
                    }
                    cardsOf[null]?.asReversed()?.forEach { connection ->
                        item(key = "connection:${connection.opId}") {
                            Column(Modifier.padding(horizontal = 16.dp)) { ConnectionCard(connection, connectionActions) }
                        }
                    }
                    items(reversed, key = { row -> rowKey(row) }) { row ->
                        when (row) {
                            is TranscriptRow.Day -> DaySeparator(row.date)
                            is TranscriptRow.Ask -> Column(Modifier.padding(horizontal = 16.dp)) {
                                AgentQuestion(row.card, controller.answersOf(row.card), connected, questionActions)
                            }
                            is TranscriptRow.Subagent -> SubagentCardView(row.card)
                            is TranscriptRow.Message -> Column {
                                when (val item = row.item) {
                                is ChatItem.User -> UserBubble(item, last = connected && item.key == lastUser, actions = actions, files = localFiles[item.key].orEmpty())
                                is ChatItem.CronReport -> CronReportMessage(item)
                                is ChatItem.Command -> CommandCard(item)
                                is ChatItem.Assistant -> AssistantMessage(
                                    item, last = item.key == lastAnswer, showReasoning = settings.showReasoning, status = state.status, actions = actions,
                                    connections = cardsOf[item.key].orEmpty(), connectionActions = connectionActions,
                                )
                                }
                            }
                        }
                    }
                    if (state.earlierLoading || state.earlierError != null) {
                        item(key = "earlier-messages") {
                            val failed = state.earlierError != null
                            Column(Modifier.fillMaxWidth().padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(stringResource(if (failed) R.string.chat_earlier_failed else R.string.chat_loading_earlier))
                                if (failed) TextButton(onClick = { onServer { controller.reload() } }, enabled = connected) { Text(stringResource(R.string.chat_earlier_retry)) }
                            }
                        }
                    }
                }
            }
            // The pull hint grows from under the last message.
            if (pull.distance > 0f) {
                Column(
                    Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp).alpha(pull.progress.coerceAtMost(1f)),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        Modifier.size(40.dp).clip(CircleShape).background(if (pull.progress >= 1f) colors.contrast else colors.userBubble),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            if (pull.progress >= 1f) Icons.Outlined.EditNote else Icons.Outlined.KeyboardArrowUp, null,
                            tint = if (pull.progress >= 1f) colors.onContrast else colors.text,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(stringResource(if (pull.progress >= 1f) R.string.chat_release_for_new else R.string.chat_pull_for_new), color = colors.secondaryText, fontSize = 13.sp)
                }
            }
            if (questionAway && waitingAt >= 0 && pull.distance == 0f) {
                // Lower rows are nearer the end of the chat: the arrow points to where the question is.
                val below = waitingAt < listState.firstVisibleItemIndex
                Row(
                    Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp, start = 16.dp, end = 16.dp).clip(RoundedCornerShape(20.dp)).background(colors.contrast)
                        .clickable(onClickLabel = stringResource(R.string.chat_question_show)) { scope.launch { listState.animateScrollToItem(waitingAt) } }
                        .semantics { liveRegion = LiveRegionMode.Polite }
                        .padding(horizontal = 14.dp, vertical = 8.dp).testTag("question-waiting"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(if (below) Icons.Outlined.ArrowDownward else Icons.Outlined.ArrowUpward, null, tint = colors.onContrast, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.chat_question_waiting), color = colors.onContrast, fontSize = 14.sp)
                }
            }
            // The arrow to the end would cover the buttons of a question on the screen; one off the screen has its own button.
            androidx.compose.animation.AnimatedVisibility(
                visible = !atBottom && waitingKeys.isEmpty() && !questionInView && state.items.isNotEmpty() && pull.distance == 0f,
                enter = fadeIn(), exit = fadeOut(),
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
            ) {
                Box(
                    Modifier.size(36.dp).clip(CircleShape).background(colors.background).border(1.dp, colors.composerBorder, CircleShape)
                        .clickable { scope.launch { listState.animateScrollToItem(0) } },
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Outlined.ArrowDownward, stringResource(R.string.chat_scroll_down), tint = colors.text, modifier = Modifier.size(20.dp)) }
            }
        }

        (state.error ?: localError)?.let { error ->
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp).clip(RoundedCornerShape(12.dp)).background(colors.danger.copy(alpha = 0.12f))
                    .clickable { controller.dismissError(); localError = null }.padding(10.dp),
            ) { Text(error, color = colors.text, fontSize = 13.sp, maxLines = 3, overflow = TextOverflow.Ellipsis) }
        }
        Column(Modifier.navigationBarsPadding()) {
            if (quickActions) {
                val resources = LocalResources.current
                QuickActions(onAction = { send(quickMessage(resources.getString(it.prompt), draft.text)) }, modifier = Modifier.padding(top = 8.dp), enabled = connected)
            }
            Composer(
                text = draft.text,
                onText = { draft.text = it },
                attachments = draft.attachments,
                onAttachments = { draft.attachments = it },
                enterSends = settings.enterSends,
                onSend = ::send,
                onError = { localError = it },
                onOpen = openLocal,
                sendEnabled = connected,
            )
        }
    }

    state.prompt?.let { prompt ->
        PromptSheet(
            prompt,
            onApproval = { approval, choice -> onServer { controller.answerApproval(approval, choice) } },
            onSecret = { secret, value -> onServer { controller.answerSecret(secret, value) } },
            onCancel = { rendered -> onServer { controller.cancelPrompt(rendered) } },
            connected = connected,
        )
    }
    if (models) {
        ModelSheet(
            state.model,
            load = loadModels,
            onPick = { provider, model -> onServer { models = false; controller.chooseModel(provider, model) } },
            onDismiss = { models = false }, connected = connected,
            currentProvider = state.provider,
            refresh = refreshModels,
            withModelAccess = withModelAccess,
        )
    }
    state.modelConfirm?.let { (provider, model, message) ->
        AlertDialog(
            onDismissRequest = controller::dismissModelConfirm,
            title = { Text(stringResource(R.string.chat_switch_title, model)) },
            text = { Text(message) },
            confirmButton = { TextButton(enabled = connected, onClick = { onServer { controller.chooseModel(provider, model, confirmed = true) } }) { Text(stringResource(R.string.chat_switch)) } },
            dismissButton = { TextButton(onClick = controller::dismissModelConfirm) { Text(stringResource(R.string.common_cancel)) } },
        )
    }
    if (renaming) RenameDialog(state.title, onDismiss = { renaming = false }, enabled = connected) { title -> onServer { controller.rename(title); renaming = false } }
    editing?.let { item ->
        var text by remember(item) { mutableStateOf(item.text) }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(stringResource(R.string.chat_edit_title)) },
            text = { androidx.compose.material3.OutlinedTextField(text, { text = it }, modifier = Modifier.fillMaxWidth()) },
            confirmButton = { TextButton(enabled = connected && text.isNotBlank(), onClick = { onServer { editing = null; controller.editLast(text.trim()) } }) { Text(stringResource(R.string.common_send)) } },
            dismissButton = { TextButton(onClick = { editing = null }) { Text(stringResource(R.string.common_cancel)) } },
        )
    }
}

@Composable
internal fun ReconnectBanner(onRetry: (() -> Unit)?) {
    val colors = ChatTheme.colors
    Row(
        Modifier.fillMaxWidth().background(colors.warning).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.chat_reconnecting),
            color = colors.onWarning, fontSize = 13.sp, textAlign = TextAlign.Center,
            modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }.padding(vertical = 4.dp),
        )
        if (onRetry != null) TextButton(onClick = onRetry) {
            Text(stringResource(R.string.setup_retry), color = colors.onWarning)
        }
    }
}

/**
 * One bar: the menu and the new-chat button flank a central column where the plain title sits over
 * its own model target. The title names the chat and does nothing else; the model target opens the
 * picker alone, and rename is a labelled item of the chat menu, so no target hides another action.
 *
 * The totals stay in the centre while they fit it beside or under the model. When the measured
 * width says they do not, they take a plain full-width line under the bar: information, not a
 * second row of controls. The model target keeps at least 48 dp, or the platform grows it and it
 * takes taps from the plain title above.
 */
@Composable
internal fun ChatHeader(
    title: String,
    model: String?,
    usage: SessionUsage?,
    modelPending: Boolean,
    canRename: Boolean,
    onMenu: () -> Unit,
    onNewChat: () -> Unit,
    onModels: () -> Unit,
    onRename: () -> Unit,
    onRefreshHistory: (() -> Unit)? = null,
    connected: Boolean = true,
) {
    val colors = ChatTheme.colors
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val style = TextStyle(color = colors.faintText, fontSize = 12.sp)
    val usageLine = usage?.let { usageText(it) }
    val modelLabel = stringResource(R.string.chat_choose_model)
    var chatMenu by remember { mutableStateOf(false) }
    // The target is full width inside the centre, so the width it was given is the room the
    // subtitle has, less its own horizontal padding and the chevron. The first frame has no width
    // yet; it keeps the totals inside, and the measured frame moves them out only if they overflow.
    var centerPx by remember { mutableIntStateOf(0) }
    val roomPx = (centerPx - with(density) { 34.dp.toPx() }).coerceAtLeast(0f)
    val usageBelow = centerPx > 0 && usageLine != null &&
        measurer.measure(usageLine, style, maxLines = 1).size.width > roomPx
    val room = with(density) { roomPx.toDp() }
    Column(Modifier.fillMaxWidth().testTag("header")) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onMenu, modifier = Modifier.testTag("chat-menu")) {
                Icon(Icons.AutoMirrored.Outlined.Sort, stringResource(R.string.chat_chats), tint = colors.text)
            }
            Box(Modifier.weight(1f).onSizeChanged { centerPx = it.width }) {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        title,
                        color = colors.text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().testTag("chat-title"),
                    )
                    Row(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(enabled = connected, role = Role.Button, onClickLabel = modelLabel, onClick = onModels)
                            .semantics(mergeDescendants = true) { contentDescription = modelLabel }
                            .padding(horizontal = 8.dp)
                            .heightIn(min = 48.dp)
                            .testTag("model-picker"),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ChatSubtitle(
                            model,
                            if (usageBelow) null else usage,
                            pending = modelPending,
                            modifier = Modifier.widthIn(max = room),
                        )
                        Icon(Icons.Outlined.ExpandMore, null, tint = colors.faintText, modifier = Modifier.size(18.dp))
                    }
                }
            }
            if (canRename) {
                Box {
                    IconButton(onClick = { chatMenu = true }, modifier = Modifier.testTag("chat-actions")) {
                        Icon(Icons.Outlined.MoreVert, stringResource(R.string.chat_actions), tint = colors.text)
                    }
                    DropdownMenu(expanded = chatMenu, onDismissRequest = { chatMenu = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.chat_rename)) },
                            leadingIcon = { Icon(Icons.Outlined.DriveFileRenameOutline, null) },
                            enabled = connected,
                            onClick = { chatMenu = false; onRename() },
                            modifier = Modifier.testTag("chat-rename").semantics { role = Role.Button },
                        )
                        if (onRefreshHistory != null) DropdownMenuItem(
                            text = { Text(stringResource(R.string.chat_local_refresh)) },
                            enabled = connected,
                            onClick = { chatMenu = false; onRefreshHistory() },
                        )
                    }
                }
            }
            IconButton(onClick = onNewChat, modifier = Modifier.testTag("chat-new")) {
                Icon(Icons.Outlined.EditNote, stringResource(R.string.common_new_chat), tint = colors.text)
            }
        }
        if (usageBelow) {
            Text(
                usageLine.orEmpty(),
                style = style,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).testTag("header-usage"),
            )
        }
    }
}

@Composable
private fun EmptyChat(serverName: String, suggestions: Boolean, onSuggestion: (String) -> Unit) {
    val colors = ChatTheme.colors
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(stringResource(R.string.chat_empty_title), color = colors.text, fontSize = 26.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(4.dp))
        Text(serverName, color = colors.faintText, fontSize = 14.sp)
        if (!suggestions) return@Column
        Spacer(Modifier.height(28.dp))
        SUGGESTIONS.forEach { id ->
            val suggestion = stringResource(id)
            Text(
                suggestion,
                color = colors.secondaryText, fontSize = 15.sp,
                modifier = Modifier.padding(vertical = 4.dp).clip(RoundedCornerShape(16.dp)).border(1.dp, colors.composerBorder, RoundedCornerShape(16.dp))
                    .clickable { onSuggestion(suggestion) }.padding(horizontal = 14.dp, vertical = 10.dp).width(280.dp),
            )
        }
    }
}

internal fun List<TranscriptRow>.readingIndex(saved: ReadingPosition): Int {
    val exact = indexOfFirst { (it as? TranscriptRow.Message)?.item?.key == saved.key }
    if (exact >= 0 || !saved.key.startsWith('a')) return exact
    val id = saved.key.drop(1).toLong()
    // In the reversed list a retained live copy precedes the folded server answer.
    return indexOfLast { row ->
        val item = (row as? TranscriptRow.Message)?.item
        item is ChatItem.Assistant && id in item.alternateRowIds
    }
}

private fun rowKey(row: TranscriptRow): String = when (row) {
    is TranscriptRow.Day -> "day:${row.date}"
    is TranscriptRow.Message -> row.item.key
    is TranscriptRow.Ask -> "question:${row.card.id}"
    is TranscriptRow.Subagent -> "subagent:${row.card.id}"
}
