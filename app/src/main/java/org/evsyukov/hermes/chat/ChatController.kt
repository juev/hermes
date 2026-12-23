package org.evsyukov.hermes.chat

import android.util.Log
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import org.evsyukov.hermes.AppStrings
import org.evsyukov.hermes.R
import org.evsyukov.hermes.TIMING_TAG
import org.evsyukov.hermes.background.TurnHold
import org.evsyukov.hermes.data.cache.ReadingPosition
import org.evsyukov.hermes.data.remote.GatewayEvent
import org.evsyukov.hermes.data.remote.GatewayChannel
import org.evsyukov.hermes.data.remote.HistoryPage
import org.evsyukov.hermes.data.remote.ChatSummary
import org.evsyukov.hermes.data.remote.RpcException
import org.evsyukov.hermes.data.remote.ServerRequest
import org.evsyukov.hermes.data.remote.SessionUsage
import org.evsyukov.hermes.data.remote.SocketState
import org.evsyukov.hermes.data.remote.bool
import org.evsyukov.hermes.data.remote.long
import org.evsyukov.hermes.data.remote.readAnswer
import org.evsyukov.hermes.data.remote.string
import org.evsyukov.hermes.data.server.ServerSession
import org.evsyukov.hermes.data.server.WorkOwner
import java.io.IOException
import java.net.UnknownHostException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** A file picked on the phone and not sent yet. */
class LocalAttachment(val name: String, val mime: String?, val bytes: ByteArray) {
    val image: Boolean get() = mime?.startsWith("image/") == true
}

/**
 * A request of the agent that waits for the user in a sheet: approve a command or give a secret. Its
 * questions are cards of the chat instead, [QuestionCard].
 */
sealed interface Prompt {
    val request: ServerRequest

    data class Approval(
        override val request: ServerRequest,
        val kind: ApprovalKind,
        val command: String,
        val description: String,
        val choices: List<String>,
        /** Set for a canonical `approval.request` event, whose answer is `approval.respond`. */
        val canonical: CanonicalApproval? = null,
    ) : Prompt
    data class Secret(override val request: ServerRequest, val title: String, val sudo: Boolean) : Prompt
}

data class ChatState(
    val storedId: String? = null,
    val title: String = "",
    val items: List<ChatItem> = emptyList(),
    /** Fetched canonical lane, before any optimistic working-transcript merge. */
    val storedHistory: List<ChatItem>? = null,
    val observations: List<LocalObservation> = emptyList(),
    val pending: List<ChatItem.User> = emptyList(),
    val currentObservationId: String? = null,
    val observationStorageError: Boolean = false,
    /** Successful explicit history reads, including when a newer live turn prevented replacement. */
    val historyRefresh: Long = 0,
    /** A successful retry must wake the screen even when the same history was returned. */
    val readingReady: Boolean = false,
    /** The server may hold rows older than the ones shown; the screen offers them, at the top. */
    val hasEarlier: Boolean = false,
    /** An earlier page is on its way; a second ask waits for it instead of starting another. */
    val earlierLoading: Boolean = false,
    /** The last earlier page could not be read; what the chat shows is unchanged and can be retried. */
    val earlierError: String? = null,
    val loading: Boolean = false,
    val running: Boolean = false,
    val prompt: Prompt? = null,
    val error: String? = null,
    val model: String? = null,
    /** The exact provider of [model] when the live payload carries it; null for older payloads. */
    val provider: String? = null,
    /**
     * The model was picked while a turn ran and the server applies it at the next turn; the turn
     * under way still runs on the previous one.
     */
    val modelPending: Boolean = false,
    val status: String? = null,
    /** A message waits for the socket to connect. */
    val connecting: Boolean = false,
    /** An expensive model waits for a yes: provider, model and the server's warning. */
    val modelConfirm: Triple<String, String, String>? = null,
    /** Tokens and cost of the chat so far, as of its last finished turn. */
    val usage: SessionUsage? = null,
    /** Connection operations seen in this chat, oldest first; a settled one stays as its outcome. */
    val connections: List<ConnectionOp> = emptyList(),
    /** The questions the agent asked in this chat, oldest first; an answered or closed one stays as its outcome. */
    val questions: List<QuestionCard> = emptyList(),
    /** Delegated children seen live in this chat, oldest first; their latest known state only. */
    val subagents: List<SubagentCard> = emptyList(),
    // A background read or join can recover without acknowledging an action failure.
    internal val historyError: String? = null,
    internal val resumeError: String? = null,
) {
    /** A turn runs, and no open answer shows it yet: the chat says it is waiting under the last message. */
    val awaitingAnswer: Boolean get() = running && (items.lastOrNull() as? ChatItem.Assistant)?.streaming != true
}

/**
 * One open chat. A new chat creates its server session while it is still empty, so the agent is built
 * before the first message; the server keeps no chat for it until that message, and leaving the empty
 * chat closes the session. An existing chat shows its stored history at once and joins the live
 * session in the background, so a turn that runs elsewhere keeps streaming here.
 *
 * A chat that is not on the screen of the app in front keeps working on its state, the screen's copy
 * of it stays as it was: the words and reasoning that stream meanwhile are only appended to a buffer
 * per piece of the answer, and go into the transcript at once when a tool, a message boundary or the
 * screen needs it. Shown again, the chat publishes what it has, once, and asks the server nothing.
 */
class ChatController(
    private val session: ServerSession,
    private val socket: GatewayChannel,
    private val scope: CoroutineScope,
    private val strings: AppStrings,
    storedId: String?,
    private val onSessionCreated: (String) -> Unit = {},
    /** Tells the background watcher which live session belongs to which chat. */
    private val onLive: (liveId: String, storedId: String, title: String) -> Unit = { _, _, _ -> },
    /**
     * Called right before a turn starts, while the app is surely in front; the hold it returns learns
     * the session of the turn and is released when the submission fails.
     */
    private val onTurnStart: () -> TurnHold = { TurnHold.NONE },
    /**
     * The chat is on the screen up to [readAnswerAt], the exact write time of the newest stored answer
     * the page displays; null when the page shows no answer of its own. Tells the read mark, which
     * names only what was shown: an answer written after it stays unread, and activity that is not an
     * answer (reasoning, tools, the user's words) never raises it. [owner] is the profile and
     * authorization the load started in, so a callback that comes after a sign-out is not taken as
     * work of the newer authorization.
     */
    private val onRead: (storedId: String, readAnswerAt: Double, owner: WorkOwner) -> Unit = { _, _, _ -> },
    /** Whether the chat starts on the screen; the screen tells it afterwards with [setVisible]. */
    visible: Boolean = true,
    /** The questions of the chats of this connection, which outlive this chat being open. */
    private val questionMemory: QuestionMemory = QuestionMemory(),
    private val wanted: () -> Boolean = { true },
    initialOwner: WorkOwner = session.owner(),
) {
    /** Orders every change of the chat's state, its publication and the change of its visibility. */
    private val lock = Any()
    private var executionGeneration: Long? = null
    private var resumeCursor: Long? = null
    private var stopping = false

    /** The chat's own state, always current but for the words in [streamed]; guarded by [lock]. */
    private val _state = MutableStateFlow(
        ChatState(
            storedId = storedId,
            readingReady = storedId == null,
            // Kept from an earlier visit: shown at once, answered only once this chat's join confirms them.
            questions = questionMemory.cards(storedId.orEmpty()).map { it.copy(confirmed = false) },
        ),
    )

    /** Per-operation carrier. A root without a ready transport binds once, never to its replacement. */
    private class Work(val owner: WorkOwner, val chat: String?, transport: Long, val observationTicket: ObservationTicket? = null, val publicObservationProducer: Boolean = false, val historyItemsAtAction: List<ChatItem>? = null, val automaticLoad: Boolean = false, val historyRecovery: Boolean = false) {
        val transport = AtomicLong(transport)
    }
    private val workContext = ThreadLocal<Work?>()
    private fun captureWork(owner: WorkOwner = session.owner(), inheritedTicket: ObservationTicket? = null, publicObservationProducer: Boolean = false, showStoredHistory: Boolean = false, automaticLoad: Boolean = false): Work {
        val transport = socket.transport.value
        val real = socket as? org.evsyukov.hermes.data.remote.GatewaySocket
        val eligibleTransport = if (real != null && real.ownerOn(transport) != owner) 0L else transport
        return Work(owner, _state.value.storedId, eligibleTransport, inheritedTicket ?: session.observations.capture(owner.profileId, session.observationServer, _state.value.storedId.orEmpty()), publicObservationProducer, if (showStoredHistory) current.items else null, automaticLoad)
    }
    private val initialWork = captureWork(initialOwner, automaticLoad = true)

    @Volatile private var readingPlace = storedId?.let { session.ReadingPlace(initialOwner, it) }
    @Volatile internal var readingPosition: ReadingPosition? = null
        private set
    @Volatile private var retryPosition = false
    internal var capturePosition: (() -> Unit)? = null

    private suspend fun loadPosition() {
        val place = readingPlace ?: return
        if (_state.value.readingReady) return
        val saved = try { place.read() }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) {
            edit { it.copy(error = it.error ?: strings.get(R.string.chat_local_unsaved)) }
            return
        }
        if (place === readingPlace && place.current()) {
            readingPosition = saved
            edit(flush = false) { it.copy(readingReady = true) }
        }
    }

    internal fun readingTarget() = readingPosition?.onPage(synchronized(lock) { visiblePage })

    internal fun rememberPosition(id: String, position: ReadingPosition?) {
        val place = readingPlace ?: return
        if (closed || !_state.value.readingReady || place.id != id || !place.current()) return
        if (position == readingPosition && !retryPosition) return
        readingPosition = position
        retryPosition = false
        // Enter the history mutex in UI order, even if the next controller opens immediately.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try { place.save(position) }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                if (position == readingPosition) retryPosition = true
                publish(place.owner) { edit { it.copy(error = strings.get(R.string.chat_local_unsaved)) } }
            }
        }
    }

    internal val initialWorkOwner: WorkOwner get() = initialWork.owner


    /** The screen acts on the commands that are UI actions on this surface ("new", "models"). */
    var commandUi: ((String) -> Unit)? = null
    private val observationRecoveryTicket = checkNotNull(initialWork.observationTicket)
    @Volatile private var lastWork: Work? = null
    @Volatile private var draftWork: Work? = null
    private fun holds(owner: WorkOwner) = wanted() && session.holds(owner) && !session.revoked(owner)
    private fun <T> publish(owner: WorkOwner, block: () -> T): T? = session.publish(owner) {
        val origin = workContext.get()
        if (wanted() && !session.revoked(owner) && (origin == null || origin.owner != owner || publicationEligible(origin))) block() else null
    }
    /** Test-only capture boundary, outside publication/controller monitors; null in production. */
    @Volatile internal var afterPublicRootCaptured: ((String) -> Unit)? = null
    private fun withRoot(owner: WorkOwner? = null, publicAction: String? = null, block: (Work) -> Unit) {
        if (closed) return
        val origin = captureWork(owner ?: session.owner(), publicObservationProducer = publicAction != null)
        publicAction?.let { afterPublicRootCaptured?.invoke(it) }
        publish(origin.owner) {
            if (!observationProducerEligible(origin)) return@publish
            val prior = workContext.get()
            workContext.set(origin)
            try { block(origin) } finally { workContext.set(prior) }
        }
    }
    private fun launchOwned(origin: Work, allowClosed: Boolean = false, start: kotlinx.coroutines.CoroutineStart = kotlinx.coroutines.CoroutineStart.DEFAULT, block: suspend CoroutineScope.() -> Unit): Job =
        scope.launch(workContext.asContextElement(origin), start = start) {
            if (!holds(origin.owner) || (closed && !allowClosed)) throw CancellationException("Retired chat origin")
            block()
        }.also(::recordContinuation)
    private fun operation(): Work = checkNotNull(workContext.get()) { "Chat continuation requires its originating work" }
    // Group content and its immutable writer must share clear admission. In particular a
    // suspended pre-clear public root cannot edit a fresh group's working suffix, even when
    // begin() would reuse that group or rewrite would replace its writer. Current wire input
    // is observed independently; it is not permission for an older public producer's payload.
    private fun observationProducerEligible(origin: Work): Boolean {
        if (!origin.publicObservationProducer) return true
        val target = _state.value.storedId.orEmpty()
        val ticket = checkNotNull(origin.observationTicket)
        if (session.observations.valid(ticket, target)) return true
        return observationWrites.values.none { writer -> writer.owner == origin.owner && session.observations.valid(writer.ticket, target) }
    }
    private fun publicationEligible(origin: Work): Boolean {
        val bound = origin.transport.get()
        val current = socket.transport.value
        return holds(origin.owner) && observationProducerEligible(origin) && (bound == 0L || current == 0L || bound == current)
    }
    private suspend fun awaitSocket(origin: Work = operation()) {
        if (!holds(origin.owner)) throw IOException("Retired chat origin")
        if (origin.transport.get() == 0L) {
            if (socket is org.evsyukov.hermes.data.remote.GatewaySocket) socket.awaitReady(origin.owner) else socket.awaitReady()
            if (!holds(origin.owner)) throw IOException("Retired chat origin")
            origin.transport.compareAndSet(0L, socket.transport.value)
        }
        if (origin.transport.get() == 0L || origin.transport.get() != socket.transport.value || socket.state.value != SocketState.READY) throw IOException("Retired chat transport")
    }
    private suspend fun rpc(method: String, params: JsonObject = JsonObject(emptyMap()), timeoutMillis: Long = 60_000): JsonElement {
        val origin = operation()
        if (!observationProducerEligible(origin)) throw CancellationException("Retired observation producer")
        awaitSocket(origin)
        val result = socket.callOn(origin.owner, origin.transport.get(), method, params, timeoutMillis)
        if (!publicationEligible(origin)) throw IOException("Retired chat operation")
        return result
    }
    private fun apiForWork() = session.chatFor(operation().owner)
    private fun respond(origin: Work, id: String, result: JsonElement?, error: String? = null) {
        if (!holds(origin.owner)) return
        socket.respondOwned(origin.owner, origin.transport.get(), id, result, error)
    }


    /** What the screen sees: the state as of the last change made while the chat was shown. */
    private val published = MutableStateFlow(_state.value)
    val state: StateFlow<ChatState> = published.asStateFlow()
    internal val storedId: String? get() = _state.value.storedId

    /** The chat is on the screen of an app in front. */
    @Volatile
    private var visible = visible

    /**
     * The words and reasoning a hidden chat received since its transcript last changed, in the order
     * they came, one buffer per run of one kind: as many buffers as pieces of the answer, however many
     * deltas came. Guarded by [lock].
     */
    private val streamed = ArrayList<Pair<String, StringBuilder>>()

    /** When the first of [streamed] came: an answer they open takes that time. */
    private var streamedAt = 0.0

    /** What the chat read while hidden, and the work that read it, to tell the mark once it is shown. */
    private var pendingRead: Pair<Double, WorkOwner>? = null

    /** The state without what [streamed] holds, for tests that check no delta rebuilt it. */
    @VisibleForTesting
    internal val working: ChatState get() = _state.value

    /** The connection the chat's current join came over, for tests; 0 while it has no join it can trust. */
    @VisibleForTesting
    internal val joinedTransport: Long get() = joinedOn

    /** The state with what [streamed] holds, for code that reads the transcript. */
    private val current: ChatState get() = synchronized(lock) {
        flushStreamed()
        _state.value
    }

    /**
     * Changes the chat's state and, while it is shown, what the screen sees. [flush] first puts the
     * buffered words into the transcript; a change that leaves the transcript alone does not need it.
     */
    private fun edit(flush: Boolean = true, change: (ChatState) -> ChatState) {
        val origin = workContext.get()
        if (origin == null) editNow(flush, change) else publish(origin.owner) {
            if (publicationEligible(origin)) editNow(flush, change)
        }
    }

    private fun editNow(flush: Boolean = true, change: (ChatState) -> ChatState) = synchronized(lock) {
        if (flush) flushStreamed()
        val asked = _state.value.questions
        val previousId = _state.value.storedId
        _state.value = change(_state.value)
        val assignedId = _state.value.storedId
        if (previousId != assignedId && assignedId != null) workContext.get()?.let { origin ->
            // Bind the retained draft copy to the actual created session in the same synchronous
            // publication, before attachment/network suspension exposes that ID to deletion.
            observationBook.assignStoredSession(assignedId, origin.owner.generation)
            stageObservations()
            persistObservations()
        }
        // The questions outlive the chat being open: opened again, it finds them as they are now.
        if (_state.value.questions !== asked) questionMemory.keep(_state.value.storedId.orEmpty(), _state.value.questions)
        if (visible) published.value = visibleState()
    }

    private fun visibleState(): ChatState {
        val state = _state.value
        val background = state.historyError ?: state.resumeError ?: return state
        return if (state.error == null) state.copy(error = background) else state
    }

    /** Puts the buffered words into the transcript in one pass, as their deltas one by one would have. */
    private fun flushStreamed() {
        if (streamed.isEmpty()) return
        val at = streamedAt
        var items = _state.value.items
        for ((type, text) in streamed) {
            items = reduce(items, GatewayEvent(type, liveId, null, buildJsonObject { put("text", text.toString()) }), keyOf = { "live$localNamespace:${keys.incrementAndGet()}" }, now = { at })
        }
        streamed.clear()
        _state.value = _state.value.copy(items = items)
    }

    /**
     * The screen of this chat came up in an app in front, or went away. Hidden, the chat publishes
     * nothing and tells the read mark nothing; shown again, it publishes its state once, and what it
     * read meanwhile is marked read.
     */
    fun setVisible(shown: Boolean) {
        if (!shown) { synchronized(lock) { visible = false }; return }
        val owner = lastLoadOwner ?: liveOwner ?: initialWork.owner
        val read = publish(owner) {
            synchronized(lock) {
                if (visible) return@synchronized null
                visible = true
                flushStreamed()
                published.value = visibleState()
                pendingRead.also { pendingRead = null }
            }
        }
        if (!holds(owner)) synchronized(lock) { visible = true }
        val id = _state.value.storedId
        if (read != null && id != null) publish(read.second) { onRead(id, read.first, read.second) }
    }

    /** Tells the read mark, or keeps it for when the chat is on the screen: a hidden chat is not read. */
    private fun tellRead(id: String, readAnswerAt: Double, owner: WorkOwner) {
        publish(owner) {
            val now = synchronized(lock) {
                if (visible) true else {
                    val pending = pendingRead?.takeIf { holds(it.second) }
                    if (pending == null || pending.second != owner || readAnswerAt > pending.first) pendingRead = readAnswerAt to owner
                    false
                }
            }
            if (now) onRead(id, readAnswerAt, owner)
        }
    }

    @Volatile private var lastLoadOwner: WorkOwner? = null
    @Volatile private var liveOwner: WorkOwner? = null

    @Volatile
    private var liveId: String? = null

    /** The model picked before the first message; the session is created with it. */
    private var draftModel: Pair<String, String>? = null

    /** One join at a time, so a message sent while the draft is being created does not create a second session. */
    private val joining = Mutex()

    /**
     * The connection the live session was joined on; 0 until the first join. A later connection
     * means the card or the turn may have moved while the socket was down, so the session is joined
     * again. A count, not the last `ready`: a chat made while a reconnect is under way gets one
     * replayed ready and would take it for the connection it started on.
     */
    private val joinedGeneration = AtomicInteger(0)

    /** A connection came while a load ran: it is joined once that load is over. */
    private val rejoinPending = java.util.concurrent.atomic.AtomicReference<Work?>(null)
    @Volatile
    internal var beforeReconnectEnqueue: (suspend () -> Unit)? = null
    @Volatile internal var afterReconnectEnqueue: (() -> Unit)? = null
    @Volatile
    internal var beforeCloseWarm: (suspend () -> Unit)? = null
    internal val pendingRejoin: Boolean get() = rejoinPending.get() != null
    internal val completedLoadCycles = java.util.concurrent.atomic.AtomicLong()

    /** Loads asked for while one runs; the newest request wins. */
    private val reloadRequests = Channel<Work>(Channel.CONFLATED)
    /** Actual admitted queue entries; observation only, never a load/rejoin decision. */
    internal val acceptedReloadRequests = AtomicLong()
    private class HistoryRetry(val origin: Work, val historyScope: String, val pause: Long)
    private var historyRetry: HistoryRetry? = null // Only the load consumer changes this.

    /** The answer of `session.create` for a new chat that has not been sent; guarded by [joining]. */
    private var draft: JsonObject? = null

    /** The connection [draft] was created over, by [GatewayChannel.transport]; 0 when that is not known. */
    private var draftOn = 0L

    @Volatile
    private var closed = false
    private val keys = AtomicLong()
    private val localNamespace = java.util.UUID.randomUUID().toString()
    private val observationBook = ObservationBook()
    private var observedHistory: HistoryPage? = null

    /**
     * The newest page the chat shows, the one an earlier page is asked from. Guarded by [lock]; null
     * until a stored history was read. An earlier page grows it upwards, so the next one continues
     * from there instead of from rows the reader may have scrolled past.
     */
    private var visiblePage: HistoryPage? = null

    private fun clearRevokedHistory(owner: WorkOwner = session.owner()) = session.publish(owner) {
        if (session.revoked(owner)) synchronized(lock) {
            invalidateEarlier()
            observedHistory = null
            visiblePage = null
            historyShown = false
            streamed.clear()
            pendingRead = null
            runningSubagents.clear()
            earlySubagents = null
            liveId = null
            invalidateJoin()
            editNow(false) { ChatState(storedId = it.storedId) }
            // A hidden screen normally keeps its last published state until it becomes visible.
            published.value = _state.value
        }
    }

    /**
     * Numbers each read of an earlier page, and each load that replaces the page it was asked from:
     * an answer that belongs to an older number, owner or page is dropped, so a slow page cannot
     * land in a transcript another load has since replaced.
     */
    private val earlierEpoch = AtomicLong()
    private var earlierFill: Job? = null

    private fun invalidateEarlier() = synchronized(lock) {
        earlierEpoch.incrementAndGet()
        earlierFill?.cancel()
        earlierFill = null
    }

    private var liveRemoteProfile: String? = null
    private data class ObservationWrite(val owner: WorkOwner, val ticket: ObservationTicket)
    /** Bumped by every event that changes the transcript; read from the load to tell what came after it. */
    @Volatile private var currentEventRevision = 0L
    @Volatile private var liveObservationTicket = observationRecoveryTicket
    private val observationWrites = java.util.concurrent.ConcurrentHashMap<String, ObservationWrite>()
    private val scheduledObservationRevision = java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile private var lastSubmission: Pair<WorkOwner, Job>? = null
    internal val submitCompletion: Job? get() = lastSubmission?.second
    internal lateinit var observationRecovery: Job
        private set
    private val jobs = mutableListOf<Job>()

    /** When the last message was sent, for the log of its first reply; 0 once the reply came. */
    @Volatile
    private var sentAt = 0L

    /** The stored history is in the phone's cache, so closing the chat has nothing to warm. */
    @Volatile
    private var warmed = false

    /** Guarded by lock: a real history has been installed, rather than only a local send. */
    private var historyShown = false

    /**
     * A turn was sent and has not started. The server may report the session idle meanwhile: a new
     * session announces its agent once built, and that can happen before the prompt reaches it.
     */
    @Volatile
    private var awaitingStart = false
        set(value) {
            val origin = workContext.get()
            if (origin == null) field = value else publish(origin.owner) { field = value }
        }

    /**
     * The messages the user has sent that have no outcome yet, each with the point at which it last
     * moved. A join answer is as old as the point at which it was asked: a send that entered, went to
     * the server or started after that point is newer than the answer, and an idle answer cannot say
     * it ended. A send still waiting for the server when the answer was asked is newer too. Intents
     * that ended are dropped, so an old failure cannot poison a fresh idle answer.
     */
    private val sends = SendActivityTracker()

    /**
     * A stop pressed before the join named the live session: the interrupt goes out over the first
     * join that does, and the flag is cleared then. Without it a stop pressed during the join was
     * lost, and the turn the user stopped ran to its end. Guarded by [lock].
     */
    private var stopPending = false

    /**
     * The answer [stop] closed when the user pressed it: the interrupted turn's own terminal frame
     * belongs to that answer, not to a new, empty one. Guarded by [lock].
     */
    private var stoppedAnswerKey: String? = null

    /**
     * The questions and withdrawals that came over the connection the socket is on while the chat has
     * no join over it yet — one on its way, or none begun — in the order they came. Guarded by [lock].
     * None is left out: a withdrawal or a question dropped here could be newer than the answer of the
     * join it waits for, which could then not tell it. A join over that connection takes those of its
     * session once it answers and the others go; a new connection or closing the chat empties it.
     */
    private val early = ArrayList<Heard>()

    // Only while a recovery resume is outstanding, before its live session id is known.
    private var earlyTurns: MutableList<GatewayEvent>? = null
    // START or queued cancellation can precede the receipt. A cancelled row has no assistant key.
    private val answerKeys = linkedMapOf<Pair<ReceiptOrigin, String>, String?>()

    /** A question or a withdrawal as [observe] took it, with the place it came in among all it took. */
    private class Heard(val observation: Any, val ordinal: Long, val owner: WorkOwner)

    /**
     * Counts the questions and withdrawals [observe] took, in the order they came: a join reads it when
     * it asks, so it knows which came after.
     */
    private val heardLive = AtomicLong()

    /** When each request was last heard live, by [heardLive]; guarded by [lock]. */
    private val seenLive = HashMap<String, Long>()

    /**
     * The newest canonical approval generation opened for `session:prompt`; a replay or settlement of
     * an older generation changes nothing. Bounded, since tombstones outlive the card. Guarded by [lock].
     */
    private val approvalGenerations = LinkedHashMap<String, Long>()

    /** The newest settled generation per `session:prompt`, so a replay cannot reopen a settled prompt. */
    private val settledApprovals = LinkedHashMap<String, Long>()

    /** Canonical approvals whose `approval.respond` is on its way, by generation and connection. */
    private val answeringApprovals = HashMap<String, Pair<Long, Long>>()

    /** Canonical approvals the server still holds open, in arrival order; only the first is shown. */
    private val canonicalApprovals = LinkedHashMap<String, Prompt.Approval>()

    private fun approvalKey(sessionId: String?, promptId: String) = "${sessionId.orEmpty()}:$promptId"

    private fun rememberApproval(generations: LinkedHashMap<String, Long>, key: String, generation: Long) {
        val known = generations[key]
        if (known == null || generation > known) generations[key] = generation
        while (generations.size > APPROVAL_HISTORY) generations.remove(generations.keys.first())
    }

    private fun rememberOpenApproval(key: String, generation: Long) = rememberApproval(approvalGenerations, key, generation)

    private fun rememberSettledApproval(key: String, generation: Long) = rememberApproval(settledApprovals, key, generation)

    /** Keeps a legacy prompt on screen; otherwise shows the first canonical approval still open. */
    private fun ChatState.afterApprovalChange(): ChatState {
        val current = prompt
        if (current is Prompt.Secret) return this
        if (current is Prompt.Approval && current.canonical == null) return this
        return copy(prompt = canonicalApprovals.values.firstOrNull())
    }

    /** A prompt went away: show the next canonical approval, or nothing. */
    private fun ChatState.afterPromptCleared(): ChatState =
        copy(prompt = canonicalApprovals.values.firstOrNull())

    /** The rendered prompt is still the one this chat would answer, on this very connection. */
    private fun samePrompt(current: Prompt?, rendered: Prompt): Boolean = when (rendered) {
        is Prompt.Approval -> {
            val live = current as? Prompt.Approval
            live != null && live.request.id == rendered.request.id &&
                live.request.transport == rendered.request.transport && live.canonical == rendered.canonical
        }
        is Prompt.Secret -> current is Prompt.Secret &&
            current.request.id == rendered.request.id && current.request.transport == rendered.request.transport
    }

    /**
     * The connection, by [GatewayChannel.transport], that the answer of the chat's current join came
     * over; 0 when the chat has no join it can trust. Only while the socket is still on this very
     * connection does what the join confirmed stand: an answer to a question goes over it alone, and a
     * new connection, even one already READY and not yet announced, confirms nothing until a join of
     * its own. Guarded by [lock].
     */
    @Volatile
    private var joinedOn = 0L

    // Guarded by lock. Each accepted event gets a fresh stamp, even if its card looks unchanged.
    private class SubagentSeen(val owner: WorkOwner, val transport: Long)
    private val runningSubagents = mutableMapOf<String, SubagentSeen>()
    private var pendingSubagentRoster: Any? = null
    private class EarlySubagents(val owner: WorkOwner, val transport: Long, val stored: String) {
        val frames = ArrayList<GatewayEvent>()
        var overflowed = false
    }
    private var earlySubagents: EarlySubagents? = null
    private var subagentRosterOverflowOn = 0L

    init {
        observationRecovery = launchOwned(initialWork) { restoreObservations(initialWork.owner, initialWork.chat.orEmpty()) }
        jobs += observationRecovery
        jobs += scope.launch {
            session.credentialChanges.collect { clearRevokedHistory() }
        }
        jobs += scope.launch { socket.events.collect(::onEvent) }
        jobs += scope.launch { socket.requests.collect(::onRequest) }
        // The connection of the join is lost: nothing it confirmed takes an answer any more. The check
        // reads the socket itself, so a value that arrives late cannot undo a newer join.
        jobs += scope.launch {
            socket.transport.collect {
                synchronized(lock) {
                    val current = socket.transport.value
                    if (earlySubagents?.transport != current) earlySubagents = null
                    if (joinedOn != 0L && current != joinedOn) invalidateJoin()
                }
            }
        }
        // After a reconnect the old live id may be gone: join the session again. The count of
        // connections says whether this chat has already joined the one under way, also for a
        // collector that starts after the connection came.
        val connectedWhenMade = socket.connections.value
        jobs += scope.launch {
            socket.connections.collect { generation ->
                if (closed || _state.value.storedId == null) return@collect
                if (generation == joinedGeneration.get()) return@collect
                // The gateway counts a connection only after `client.capabilities`, so the count of the
                // connection the chat has already joined can arrive later. It is not one that replaced it.
                if (validJoin() != 0L) {
                    joinedGeneration.updateAndGet { maxOf(it, generation) }
                    return@collect
                }
                // The load that opens a chat joins the connection it finds; only a later one needs it again.
                if (joinedGeneration.get() == 0 && generation <= connectedWhenMade) return@collect
                // A reconnect continues the chat's own work. A new transport can belong to a
                // newer authorization (even on the same Connection); it cannot authorize this
                // retained chat to reload on its own. A fresh explicit action can start new work.
                val owner = liveOwner?.takeIf(::holds) ?: lastLoadOwner ?: initialWork.owner
                val origin = captureWork(owner, liveObservationTicket, automaticLoad = true)
                beforeReconnectEnqueue?.invoke()
                // The initial observation can wait while another load joins this transport.
                // Recheck at the actual binding/queue mutation under the same publication order
                // as takeLive; an already settled join must not be invalidated by that old decision.
                publish(origin.owner) {
                    val reload = synchronized(lock) {
                        when {
                            closed -> false
                            validJoin() != 0L -> {
                                joinedGeneration.updateAndGet { maxOf(it, generation) }
                                false
                            }
                            _state.value.loading -> { rejoinPending.set(origin); false }
                            else -> { liveId = null; invalidateJoin(); true }
                        }
                    }
                    if (reload && reloadRequests.trySend(origin).isSuccess) acceptedReloadRequests.incrementAndGet()
                }
                afterReconnectEnqueue?.invoke()
            }
        }
        jobs += scope.launch {
            while (true) {
                val requested = nextLoadRequest()
                try { runLoads(requested) } finally { completedLoadCycles.incrementAndGet() }
            }
        }
        if (storedId != null) {
            enqueueReload(initialWork)
        } else {
            // Waits for the socket rather than opening it: the app decides when it connects.
            jobs += scope.launch {
                socket.state.collect {
                    val owner = (socket as? org.evsyukov.hermes.data.remote.GatewaySocket)?.ownerOn(socket.transport.value) ?: initialWork.owner
                    withContext(workContext.asContextElement(captureWork(owner, liveObservationTicket))) { beforeDraftRenewal?.invoke(); renewDraft() }
                }
            }
        }
    }

    @Volatile private var observedcontinuationProducers: java.util.concurrent.CopyOnWriteArrayList<Job>? = null
    internal val continuationProducers: java.util.concurrent.CopyOnWriteArrayList<Job>
        get() = synchronized(this) {
            observedcontinuationProducers ?: java.util.concurrent.CopyOnWriteArrayList<Job>().also { observedcontinuationProducers = it }
        }

    private fun recordContinuation(job: Job) { observedcontinuationProducers?.add(job) }

    fun close() {
        // Navigation closes the controller before Compose disposes the old list, possibly mid-fling.
        capturePosition?.invoke()
        capturePosition = null
        val snapshotOwner = liveOwner ?: lastLoadOwner ?: initialWork.owner
        publish(snapshotOwner) { synchronized(lock) { flushStreamed(); observationBook.refreshItems(_state.value.items); stageObservations(); persistObservations() } }
        closed = true
        jobs.forEach { it.cancel() }
        synchronized(lock) { early.clear(); earlySubagents = null; stopPending = false; stoppedAnswerKey = null }
        // Keep what the chat shows on the phone: opening it again puts that on the screen at once
        // and refreshes it under the surface, rather than waiting for the server with an empty chat.
        // The same bounded page an open reads is kept, never the whole history: leaving a chat is
        // no reason to pull its oldest rows over the wire.
        val origin = lastLoadOwner ?: liveOwner
        invalidateEarlier()
        _state.value.storedId?.let { id -> if (origin != null) recordContinuation(scope.launch {
            beforeCloseWarm?.invoke()
            if (holds(origin)) runCatching {
                val recent = session.chatFor(origin).recentHistory(id)
                session.retainHistory(origin, observationRecoveryTicket, id, recent)
            }
        }) }
        val cleanup = draftWork ?: lastWork ?: initialWork
        launchOwned(cleanup, allowClosed = true) { renewDraft() }
    }

    /**
     * Creates the session of a new chat while it is empty, on a ready socket. The draft it replaces
     * belongs to a lost connection, another model or a chat that is closed, so it is closed first.
     */
    @Volatile internal var beforeDraftRenewal: (suspend () -> Unit)? = null
    internal val retainedDraftId: String? get() = draft?.string("session_id")
    internal val boundLiveId: String? get() = liveId

    private suspend fun renewDraft() = withContext(NonCancellable) {
        val origin = operation()
        if (!holds(origin.owner)) return@withContext
        joining.withLock {
            if (!holds(origin.owner)) return@withLock
            val ready = socket.state.value == SocketState.READY
            draft?.let { old ->
                draft = null
                // The server drops a session of a lost connection by itself.
                val oldWork = draftWork
                if (ready && oldWork != null && holds(oldWork.owner) && oldWork.transport.get() == socket.transport.value) old.string("session_id")?.let { live ->
                    runCatching { socket.callOn(oldWork.owner, oldWork.transport.get(), "session.close", buildJsonObject { put("session_id", live) }) }
                }
            }
            // The canonical owner persists creates immediately; do not create empty server drafts.
            if (closed || !ready || canonicalGateway || liveId != null || _state.value.storedId != null) return@withLock
            draft = try {
                onTransport { create() }.let { (answer, on) -> answer.also { draftOn = on; draftWork = origin } }
            } catch (e: Exception) {
                // The first message creates the session then.
                Log.w(TAG, "Draft session not created", e)
                null
            }
        }
    }

    /**
     * Runs [call] on the connection the socket is on when it starts and gives its answer with that
     * connection, or with 0 when the socket was on another one by the time the answer came: such an
     * answer tells nothing about the connection the socket is on now.
     */
    private suspend fun <T> onTransport(call: suspend () -> T): Pair<T, Long> {
        awaitSocket()
        val before = socket.transport.value
        val answer = call()
        return answer to if (before != 0L && socket.transport.value == before) before else 0L
    }

    private val canonicalGateway: Boolean
        get() = socket.sessionAuthority

    private suspend fun create() = rpc(
        "session.create",
        buildJsonObject {
            val canonical = canonicalGateway
            put("source", if (canonical) "gui" else "android")
            if (!canonical) put("close_on_disconnect", false)
            draftModel?.let { (provider, model) ->
                put("provider", provider)
                put("model", model)
            }
        },
    ) as JsonObject

    /**
     * Reads the stored history, then joins the live session to pick up a turn in progress. A chat
     * opened afresh first shows the history the phone keeps, so it does not wait for the server.
     *
     * The head and the history are on their way together, and the session joins as soon as the chat
     * is known to be active, so a reconnect does not wait for the transcript: a history that is slow
     * or cannot be read takes nothing away from a live chat. The answer of the join is applied once
     * the history is on the screen, so a turn that streams lands on top of it.
     */
    fun reload() = enqueueReload(captureWork())

    /** Show the server's copy after a successful read; retain local evidence for opt-in recovery. */
    fun refreshHistory() = enqueueReload(captureWork(showStoredHistory = true))

    private fun enqueueReload(origin: Work) {
        publish(origin.owner) { if (!closed && reloadRequests.trySend(origin).isSuccess) acceptedReloadRequests.incrementAndGet() }
    }

    /**
     * Runs one load at a time. A connection that came while a load ran is joined by another load
     * once the first is over: the load may have sent its resume on the lost connection and failed,
     * and no further connection would tell the chat about it.
     */
    private suspend fun runLoads(requested: Work) {
        var origin: Work? = requested
        while (origin != null) {
            rejoinPending.set(null)
            val interruptedBy = if (!holds(origin.owner)) null else if (origin.historyRecovery) recoverHistory(origin) else {
                performLoad(origin)
                null
            }
            val queued = (reloadRequests.tryReceive().getOrNull() ?: interruptedBy)?.takeIf { holds(it.owner) }
            val rejoin = rejoinPending.getAndSet(null)?.takeIf { holds(it.owner) }
            // A transport may be replaced before its count/collectors arrive. This is a reconnect
            // under the SAME captured owner, never permission sampled from a newer authorization.
            val currentTransport = socket.transport.value
            val real = socket as? org.evsyukov.hermes.data.remote.GatewaySocket
            val replacement = if (!origin.historyRecovery && holds(origin.owner) && currentTransport != 0L && origin.transport.get() != 0L &&
                currentTransport != origin.transport.get() && validJoin() == 0L &&
                (real == null || real.ownerOn(currentTransport) == origin.owner)) Work(origin.owner, origin.chat, currentTransport, origin.observationTicket, automaticLoad = true) else null
            origin = queued ?: rejoin?.takeIf { socket.connections.value != joinedGeneration.get() || validJoin() == 0L } ?: replacement
        }
    }

    private fun noteHistoryOutcome(origin: Work, historyScope: String, failure: Throwable?) {
        val previous = historyRetry?.takeIf { it.origin.owner == origin.owner && it.historyScope == historyScope }
        historyRetry = when {
            failure !is UnknownHostException -> null
            !origin.automaticLoad -> previous
            else -> HistoryRetry(origin, historyScope, if (previous == null) 2_000L else (previous.pause * 2).coerceAtMost(30_000L))
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun nextLoadRequest(): Work {
        val retry = historyRetry ?: return reloadRequests.receive()
        val id = checkNotNull(retry.origin.chat)
        fun current() = !closed && holds(retry.origin.owner) && id == _state.value.storedId &&
            session.historyScope(retry.origin.owner, id) == retry.historyScope
        if (current()) {
            // Backoff is idle time, not a queued load. An ordinary load always has priority.
            val requested = coroutineScope {
                val retired = async { session.awaitHistoryOwnerRetirement(retry.origin.owner) }
                try {
                    select<Work?> {
                        reloadRequests.onReceive { it }
                        retired.onAwait { null }
                        onTimeout(retry.pause) {
                            if (current()) Work(retry.origin.owner, id, 0L, retry.origin.observationTicket, automaticLoad = true, historyRecovery = true) else null
                        }
                    }
                } finally {
                    retired.cancel()
                }
            }
            if (requested != null) return requested
        }
        historyRetry = null
        return reloadRequests.receive()
    }

    private suspend fun recoverHistory(origin: Work): Work? = coroutineScope {
        val attempt = launch { performLoad(origin) }
        val retired = async { session.awaitHistoryOwnerRetirement(origin.owner) }
        try {
            select {
                reloadRequests.onReceive { newer -> attempt.cancelAndJoin(); newer }
                retired.onAwait { attempt.cancelAndJoin(); null }
                attempt.onJoin { null }
            }
        } finally {
            retired.cancel()
        }
    }

    /** Completes after the actual load, including its synchronous read callback, returns. */
    @Volatile
    internal var loadCompletion: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        private set

    private suspend fun performLoad(origin: Work) {
        val completed = kotlinx.coroutines.CompletableDeferred<Unit>()
        loadCompletion = completed
        try {
            withContext(workContext.asContextElement(origin)) { performLoadBody(origin) }
        } finally {
            clearRevokedHistory(origin.owner)
            completed.complete(Unit)
        }
    }

    private fun ChatState.withLoadError(automatic: Boolean, failure: Throwable?, resume: Boolean = false): ChatState {
        if (!automatic) return copy(error = failure?.message)
        val message = if (failure is UnknownHostException || failure?.cause is UnknownHostException) {
            strings.get(R.string.error_connection_failed)
        } else failure?.message
        return if (resume) copy(resumeError = message) else copy(historyError = message)
    }

    /** Retry only background reads and the wait before a socket RPC, never the RPC itself. */
    private suspend fun <T> retryAutomaticDns(
        origin: Work,
        readiness: Boolean = false,
        wanted: () -> Boolean = { !closed && holds(origin.owner) },
        onPersistentDns: ((IOException) -> Unit)? = null,
        read: suspend () -> T,
    ): T {
        if (!origin.automaticLoad || (origin.historyRecovery && onPersistentDns == null)) return read()
        val pauses = longArrayOf(500, 750, 1_000, 750).iterator()
        var backoff = 2_000L
        while (true) {
            try {
                return read()
            } catch (e: IOException) {
                // A failed upgrade wraps the resolver error; HTTP reads get it directly.
                val dns = e is UnknownHostException || (readiness && e.cause is UnknownHostException)
                if (!dns || !wanted()) throw e
                if (pauses.hasNext()) delay(pauses.nextLong()) else {
                    onPersistentDns?.invoke(e) ?: throw e
                    delay(backoff)
                    backoff = (2 * backoff).coerceAtMost(30_000L)
                }
                if (!wanted()) throw e
            }
        }
    }

    private suspend fun performLoadBody(origin: Work) {
        val owner = origin.owner
        val id = origin.chat ?: return
        // Taken before the requests go out: the read mark this load delivers belongs to the
        // authorization the load started in, however long the history takes.
        if (!holds(owner)) return
        lastLoadOwner = owner
        restoreObservations(owner, id)
        lastWork = origin
        if (liveOwner != null && liveOwner != owner) forgetLive(owner)
        val chat = session.chatFor(owner)
        publish(owner) {
            synchronized(lock) {
                invalidateEarlier()
                edit { it.copy(loading = !origin.historyRecovery, earlierLoading = false, earlierError = null) }
            }
        }
        val historyScope = session.historyScope(owner, id)
        loadPosition()
        val saved = try { session.savedHistory(owner, id) }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { null }
        if (saved != null && current.items.isEmpty()) publish(owner) {
            if (session.historyScope(owner, id) == historyScope) showCached(saved.first, saved.second)
        }
        try {
            coroutineScope {
                val head = async { runCatching { retryAutomaticDns(origin) { chat.get(id) } } }
                // A history response must not replace live transcript changes made while it travelled.
                val beforeHistory = synchronized(lock) {
                    flushStreamed()
                    _state.value.items to historyShown
                }

                // Start with the newest page; backfill stays off the live join path.
                val history = async { runCatching { retryAutomaticDns(origin) { chat.recentHistory(id) } } }
                // What the chat was opened for is the transcript, so it goes on the screen as soon as
                // HTTP answers it. The detail, the live lookup and the resume below may all be
                // delayed, and none of them says anything the stored rows need to be read.
                // An explicit refresh keeps its one application after the join: it is not an open.
                val shownEarly = if (origin.historyItemsAtAction == null) async {
                    val read = history.await()
                    (read.exceptionOrNull() as? CancellationException)?.let { throw it }
                    if (read.isFailure) publish(owner) { edit { state ->
                        val warned = if (origin.automaticLoad && historyScope == session.historyScope(owner, id)) {
                            state.withLoadError(true, read.exceptionOrNull())
                        } else state
                        if (warned.hasEarlier) warned.copy(earlierError = strings.get(R.string.chat_earlier_failed)) else warned
                    } }
                    read.getOrNull()?.let { recent ->
                        if (historyScope != session.historyScope(owner, id)) return@async null
                        val shown = recent.including(saved?.second)
                        showRecent(owner, id, historyScope, shown, beforeHistory)
                        val detail = if (head.isCompleted) head.await().getOrNull() else null
                        retain(origin, id, recent, detail)
                        publish(owner) { synchronized(lock) {
                            if (!closed && visiblePage === shown && historyScope == session.historyScope(owner, id)) {
                                fillHistory(origin, recent, shown)
                            }
                        } }
                        if (detail == null) head.await().getOrNull()?.let { retain(origin, id, recent, it) }
                        shown
                    }
                } else null
                val summary = head.await().getOrElse { if (it is CancellationException) throw it; null }
                if (!holds(owner)) return@coroutineScope
                summary?.let { read ->
                    publish(owner) { edit { state ->
                        if (historyScope != session.historyScope(owner, id)) return@edit state
                        state.copy(
                            title = read.title,
                            // The live session knows its model better than the stored row: after a
                            // pick the row may still carry the previous one until the next turn.
                            model = if (liveId != null && state.model != null) state.model else read.model,
                            provider = if (liveId != null && state.model != null) state.provider else null,
                            usage = read.usage,
                        )
                    } }
                }
                // The session joins while the history is still on its way: the live id is what a
                // message and a card need, and a transcript that is slow or fails must not hold
                // the chat back. The answer is put on the screen below, under the history.
                //
                // The stored detail has no `is_active` (only the list does), so a chat running in
                // the dashboard process is looked up in the gateway's live list: without that the
                // chat would open on its history alone and the tools and answer of the running turn
                // would never arrive.
                val since = heardLive.get()
                // A turn may have ended and disappeared from the live list during the outage.
                // Only a fresh resume can confirm idle.
                val recovering = !origin.historyRecovery && liveOwner == owner && validJoin() == 0L &&
                    _state.value.running
                // Children can outlive the parent, including its entry in the active-session list.
                val checkingChildren = !origin.historyRecovery && synchronized(lock) {
                    validJoin() == 0L && runningSubagents.values.any { it.owner == owner && it.transport != socket.transport.value }
                }
                val lookup = if (origin.historyRecovery || recovering || checkingChildren || summary?.active == true) null else liveSession(id)
                val live = lookup?.getOrNull()
                // Live nowhere the gateway knows: none of the chat's questions can still wait for an answer.
                if (summary != null && lookup?.isSuccess == true && live == null) closeUnlisted(emptySet(), since)
                val joined = if (!origin.historyRecovery && (recovering || checkingChildren || summary?.active == true || live != null)) {
                    runCatching {
                        joining.withLock {
                            // A join over the connection the socket is on now needs no other; one over a
                            // lost connection, or none, is made again, also while an earlier load runs.
                            if (validJoin() != 0L) {
                                null
                            } else {
                                val generationAtStart = socket.connections.value
                                suspend fun resumeAndBind(): JoinAnswer {
                                    if (recovering) synchronized(lock) { earlyTurns = mutableListOf() }
                                    try {
                                        if (origin.automaticLoad) retryAutomaticDns(origin, readiness = true) { awaitSocket() }
                                        return resume(id, owner).also {
                                            bindLoad(it)
                                            reconcileSubagents(it)
                                        }
                                    } finally {
                                        if (recovering) synchronized(lock) { earlyTurns = null }
                                    }
                                }
                                val joinAnswer = try {
                                    resumeAndBind()
                                } catch (timeout: TimeoutCancellationException) {
                                    currentCoroutineContext().ensureActive()
                                    if (!recovering || closed) throw timeout
                                    // Retry the join once, on the original owner and transport. Never replay a prompt.
                                    resumeAndBind()
                                }
                                val generation = if (generationAtStart == 0) socket.connections.value else generationAtStart
                                joinAnswer to generation

                            }
                        }
                    }
                } else {
                    null
                }
                // The early publication is complete before this one: the join reconciles the transcript
                // already on the screen instead of racing it.
                val shown = shownEarly?.await()
                val firstRead = history.await()
                (firstRead.exceptionOrNull() as? CancellationException)?.let { throw it }
                // The parallel page may predate a completion that the idle snapshot already saw.
                val bound = joined?.getOrNull()?.first
                val catchUp = recovering && bound != null && bound.transport == validJoin() &&
                    bound.running == false && !_state.value.running &&
                    !sends.protects(bound.activity) && !closed && publicationEligible(origin) &&
                    historyScope == session.historyScope(owner, id)
                val earlyPage = if (catchUp) null else shown
                val read = if (catchUp) runCatching { retryAutomaticDns(origin) { chat.recentHistory(id) } } else firstRead
                (read.exceptionOrNull() as? CancellationException)?.let { throw it }
                if (!holds(owner)) return@coroutineScope
                if (historyScope == session.historyScope(owner, id)) noteHistoryOutcome(origin, historyScope, read.exceptionOrNull())
                if (read.isSuccess) {
                    val recent = read.getOrThrow()
                    if (earlyPage == null) retain(origin, id, recent, summary)
                    val initial = earlyPage ?: recent.including(shown ?: saved?.second)
                    publish(owner) { synchronized(lock) {
                        if (historyScope != session.historyScope(owner, id)) {
                            edit { it.copy(loading = false) }
                            return@synchronized
                        }
                        // Paging may already have finished while the live join was suspended.
                        val page = if (earlyPage != null) visiblePage ?: initial else initial
                        observedHistory = page
                        visiblePage = page
                        val historyItems = transcriptOf(page.rows)
                        flushStreamed()
                        // Bind replacement to the click, not dequeue time: a queued refresh must
                        // not hide a send or live event observed after that action.
                        val replaceLocal = origin.historyItemsAtAction != null && !_state.value.running && _state.value.items === origin.historyItemsAtAction
                        showHistory(
                            historyItems, beforeHistory, joined?.getOrNull()?.first, hasEarlier = page.hasEarlier,
                            // A commit may precede the HTTP snapshot even if its event arrived later.
                            stored = provenLiveKeys(page),
                        )
                        edit { it.copy(historyError = null) }
                        if (origin.historyItemsAtAction != null) edit { state ->
                            if (replaceLocal) state.copy(items = historyItems, currentObservationId = null, historyRefresh = state.historyRefresh + 1)
                            else state.copy(historyRefresh = state.historyRefresh + 1)
                        }
                        syncObservations()
                        if (earlyPage == null && !closed) fillHistory(origin, recent, page)
                    } }
                    if (historyScope == session.historyScope(owner, id)) displayedReadAt(initial)?.let { tellRead(id, it, owner) }
                } else {
                    publish(owner) { edit {
                        it.withLoadError(origin.automaticLoad, read.exceptionOrNull()).copy(loading = false,
                            earlierError = if (it.hasEarlier) strings.get(R.string.chat_earlier_failed) else null)
                    } }
                }
                joined?.getOrNull()?.let { (joinAnswer, generation) -> adopt(joinAnswer, id, starting = false, generation) }
                joined?.exceptionOrNull()?.let { throw it }
                if (joined?.isSuccess == true || lookup?.isSuccess == true) publish(owner) { edit { it.copy(resumeError = null) } }
            }
        } catch (e: Exception) {
            // A local RPC deadline must not cancel the collector of all future reloads.
            if (e is CancellationException) {
                currentCoroutineContext().ensureActive()
                if (e !is TimeoutCancellationException) throw e
            }
            publish(owner) { edit { it.withLoadError(origin.automaticLoad, e, resume = true).copy(loading = false) } }
        }
    }

    /**
     * Puts [history] on the screen, keeping a message the server has not stored yet: one the user
     * sent while the history was on its way must not vanish from under them. An answer that streams
     * stays live until an authoritative join or terminal event ends it; a join is applied after this.
     */
    private fun showHistory(
        history: List<ChatItem>,
        before: Pair<List<ChatItem>, Boolean>,
        join: JoinAnswer?,
        keepLiveRows: Boolean = join?.boundRevision != null,
        /** Whether the server may hold older rows, put on the screen with this page in one change. */
        hasEarlier: Boolean? = null,
        /** The load is not over after this page: it still waits for its join, and says so. */
        keepLoading: Boolean = false,
        /** Remote live bubbles a terminal receipt proves this page replaced; see [provenLiveKeys]. */
        stored: Set<String>,
    ) {
        edit { state ->
            fun ChatState.withEarlier(): ChatState = if (hasEarlier == null) this else copy(hasEarlier = hasEarlier)
            fun ChatState.finished(): ChatState = copy(loading = if (keepLoading) loading else false)
            // A stored read cannot end a live answer merely because no delta arrived during it.
            // A fresh idle join newer than the local send may still restore authoritative history.
            val keepStreaming = state.running && state.items.any { it is ChatItem.Assistant && it.streaming } &&
                (join == null || sends.protects(join.activity) || state.items !== join.boundItems)
            if (before.second && (state.items !== (join?.boundItems ?: before.first) || keepStreaming)) {
                return@edit state.copy(items = if (stored.isEmpty()) state.items else state.items.filterNot { it.key in stored }, storedHistory = history).finished().withEarlier()
            }
            historyShown = true
            // The working reducer retains the legacy folded remote work context. This is a
            // display overlay, never correlation: canonical rows remain separately visible and
            // the unbound on-device observation cannot retire without an actual submit ACK.
            val liveTail = state.items.lastOrNull() as? ChatItem.Assistant
            val storedTail = history.lastOrNull() as? ChatItem.Assistant
            val localPrompt = state.items.any { it is ChatItem.User && it.rowId == null }
            if (!before.second && join?.boundRevision != null && !localPrompt && liveTail != null && storedTail != null && liveTail.key !in stored && liveTail.key.startsWith("live")) {
                val currentTools = liveTail.parts.filterIsInstance<Part.Tool>().mapTo(HashSet()) { it.run.id }
                val context = storedTail.parts.filter { it !is Part.Text && (it !is Part.Tool || it.run.id !in currentTools) }
                return@edit state.copy(items = history.dropLast(1) + liveTail.copy(parts = context + liveTail.parts), storedHistory = history).finished().withEarlier()
            }
            val known = history.mapTo(HashSet()) { it.key }
            // The first history can arrive after a public early send, including its completed reply.
            // Keep that local suffix, not only its user row; later ordinary reloads remain replaceable.
            val localStart = if (!before.second) state.items.indexOfFirst { it is ChatItem.User && it.rowId == null } else -1
            val local = state.items.filterIndexed { index, item ->
                item.key !in known && (item is ChatItem.Command || item is ChatItem.User && item.rowId == null ||
                    (keepLiveRows || join == null) && item.key.startsWith("live") && item.key !in stored ||
                    localStart >= 0 && index >= localStart &&
                        (item !is ChatItem.Assistant || !item.streaming || keepStreaming) || keepStreaming && item is ChatItem.Assistant && item.streaming)
            }
            state.copy(items = if (local.isEmpty()) history else history + local, storedHistory = history).finished().withEarlier()
        }
    }

    /**
     * A terminal receipt of a remote live bubble: the committed rows its turn became, from
     * `message.complete.persisted_turn`. It is the only evidence that a stored page may replace that
     * bubble; equal words, a shared anchor or arrival order are never identity. Guarded by [lock].
     */
    private data class LiveProof(
        val owner: WorkOwner,
        val live: String,
        val transport: Long,
        val remoteProfile: String?,
        val key: String,
        val rows: List<Long>,
        val finalRow: Long,
        val text: String,
    )

    /** Terminal receipts by the live bubble they settled; guarded by [lock]. */
    private val liveProofs = mutableMapOf<String, LiveProof>()

    /**
     * The remote live bubbles this freshly read page replaces, by exact receipt: every committed row
     * is in the page's own receipt rows, the final answer row is drawn under its own key with the
     * receipt's body, and the live bubble is the settled one the receipt named. A legacy terminal
     * without row ids, a row outside the page, a folded turn or any mismatch keeps the bubble: a
     * duplicate is preferred to losing an answer the user saw. Called with [lock] held.
     */
    private fun provenLiveKeys(page: HistoryPage): Set<String> {
        if (page.receiptRows.isEmpty() || liveProofs.isEmpty()) return emptySet()
        val owner = liveOwner ?: return emptySet()
        val live = liveId ?: return emptySet()
        val transport = joinedOn
        val storedId = _state.value.storedId ?: return emptySet()
        if (transport == 0L) return emptySet()
        val byId = page.receiptRows.associateBy { it.rowId }
        val projection = transcriptOf(page.rows).filterIsInstance<ChatItem.Assistant>().associateBy { it.key }
        val shown = _state.value.items
        val proven = liveProofs.values.filter { proof ->
            val bubble = shown.firstOrNull { it.key == proof.key } as? ChatItem.Assistant
            val text = proof.text.trim()
            text.isNotBlank() && proof.owner == owner && proof.live == live && proof.transport == transport &&
                proof.remoteProfile != null && page.profile == proof.remoteProfile &&
                page.session == storedId && !observationBook.held(proof.key) &&
                bubble != null && !bubble.streaming && bubble.text == text &&
                proof.rows.all { it in byId } &&
                byId[proof.finalRow]?.let { row -> row.role == "assistant" && !row.hidden && row.text == text } == true &&
                projection["a${proof.finalRow}"]?.text == text
        }.mapTo(HashSet()) { it.key }
        if (proven.isNotEmpty()) liveProofs.keys.removeAll(proven)
        return proven
    }

    /**
     * A terminal carrying committed row ids addresses the settled remote bubble it closed. A local
     * send's copy is left to [ObservationBook], whose submit ACK and receipt are the only proof it
     * may retire on. Called with [lock] held, from the terminal frame itself.
     */
    private fun captureLiveProof(origin: WorkOwner, event: GatewayEvent) {
        val tail = _state.value.items.lastOrNull() as? ChatItem.Assistant ?: return
        if (!tail.key.startsWith("live") || tail.streaming) return
        val live = liveId ?: return
        val remote = liveRemoteProfile ?: return
        if (event.transport == 0L || event.sessionId != live || event.transport != joinedOn) return
        val proof = ObservationBook.parseProof(ReceiptOrigin(origin.profileId, origin.generation, live, event.transport, remote), event.payload) ?: return
        val finalRow = proof.finalRow ?: return
        val text = proof.text ?: return
        if (!proof.valid) return
        // The receipt can anchor reading without changing the list key or retiring a local copy.
        if (text.isNotBlank() && tail.text == text.trim()) {
            edit { it.copy(items = it.items.dropLast(1) + tail.copy(alternateRowIds = listOf(finalRow))) }
        }
        if (observationBook.held(tail.key)) return
        liveProofs[tail.key] = LiveProof(origin, live, event.transport, remote, tail.key, proof.rows, finalRow, text)
    }

    /**
     * The write time of the newest stored answer the page displays, or null when the page shows no
     * answer of its own. Only the assistant's own text is an answer: reasoning, tool rows, hidden
     * rows and the user's words name activity, not a reply the user could have read, and the folded
     * turn's `time` is its first row's, so the exact epoch comes from the answer row itself. A page
     * without a timed answer (empty, untimed, or only tool work) marks nothing: an answer the page
     * does not hold must stay unread, however short the page is.
     */
    private fun displayedReadAt(page: HistoryPage): Double? =
        page.receiptRows.asSequence().filter { it.readAnswer() }.mapNotNull { it.timestamp.takeIf { at -> at > 0.0 } }.maxOrNull()

    /**
     * Puts the newest page HTTP just answered with on the screen, before anything that may be
     * delayed: the detail of the chat, the lookup of a live session, or its resume. The join, when it
     * comes, then reconciles what is already there rather than replacing it.
     */
    private fun showRecent(owner: WorkOwner, id: String, scope: String, page: HistoryPage, before: Pair<List<ChatItem>, Boolean>) =
        publish(owner) {
            synchronized(lock) {
                if (closed || scope != session.historyScope(owner, id)) return@synchronized
                visiblePage = page
                // The join is not here yet, so the rows of the live lane stay as they are: the join
                // merges them with the stored tail when it comes, and nothing that streamed is lost.
                // The transcript no longer waits for the load, but the load is not over: the chat
                // still says it is opening until its join lands.
                showHistory(
                    transcriptOf(page.rows), before, null, keepLiveRows = true, hasEarlier = page.hasEarlier,
                    keepLoading = true, stored = provenLiveKeys(page),
                )
            }
        }

    /** Only the contiguous network window can supply an offset; saved rows may precede a gap. */
    private fun fillHistory(origin: Work, recent: HistoryPage, shown: HistoryPage) {
        val id = origin.chat ?: return
        if (!shown.hasEarlier || !recent.hasEarlier) return
        val epoch = earlierEpoch.get()
        fun current() = !closed && earlierEpoch.get() == epoch && publicationEligible(origin) && session.currentHistory(origin.owner, id, recent)
        val chat = session.chatFor(origin.owner)
        edit(flush = false) { it.copy(earlierLoading = true) }
        earlierFill = launchOwned(origin) {
            var page = recent
            var failure: String? = null
            try {
                while (current() && page.hasEarlier) {
                    page = retryAutomaticDns(origin, wanted = ::current, onPersistentDns = { warnEarlierDns(it, ::current) }) { chat.earlierHistory(id, page) }
                    val through = shown.completeThrough
                    if (through != null && page.rows.first().rowId <= through &&
                        shown.rows.any { it.rowId == page.rows.first().rowId }) break
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                failure = error.message ?: strings.get(R.string.chat_earlier_failed)
            }
            if (!current()) return@launchOwned
            retain(origin, id, page, wanted = ::current)
            val combined = page.including(shown)
            publish(origin.owner) {
                synchronized(lock) {
                    if (!current() || visiblePage !== shown) return@synchronized
                    visiblePage = combined
                    observedHistory = combined
                    prependEarlier(combined, shown)
                    edit(flush = false) { it.copy(hasEarlier = combined.hasEarlier, earlierLoading = false, earlierError = failure) }
                    syncObservations()
                    if (displayedReadAt(recent) == null) displayedReadAt(combined)?.let { tellRead(id, it, origin.owner) }
                }
            }
        }
    }

    private fun warnEarlierDns(error: IOException, current: () -> Boolean) = edit(flush = false) {
        if (current()) it.copy(earlierLoading = false, earlierError = error.message ?: strings.get(R.string.chat_earlier_failed)) else it
    }

    // A concurrent warm read can already contain the live answer. Only merge it on disk.
    private suspend fun retain(
        origin: Work, id: String, page: HistoryPage, summary: ChatSummary? = null, wanted: () -> Boolean = { !closed },
    ) {
        try {
            session.retainHistory(origin.owner, origin.observationTicket ?: observationRecoveryTicket, id, page, summary, wanted)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            edit(flush = false) { it.copy(error = it.error ?: strings.get(R.string.chat_local_unsaved)) }
        }
    }

    /**
     * Puts the rows of [page] that [shown] did not have above what the chat shows. Only older rows are
     * added: nothing on the screen is replaced or repeated, and a message that arrived while the page
     * travelled keeps its place under them.
     */
    private fun prependEarlier(page: HistoryPage, shown: HistoryPage) = edit {
        // Re-project both sides of the boundary: an assistant turn or tool call can span two pages.
        val storedKeys = (it.storedHistory ?: transcriptOf(shown.rows)).mapTo(HashSet()) { item -> item.key }
        val stored = transcriptOf(page.rows)
        stored.mapTo(storedKeys) { item -> item.key }
        it.copy(items = stored + it.items.filterNot { item -> item.key in storedKeys }, storedHistory = stored)
    }

    private fun showCached(summary: ChatSummary, page: HistoryPage) = edit {
        if (it.items.isEmpty()) {
            visiblePage = page
            historyShown = true
            it.copy(items = transcriptOf(page.rows), title = summary.title, model = summary.model, provider = null,
                usage = summary.usage, hasEarlier = page.hasEarlier)
        } else it
    }

    /** Joins the live session; [starting] a turn, the chat stays running whatever the session was doing. */
    private suspend fun ensureLive(starting: Boolean = false): String {
        val origin = operation()
        if (!holds(origin.owner)) throw IOException("Retired chat origin")
        if (liveOwner != null && liveOwner != origin.owner) forgetLive(origin.owner)
        liveId?.let { if (validJoin() != 0L) return it }
        return joining.withLock {
            if (!holds(origin.owner)) throw IOException("Retired chat origin")
            liveId?.takeIf { liveOwner == origin.owner && validJoin() != 0L } ?: join(starting)
        }
    }

    private suspend fun join(starting: Boolean): String {
        val owner = operation().owner
        val stored = operation().chat
        // The connection the answer comes over: a call made before the socket is up opens it, so the
        // number is read again after the call when there was none.
        val generationAtStart = socket.connections.value
        // The point at which this answer is asked: a send that enters or moves after it is newer.
        val activity = sends.mark()
        val joinAnswer = if (stored == null) {
            val asked = heardLive.get()
            val kept = draft
            val keptWork = draftWork
            val keptOn = draftOn
            draft = null
            draftWork = null
            draftOn = 0L
            // A session made in advance over a connection since lost is not this connection's: a new one is made.
            if (kept != null && keptWork?.owner == owner && keptOn != 0L && keptOn == socket.transport.value) {
                JoinAnswer(kept, asked, keptOn, activity, owner)
            } else {
                if (keptWork != null && holds(keptWork.owner) && keptOn != 0L && keptOn == socket.transport.value) {
                    kept?.string("session_id")?.let { old ->
                        try { socket.callOn(keptWork.owner, keptOn, "session.close", buildJsonObject { put("session_id", old) }) }
                        catch (error: CancellationException) { throw error }
                        catch (_: Exception) { /* A rejected draft is discarded locally if cleanup fails. */ }
                    }
                }
                onTransport { create() }.let { (answer, on) -> JoinAnswer(answer, asked, on, activity, owner) }
            }
        } else {
            resume(stored, owner)
        }
        val generation = if (generationAtStart == 0) socket.connections.value else generationAtStart
        return adopt(joinAnswer, stored, starting, generation).also {
            if (stored != null) reconcileSubagents(joinAnswer)
        }
    }

    /** A reconnect can retire stale running cards, but the roster cannot report how they ended. */
    private fun reconcileSubagents(join: JoinAnswer) {
        val origin = operation()
        val live = join.answer.string("session_id") ?: return
        val stored = _state.value.storedId ?: return
        val transport = join.transport
        fun current() = !closed && transport != 0L && validJoin() == transport &&
            liveOwner == origin.owner && liveId == live && _state.value.storedId == stored

        val check = Any()
        val candidates = publish(origin.owner) { synchronized(lock) {
            if (!current() || subagentRosterOverflowOn == transport) return@synchronized null
            runningSubagents.filterValues { it.owner == origin.owner && it.transport != transport }
                .takeIf { it.isNotEmpty() }?.also { pendingSubagentRoster = check }
        } } ?: return
        launchOwned(origin) {
            if (publish(origin.owner) { synchronized(lock) { current() && pendingSubagentRoster === check } } != true) return@launchOwned
            val ids = try {
                val result = socket.callOn(origin.owner, transport, "subagent.list",
                    buildJsonObject { put("session_id", live) }, timeoutMillis = 10_000)
                liveSubagentIds(result) ?: return@launchOwned
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                return@launchOwned
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                return@launchOwned // An older gateway may not support the method.
            }
            publish(origin.owner) { synchronized(lock) {
                if (!current() || pendingSubagentRoster !== check) return@synchronized
                val missing = candidates.keys.filterTo(HashSet()) { it !in ids && runningSubagents[it] === candidates[it] }
                if (missing.isNotEmpty()) edit(flush = false) { state ->
                    runningSubagents.keys.removeAll(missing)
                    state.copy(subagents = state.subagents.filterNot { it.id in missing })
                }
            } }
        }
    }

    /**
     * The live session of stored chat [id] from the gateway's process-local list, null when this
     * gateway does not host it, or a failure when the list could not be read. The socket is given a
     * moment to come up; a chat opened offline waits for its history, not for the live list.
     */
    private suspend fun liveSession(id: String): Result<JsonObject?> {
        // A socket that is not ready yet is given a moment, and a transport the chat may no longer use
        // is a failure of this lookup alone: the history on its way is not the live list's to cancel.
        val ready = socket.state.value == SocketState.READY || try {
            withTimeoutOrNull(3_000) { retryAutomaticDns(operation(), readiness = true) { awaitSocket() }; true } == true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            false
        }
        if (!ready) return Result.failure(IOException("no connection"))
        return try {
            val answer = rpc("session.active_list", buildJsonObject { put("current_session_id", id) }, timeoutMillis = 10_000) as? JsonObject
            Result.success((answer?.get("sessions") as? JsonArray)?.mapNotNull { it as? JsonObject }?.firstOrNull {
                it.string("session_key") == id || it.string("id") == id
            })
        } catch (cancel: CancellationException) {
            // The lookup's own deadline is local to it; a cancelled parent is not.
            currentCoroutineContext().ensureActive()
            Result.failure(IOException("live list timed out", cancel))
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    /**
     * Asks the server to join the session of [stored]; [adopt] puts the answer on the screen. Gives the
     * answer, the connection it came over and how many requests the chat had heard live when it asked:
     * the open requests of the answer are as of a moment after that, and one heard later is newer.
     */
    private suspend fun resume(stored: String, owner: WorkOwner): JoinAnswer {
        val asked = heardLive.get()
        // A send from here on is newer than this answer, whatever the server answers. One that
        // entered before this point but had not gone to the server yet is newer too.
        val activity = sends.mark()
        val (answer, transport) = onTransport {
            // The gateway can attach before replying. Keep the same child buffer on a retry over this transport.
            val on = operation().transport.get()
            publish(owner) { synchronized(lock) {
                if (!closed && liveOwner == owner && on != 0L && on == socket.transport.value) {
                    val early = earlySubagents
                    if (early == null || early.owner != owner || early.transport != on || early.stored != stored) {
                        earlySubagents = EarlySubagents(owner, on, stored)
                    }
                }
            } }
            rpc(
                "session.resume",
                buildJsonObject {
                    put("session_id", stored)
                    put("omit_messages", true)
                    if (!canonicalGateway) {
                        put("close_on_disconnect", false)
                        put("inline_images", false)
                    }
                },
                timeoutMillis = 120_000,
            ) as JsonObject
        }
        return JoinAnswer(answer, asked, transport, activity, owner)
    }

    /**
     * The join answered with live session [live] over connection [transport], 0 when that connection
     * is already lost: what came for the session meanwhile is applied now, in the order it came, and
     * what came for any other session is dropped.
     */
    @Volatile internal var afterLiveBound: ((Long) -> Unit)? = null

    private fun updateAdmission(info: JsonObject, running: Boolean?) {
        val generation = info.long("execution_generation")?.takeIf { it > 0 }
        if (running == false || generation != null) executionGeneration = generation?.takeUnless { running == false }
        val pending = info["pending"] as? JsonArray ?: return
        val rows = pending.mapNotNull { element ->
            val entry = element as? JsonObject ?: return@mapNotNull null
            if (entry.bool("automation") == true || entry.string("display_kind") == "hidden") return@mapNotNull null
            val id = entry.string("input_id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val text = entry.string("text") ?: return@mapNotNull null
            val delivery = if ("status" in entry) receiptDelivery(entry) else Delivery.QUEUED
            ChatItem.User("pending:$id", text, emptyList(), submissionId = id, delivery = delivery)
        }.distinctBy { it.submissionId }
        edit(flush = false) { it.copy(pending = rows) }
    }

    private fun takeLive(live: String, transport: Long, owner: WorkOwner) = publish(owner) { synchronized(lock) {
        liveOwner = owner
        liveId = live
        // Another join, or one over a lost connection: what an earlier join confirmed is not confirmed by this one.
        if (joinedOn != transport) {
            joinedOn = transport
            unconfirm()
        }
        afterLiveBound?.invoke(transport)
        val heard = ArrayList(early)
        early.clear()
        // In the order they came, each with the place it came in, not the moment of this replay.
        heard.filter { it.owner == owner }.forEach { entry ->
            when (val observation = entry.observation) {
                is GatewayEvent -> takeWithdrawal(observation, entry.ordinal)
                is ServerRequest -> takeQuestion(observation, socket.connections.value, entry.ordinal)
            }
        }
        val children = earlySubagents
        if (children != null && children.owner == owner && children.transport == validJoin() &&
            children.stored == _state.value.storedId && !closed
        ) {
            earlySubagents = null
            // A dropped observation could be newer than the roster; don't remove cards on that join.
            if (children.overflowed) subagentRosterOverflowOn = transport
            for (frame in children.frames) if (frame.sessionId == live) applyEvent(frame, owner)
        }
    } }

    /**
     * Takes a question or a withdrawal as it comes, or from [early] once a join answered: the only way
     * either changes the chat, under [lock] from the check to the change. One that came over no known
     * connection, or over one the socket is no longer on, is dropped: it neither spares a question from
     * the reconciliation of a join nor ends one. One that came over the connection the socket is on
     * now is [applied][apply] when the chat's join is over that same connection and [sessionId] is the
     * chat's live session; while the chat has no such join it waits in [early] for one.
     *
     * Each one taken gets its place among all taken, by [heardLive], once, when it first comes: a replay
     * from [early] passes that [ordinal] on rather than counting it again, so a join tells by it what
     * came before it asked. A request a join [listed] is not heard live and gets no place.
     */
    private fun observe(
        observation: Any,
        transport: Long,
        sessionId: String?,
        ordinal: Long = 0L,
        listed: Boolean = false,
        apply: (ordinal: Long) -> Unit,
    ) = synchronized(lock) {
        if (transport == 0L || transport != socket.transport.value) return@synchronized
        val heard = when {
            listed -> 0L
            ordinal != 0L -> ordinal
            else -> heardLive.incrementAndGet()
        }
        if (transport != joinedOn || liveId == null) {
            // A join lists what it answers with itself; only what came live waits for one.
            if (listed) return@synchronized
            // What came over an earlier connection can no longer be attributed: only this one's are kept.
            early.removeAll { originOf(it.observation) != transport }
            early += Heard(observation, heard, operation().owner)
            return@synchronized
        }
        if (sessionId == liveId) apply(heard)
    }

    private fun takeWithdrawal(event: GatewayEvent, ordinal: Long = 0L) =
        observe(event, event.transport, event.sessionId, ordinal) { applyObserved(event) }

    /** A withdrawal, a canonical approval request or its settlement, once it belongs to this chat. */
    private fun applyObserved(event: GatewayEvent) = when (event.type) {
        "approval.request" -> showApproval(event)
        "approval.settled" -> settleApproval(event)
        else -> withdraw(event)
    }

    private fun takeQuestion(request: ServerRequest, generation: Int, ordinal: Long = 0L, listed: Boolean = false) =
        observe(request, request.transport, request.params.string("session_id"), ordinal, listed) { heard -> showQuestion(request, generation, listed, heard) }

    private fun originOf(observation: Any): Long = when (observation) {
        is GatewayEvent -> observation.transport
        is ServerRequest -> observation.transport
        else -> 0L
    }

    /**
     * The live session is no longer known, after a lost connection or a session the server dropped:
     * no question takes an answer until the next join confirms it is still open.
     */
    private fun forgetLive(owner: WorkOwner) = publish(owner) { synchronized(lock) {
        liveId = null
        earlySubagents = null
        invalidateJoin()
    } }

    /** The join can no longer be trusted: its connection is lost. Guarded by [lock]. */
    private fun invalidateJoin() {
        joinedOn = 0L
        pendingSubagentRoster = null
        answerKeys.clear()
        resumeCursor = null
        executionGeneration = null
        unconfirm()
    }

    private fun unconfirm() = edit(flush = false) { state ->
        if (state.questions.none { it.confirmed }) state else state.copy(questions = state.questions.map { it.copy(confirmed = false) })
    }

    /** The connection of the chat's current join while the socket is still on it, or 0. */
    private fun validJoin(): Long = synchronized(lock) {
        joinedOn.takeIf { it != 0L && liveId != null && socket.transport.value == it } ?: 0L
    }

    /**
     * The answer of a join, the connection it came over, the count of [heardLive] when it was asked,
     * and the point of the local sends then: a send that entered or moved after it is newer than
     * this answer.
     */
    private class JoinAnswer(
        val answer: JsonObject,
        val asked: Long,
        val transport: Long,
        val activity: Long,
        val owner: WorkOwner,
        var boundItems: List<ChatItem>? = null,
        var boundRevision: Long? = null,
    ) {
        val running = answer.runningFlag() ?: (answer["info"] as? JsonObject)?.runningFlag()
    }

    /** Seed the authoritative prefix before current-transport deltas can be consumed. */
    private fun bindLoad(answer: JoinAnswer) = publish(answer.owner) { synchronized(lock) {
        if (!sends.protects(answer.activity)) {
            flushStreamed()
            observationBook.refreshItems(_state.value.items)
            observationBook.sealActive()
            syncObservations()
            val running = answer.running == true
            val prefix = (answer.answer["inflight"] as? JsonObject)?.string("assistant").orEmpty()
            val info = answer.answer["info"] as? JsonObject
            val liveModel = info?.string("model")
            edit { state ->
                val base = if (state.items.lastOrNull() is ChatItem.Assistant && (state.items.last() as ChatItem.Assistant).streaming) state.items.dropLast(1) else state.items
                state.copy(
                    currentObservationId = null,
                    running = running,
                    model = liveModel ?: state.model,
                    provider = if (liveModel != null) info?.string("provider") else state.provider,
                    items = if (running) base + ChatItem.Assistant("live$localNamespace:${keys.incrementAndGet()}", listOf(Part.Text(prefix)), true, time = nowSeconds()) else base,
                )
            }
        }
        liveRemoteProfile = (answer.answer["info"] as? JsonObject)?.string("profile_name")
        liveObservationTicket = operation().observationTicket ?: observationRecoveryTicket
        if (_state.value.running && observationBook.active == null) {
            val tail = _state.value.items.lastOrNull() as? ChatItem.Assistant
            if (tail != null) {
                val id = observationBook.continuation(answer.owner.profileId, session.observationServer, _state.value.storedId.orEmpty(), answer.owner.generation, tail)
                observationWrites[id] = ObservationWrite(answer.owner, liveObservationTicket)
                edit { it.copy(currentObservationId = id, observations = observationBook.snapshot()) }
                stageObservations(); persistObservations()
            }
        }
        resumeCursor = answer.answer.long("last_sequence")
        updateAdmission(answer.answer, answer.running)
        answer.answer.string("session_id")?.let { takeLive(it, answer.transport, answer.owner) }
        answer.boundItems = _state.value.items
        answer.boundRevision = currentEventRevision
        // A completion and the next start can both overtake the same running snapshot.
        val newerSend = sends.protects(answer.activity)
        val cursor = resumeCursor
        for (frame in earlyTurns.orEmpty()) {
            if (frame.sessionId != liveId || frame.transport == 0L || frame.transport != answer.transport || frame.transport != validJoin()) continue
            if (cursor != null && frame.seq != null && frame.seq <= cursor) continue
            if (frame.cancelledInQueue()) {
                admissionEvent(frame, answer.owner, null)
            } else if (frame.type == "session.info") {
                updateAdmission(frame.payload, frame.payload.runningFlag())
            } else if (!newerSend) {
                val started = frame.type == "message.start"
                if ((cursor != null && frame.seq != null) || (answer.running != null && started != _state.value.running)) {
                    applyEvent(frame, answer.owner)
                } else if (started) {
                    executionGeneration = frame.executionGeneration ?: frame.payload.long("execution_generation") ?: executionGeneration
                }
            }
        }
    } }

    /**
     * Applies the answer of a join: the live id, the turn that runs, its card and the questions the
     * server holds. Separately from [resume] so a chat that reconnects can ask at once and apply
     * once its history is on the screen, the turn streaming on top of it.
     */
    private fun adopt(joinAnswer: JoinAnswer, stored: String?, starting: Boolean, generation: Int): String = publish(joinAnswer.owner) {
        val result = joinAnswer.answer
        liveRemoteProfile = (result["info"] as? JsonObject)?.string("profile_name")
        val live = result.string("session_id") ?: error("No session_id in the answer")
        // What the answer says of the requests holds on the connection it came over, and confirms
        // nothing once the socket is on another one: the join over that one brings its own answer.
        val current = joinAnswer.transport != 0L && socket.transport.value == joinAnswer.transport
        if (current && joinAnswer.boundRevision == null) synchronized(lock) {
            resumeCursor = result.long("last_sequence")
            updateAdmission(result, joinAnswer.running)
        }
        takeLive(live, if (current) joinAnswer.transport else 0L, joinAnswer.owner)
        // A count read now may already include a connection that took the socket while this answer was
        // on its way. It is the chat's only if the socket is still on the connection the answer came
        // over, which is read after the count: the socket may change between the two reads.
        val counted = if (current) socket.connections.value else generation
        val stillCurrent = joinAnswer.transport != 0L && socket.transport.value == joinAnswer.transport
        // The connection the answer came over is the one the chat is joined to. Its count may already
        // have caught up while the answer was on its way; it is never lower than when the join asked.
        joinedGeneration.updateAndGet { maxOf(it, generation) }
        if (current && stillCurrent) joinedGeneration.updateAndGet { maxOf(it, counted) }
        // The answer came over `generation`; a connection that came meanwhile may have moved the
        // card or the turn, so that one is joined as well. A count that caught up on the answer's own
        // connection is not such a connection.
        if (!stillCurrent || (!current && socket.connections.value != generation)) rejoinPending.set(Work(joinAnswer.owner, stored, socket.transport.value, operation().observationTicket, automaticLoad = true))
        val storedId = result.string("stored_session_id") ?: stored
        if (storedId != null && readingPlace == null) {
            readingPlace = session.ReadingPlace(joinAnswer.owner, storedId)
        }
        val info = result["info"] as? JsonObject
        val serverRunning = joinAnswer.running == true
        // A join may have been asked before the user sent a message, or after the message entered
        // but before it went to the server: its idle answer is older than that send and cannot say
        // the send ended. A join asked after the send went out is newer, so its answer stands,
        // including a turn that finished while the chat was away.
        val sentAfterAsk = sends.protects(joinAnswer.activity)
        val bound = joinAnswer.boundRevision != null
        val running = if (bound) _state.value.running else starting || serverRunning || (!starting && sentAfterAsk)
        if (!bound && !starting && !serverRunning && !sentAfterAsk) {
            // The server is idle and this answer is newer than every local send: any turn the chat
            // knew of has ended, including one whose outcome was lost while disconnected.
            sends.discard(joinAnswer.activity)
        }
        // A turn under way when the chat opens goes on in its answer, with what streamed while the chat was away.
        val resumed = !bound && serverRunning && !starting
        val streamed = (result["inflight"] as? JsonObject)?.string("assistant").orEmpty()
        // A completed copy is immutable. A later authorized resume observes a new continuation,
        // without asserting that it is the same persisted turn as that copy or the canonical row.
        val archivedResume = resumed && observationBook.snapshot().any { it.id == observationBook.active && it.completed }
        if (archivedResume) observationBook.sealActive()
        val adoptedModel = info?.string("model")
        val adoptedProvider = if (adoptedModel != null) info?.string("provider") else null
        edit {
            it.copy(
                storedId = storedId ?: it.storedId,
                running = running,
                model = if (bound) it.model else adoptedModel ?: it.model,
                provider = if (bound) it.provider else if (adoptedModel != null) adoptedProvider else it.provider,
                items = if (resumed) {
                    val opened = resumeTurn(it.items, streamed, keyOf = { "live$localNamespace:${keys.incrementAndGet()}" })
                    val tail = opened.lastOrNull() as? ChatItem.Assistant
                    if (archivedResume && tail != null) opened.dropLast(1) + tail.copy(key = "live$localNamespace:${keys.incrementAndGet()}") else opened
                } else it.items,
            )
        }
        if (!bound) {
            liveObservationTicket = operation().observationTicket ?: observationRecoveryTicket
            synchronized(lock) {
                if (resumed && observationBook.active == null) {
                    val tail = _state.value.items.lastOrNull() as? ChatItem.Assistant
                    if (tail != null) {
                        val id = observationBook.continuation(joinAnswer.owner.profileId, session.observationServer, _state.value.storedId.orEmpty(), joinAnswer.owner.generation, tail)
                        observationWrites[id] = ObservationWrite(joinAnswer.owner, liveObservationTicket)
                        edit { it.copy(currentObservationId = id, observations = observationBook.snapshot()) }
                        stageObservations(); persistObservations()
                    }
                }
            }
        }
        if (stored == null && storedId != null) onSessionCreated(storedId)
        if (storedId != null) onLive(live, storedId, _state.value.title)
        // A stop pressed before this join named the session goes out now, over the work of the join.
        val stoppedWhileJoining = synchronized(lock) { stopPending.also { if (it) stopPending = false } }
        if (stoppedWhileJoining) launchOwned(captureWork(joinAnswer.owner, liveObservationTicket)) { interrupt(live) }
        // A card left open while the chat was away comes back with the server's deadline; one the
        // server no longer has open ended while the socket was down and takes no answers.
        val pending = connectionOf(result["pending_connection"] as? JsonObject)
        edit { state -> state.copy(connections = state.connections.map { if (it.settled || it.opId == pending?.opId) it else it.copy(settled = true) }) }
        pending?.let(::showConnection)
        if (current && stillCurrent) {
            // Canonical prompts ride in `prompts`, beside the legacy `open_requests`; the same prompt
            // can appear in both when a canonical adapter projects it into `open_requests`.
            val canonical = (result["prompts"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
            val canonicalApprovals = canonical.filter { it.string("kind") == "approval" && it.string("prompt_id") != null }
            val canonicalIds = canonicalApprovals.mapNotNull { it.string("prompt_id") }.toSet()
            val listed = HashSet<String>(canonicalIds)
            (result["open_requests"] as? JsonArray)?.forEach { request ->
                val obj = request as? JsonObject ?: return@forEach
                val id = obj.string("id") ?: return@forEach
                // The canonical prompt below opens this one; a second synthetic legacy request would
                // take the wrong answer path.
                if (id in canonicalIds) return@forEach
                listed += id
                // Listed by this join's answer: it came over the connection of that answer.
                onRequest(ServerRequest(id, obj.string("method").orEmpty(), obj["params"] as? JsonObject ?: JsonObject(emptyMap()), joinAnswer.transport), generation, listed = true)
            }
            canonicalApprovals.forEach { row ->
                showApproval(GatewayEvent("approval.request", live, null, row, transport = joinAnswer.transport))
            }
            closeUnlisted(listed, joinAnswer.asked)
            withdrawPrompt(listed, joinAnswer.transport)
            synchronized(lock) {
                if (!starting && joinAnswer.running == false && !sentAfterAsk && !_state.value.running &&
                    !stoppedWhileJoining && !stopping &&
                    (!bound || joinAnswer.boundRevision == currentEventRevision)
                ) {
                    // A complete turn can pass while offline, including its message.start.
                    if (current && stillCurrent && !canonicalGateway) {
                        session.legacyAdmission(joinAnswer.owner, live).resumedIdle()
                    }
                    awaitingStart = false
                    sends.discard(joinAnswer.activity)
                }
            }
        }
        live
    } ?: throw IOException("Retired chat operation")

    /** Runs [block] on the live session; a session the server dropped is joined again once. */
    @Volatile internal var beforeLiveRecovery: (suspend () -> Unit)? = null

    private suspend fun <T> withLive(
        starting: Boolean = false, recover: Boolean = true, hasPhoto: Boolean = false, block: suspend (String) -> T,
    ): T {
        val origin = operation()
        val live = ensureLive(starting)
        val on = origin.transport.get()
        suspend fun invoke(id: String): T = if (starting) withPictureStaging(id, hasPhoto, block) else block(id)
        return try { invoke(live) } catch (error: RpcException) {
            if (!error.sessionGone()) throw error
            beforeLiveRecovery?.invoke()
            val forgotten = publish(origin.owner) {
                synchronized(lock) {
                    if (liveOwner != origin.owner || liveId != live || joinedOn != on) false
                    else { liveId = null; invalidateJoin(); true }
                }
            } == true
            if (!forgotten) throw IOException("Retired live binding", error)
            if (!recover) throw error // Only the next explicit Send may use a fresh binding.
            invoke(ensureLive(starting))
        }
    }

    fun send(text: String, attachments: List<LocalAttachment>, fromComposer: Boolean = false): Boolean {
        // A recognized control command never enters the prompt path; attachments keep it a prompt.
        val command = if (attachments.isEmpty()) SlashCommands.parse(text) else null
        if (command != null) {
            var handled = false
            withRoot(publicAction = "command") { origin -> dispatchCommand(origin, command); handled = true }
            return handled
        }
        return submitPrompt(text, text, attachments, fromComposer = fromComposer)
    }

    /** The ordinary prompt path; [sent] is what the server takes when it differs from the shown [text]. */
    private fun submitPrompt(text: String, sent: String, attachments: List<LocalAttachment>, fromComposer: Boolean = false): Boolean {
        var start: (() -> Unit)? = null
        val hasPhoto = attachments.any { it.image }
        withRoot(publicAction = "send") { origin ->
            if (text.isBlank() && attachments.isEmpty()) return@withRoot
            if (attachments.count { it.image } > 10) {
                edit { it.copy(error = strings.get(R.string.error_too_many_images)) }
                return@withRoot
            }
            if (!canonicalGateway && hasPhoto) {
                val admission = liveId?.let { session.legacyAdmission(origin.owner, it) }
                val submitting = lastSubmission?.let { it.first == origin.owner && !it.second.isCompleted } == true
                if (submitting || admission?.staging?.isLocked == true || admission?.awaitingPickup() == true) {
                    // Refuse before publishing the send, while the composer still owns the photo.
                    edit { it.copy(error = strings.get(R.string.error_picture_wait_start)) }
                    return@withRoot
                }
            }
            val sendId = sends.begin()
            val key = "local$localNamespace:${keys.incrementAndGet()}"
            val shown = attachments.map { Attachment(it.name, it.name, it.image) }
            val submissionId = if (fromComposer) UUID.randomUUID().toString() else null
            val standalone = fromComposer && (_state.value.running || (_state.value.items.lastOrNull() as? ChatItem.Assistant)?.streaming == true)
            val localUser = ChatItem.User(key, text, shown, delivery = Delivery.SENDING, time = nowSeconds(), submissionId = submissionId)
            if (!standalone) edit { it.copy(items = it.items + localUser, running = true, error = null) }
            observationBook.active?.let { id -> observationWrites[id]?.let { if (!session.observations.valid(it.ticket, _state.value.storedId.orEmpty())) observationBook.sealActive() } }
            val observationId = observationBook.begin(origin.owner.profileId, session.observationServer, _state.value.storedId.orEmpty(), origin.owner.generation, localUser,
                attachments.map {
                    if (it.image) ObservationFile(it.name, it.mime, "", key, external = true, image = ObservationImage(it.bytes))
                    else ObservationFile(it.name, it.mime, Base64.getEncoder().encodeToString(it.bytes), key)
                },
                if (standalone) correctionPoint(current.items) else null)
            observationWrites.getOrPut(observationId) { ObservationWrite(origin.owner, checkNotNull(origin.observationTicket)) }
            stageObservations()
            edit { it.copy(observations = observationBook.snapshot(), currentObservationId = if (standalone) it.currentObservationId else observationId, error = null) }
            if (!standalone) awaitingStart = true
            // The root's synchronous publication is complete before a service/caller callback runs.
            // In particular, no short authority monitor is held while it waits for a real join.
            start = submit@{
                if (closed || !publicationEligible(origin)) { sends.finish(sendId); return@submit }
                val hold = if (standalone) TurnHold.NONE else onTurnStart()
                // Serialize attachment staging and admission only, never wait for the assistant turn.
                val previous = lastSubmission?.takeIf { fromComposer && it.first == origin.owner }?.second
                val started = System.currentTimeMillis()
                publish(origin.owner) { if (publicationEligible(origin)) sentAt = started }
                val submit = launchOwned(origin, start = kotlinx.coroutines.CoroutineStart.LAZY) {
                    // The prompt may have reached the server even when its answer does not come back: an
                    // unknown outcome is reported, never retried on its own, and the message stays visible.
                    var submitted = false
                    try {
                        previous?.join()
                        synchronized(lock) { persistObservations() }
                        // A message sent before the socket is up says so instead of waiting in silence.
                        if (socket.state.value != SocketState.READY) edit { it.copy(connecting = true) }
                        try {
                            awaitSocket()
                        } finally {
                            edit { it.copy(connecting = false) }
                        }
                        val socketMillis = System.currentTimeMillis() - started
                        withLive(starting = true, recover = !fromComposer, hasPhoto = hasPhoto) { live ->
                            val sessionMillis = System.currentTimeMillis() - started
                            hold.live(live)
                            val images = mutableListOf<JsonObject>()
                            // Explicit staging prevents a failed upload from attaching to a later prompt.
                            if (canonicalGateway && hasPhoto) rpc("runtime.describe")
                            val refs = attachments.mapNotNull { attach(live, it, images) }
                            // The words first: the server titles the chat by the start of its first message.
                            val prompt = buildString {
                                append(sent.ifBlank { if (attachments.all { it.image }) strings.get(R.string.chat_describe_image) else strings.get(R.string.chat_look_files) })
                                if (refs.isNotEmpty()) append("\n").append(refs.joinToString("\n"))
                            }
                            publish(origin.owner) { synchronized(lock) { observationBook.moveSession(observationId, _state.value.storedId.orEmpty()); stageObservations() } }
                            synchronized(lock) { persistObservations() }
                            val proofOrigin = ReceiptOrigin(origin.owner.profileId, origin.owner.generation, live, operation().transport.get(), liveRemoteProfile)
                            val correction = if (fromComposer && attachments.isEmpty()) busyCorrection(live, prompt) else null
                            sends.submitted(sendId)
                            submitted = true
                            val ack = trackLegacyStart(live) { submitPromptRpc(live, prompt, submissionId, correction, images) }
                            val delivery = receiptDelivery(ack)
                            if (delivery == Delivery.FAILED || delivery == Delivery.UNKNOWN || delivery == Delivery.CANCELLED) {
                                hold.release()
                                val message = when (delivery) {
                                    Delivery.UNKNOWN -> R.string.error_send_unknown
                                    Delivery.CANCELLED -> R.string.chat_delivery_cancelled
                                    else -> R.string.error_send_failed
                                }
                                failDelivery(sendId, observationId, key, delivery, strings.get(message))
                                return@withLive
                            }
                            publish(origin.owner) { synchronized(lock) {
                                observationBook.bind(observationId, key, proofOrigin, prompt, ack)
                                markDelivery(key, delivery)
                                (ack as? JsonObject)?.string("admission_id")?.let { id ->
                                    applyAdmission(proofOrigin, id)
                                }
                            } }
                            if (delivery == Delivery.REDIRECTED || delivery == Delivery.STEERED || delivery == Delivery.QUEUED) {
                                sends.finish(sendId)
                                hold.release()
                                if (!standalone) awaitingStart = false
                            } else hold.submitted()
                            Log.i(
                                TIMING_TAG,
                                "Sent: socket ready after $socketMillis ms, session after $sessionMillis ms, " +
                                    "prompt accepted after ${System.currentTimeMillis() - started} ms",
                            )
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException && e !is TimeoutCancellationException) throw e
                        hold.release()
                        Log.w(TAG, "Send failed", e)
                        val delivery = deliveryFor(e, submitted)
                        val error = if (delivery == Delivery.UNKNOWN) strings.get(R.string.error_send_unknown) else e.message ?: strings.get(R.string.error_send_failed)
                        failDelivery(sendId, observationId, key, delivery, error)
                    }
                }
                lastSubmission = origin.owner to submit
                submit.invokeOnCompletion { cause ->
                    if (cause != null) {
                        hold.release()
                        sends.finish(sendId)
                    }
                }
                submit.start()
            }
        }
        start?.invoke() ?: return false
        return true
    }

    private suspend fun busyCorrection(live: String, prompt: String): Pair<String, JsonObject>? {
        if (!canonicalGateway) return null
        if (synchronized(lock) { executionGeneration == null }) return null
        val config = rpc("config.get", buildJsonObject { put("session_id", live); put("key", "busy") }) as? JsonObject
        val method = when (config?.string("value")) {
            "interrupt" -> "session.redirect"
            "steer" -> "session.steer"
            else -> return null
        }
        val generation = synchronized(lock) {
            if (liveId != live || validJoin() != operation().transport.get()) throw IOException("Retired live binding")
            executionGeneration
        } ?: return null
        return method to buildJsonObject {
            put("session_id", live); put("text", prompt); put("execution_generation", generation)
        }
    }

    private fun receiptDelivery(ack: JsonElement): Delivery {
        val receipt = ack as? JsonObject ?: return Delivery.UNKNOWN
        return when (receipt.string("status")) {
            "queued" -> Delivery.QUEUED
            "redirected" -> Delivery.REDIRECTED
            "steered" -> Delivery.STEERED
            "started" -> Delivery.STARTED
            "streaming" -> Delivery.SENT
            "rejected", "failed", "refused" -> Delivery.FAILED
            "terminal" -> when (receipt.string("outcome")) {
                "cancelled" -> Delivery.CANCELLED
                "failed", "error" -> Delivery.FAILED
                "steered" -> Delivery.STEERED
                "completed", "interrupted" -> Delivery.SENT
                else -> Delivery.UNKNOWN
            }
            "accepted", "sent" -> Delivery.SENT
            null -> if (!canonicalGateway && receipt.isEmpty()) Delivery.SENT else Delivery.UNKNOWN
            else -> Delivery.UNKNOWN
        }
    }

    private suspend fun submitPromptRpc(
        live: String, prompt: String, submissionId: String?, correction: Pair<String, JsonObject>?, images: List<JsonObject>,
    ): JsonElement {
        if (correction != null) {
            // A bare rejection can follow delivery. Fall through only with proof of non-delivery.
            try {
                val result = rpc(correction.first, correction.second) as? JsonObject ?: return JsonNull
                // A queued steer is buffered by the active turn, not a prompt admission.
                if (correction.first == "session.steer" && result.string("status") == "queued") {
                    return buildJsonObject { put("status", "steered") }
                }
                if (result.string("status") != "rejected") return result
                if (result["delivered"] != JsonPrimitive(false)) return JsonNull
            } catch (error: RpcException) {
                val reason = (error.data as? JsonObject)?.string("reason")
                if (reason !in setOf("execution_not_ready", "stale_generation", "unsupported_control")) throw error
            }
        }
        val params = buildJsonObject {
            put("session_id", live)
            put("text", prompt)
            if (images.isNotEmpty()) put("attachments", JsonArray(images))
        }
        if (submissionId == null) return rpc("prompt.submit", params)

        val withId = JsonObject(params + ("submission_id" to JsonPrimitive(submissionId)))
        return try {
            rpc("prompt.submit", withId)
        } catch (error: RpcException) {
            // The legacy Dashboard validates extras before entering the handler. Only that
            // refusal proves the turn was not admitted. Keep the same session and transport.
            val explanation = error.message?.substringBefore(" — ")
            if (canonicalGateway || error.code != 4000 || explanation != "invalid params for prompt.submit: submission_id: Extra inputs are not permitted") throw error
            rpc("prompt.submit", params)
        }
    }

    /**
     * Runs a recognized command on its own path: the result is a command card in this conversation,
     * never an assistant turn and never a recovery observation. The server still decides permission
     * and busy policy; a refusal is shown, not retried as a prompt.
     */
    private fun dispatchCommand(origin: Work, input: SlashInput) {
        val key = "cmd$localNamespace:${keys.incrementAndGet()}"
        edit { it.copy(items = it.items + ChatItem.Command(key, input.name, input.arg, "", CommandState.PENDING, nowSeconds()), error = null) }
        launchOwned(origin) {
            try {
                when (SlashCommands.route(input)) {
                    CommandRoute.RESTART -> restartGateway(key)
                    CommandRoute.STOP -> {
                        val live = liveId
                        if (live != null) rpc("session.interrupt", buildJsonObject { put("session_id", live) })
                        commandResult(key, CommandState.OK, strings.get(R.string.chat_command_stopped))
                    }
                    CommandRoute.NEW_CHAT -> {
                        commandResult(key, CommandState.OK, strings.get(R.string.chat_command_new))
                        commandUi?.invoke("new")
                    }
                    CommandRoute.MODEL_PICKER -> {
                        commandResult(key, CommandState.OK, strings.get(R.string.chat_command_model))
                        commandUi?.invoke("models")
                    }
                    CommandRoute.SERVER_EXEC -> serverCommand(key, input)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (refusal: RpcException) {
                commandResult(key, CommandState.REFUSED, refusal.message ?: "Command refused")
            } catch (error: Exception) {
                commandResult(key, CommandState.FAILED, error.message ?: "Command failed")
            }
        }
    }

    /** The dashboard's reviewed command path; a send/skill directive submits the prompt the server built. */
    private suspend fun serverCommand(key: String, input: SlashInput) {
        awaitSocket()
        val live = liveId ?: ensureLive()
        val answer = rpc("slash.exec", buildJsonObject { put("session_id", live); put("command", input.typed) }) as? JsonObject
            ?: error("Unexpected slash.exec answer")
        when (answer.string("type")) {
            "send", "skill" -> {
                val message = answer.string("message").orEmpty()
                val display = answer.string("display") ?: input.typed
                commandResult(key, CommandState.OK, answer.string("notice").orEmpty())
                // The built prompt may itself start with a slash (a skill): it goes straight to the
                // prompt path, never through command parsing again.
                if (message.isNotBlank()) submitPrompt(display, message, emptyList())
            }
            else -> commandResult(key, CommandState.OK, answer.string("output").orEmpty())
        }
    }

    /**
     * The in-chat /restart: the dashboard admin route, which is the force restart (the graceful
     * drain is messaging-only). Acknowledge, expect the disconnect, reconnect and confirm the
     * gateway is running again. A lost acknowledgement is an unknown outcome: the request is never
     * repeated blindly — the server coalesces restarts, and the user is told to check first.
     */
    private suspend fun restartGateway(key: String) {
        commandResult(key, CommandState.PENDING, strings.get(R.string.chat_command_restarting))
        val admin = session.admin
        try {
            admin.gateway("restart")
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (refused: org.evsyukov.hermes.data.remote.HermesException) {
            commandResult(key, CommandState.REFUSED, refused.message ?: "Restart refused")
            return
        } catch (lost: IOException) {
            Log.w(TAG, "Restart acknowledgement lost; confirming without resubmitting", lost)
        }
        val back = try {
            withTimeout(120_000) {
                // Watch for the drop, but do not block the confirmation on catching its moment: a
                // coalesced or fast restart may be back before the watch starts.
                val dropped = withTimeoutOrNull(3_000) { socket.state.first { it != SocketState.READY } } != null
                socket.state.first { it == SocketState.READY }
                while (admin.status().bool("gateway_running") != true) delay(500)
                dropped
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            Log.w(TAG, "Restart not confirmed", error)
            null
        }
        // The command spans the reconnect: its result belongs to the chat on the connection now carrying it.
        operation().transport.set(socket.transport.value)
        when (back) {
            true -> commandResult(key, CommandState.OK, strings.get(R.string.chat_command_restarted))
            false -> commandResult(key, CommandState.OK, strings.get(R.string.chat_command_restart_requested))
            null -> commandResult(key, CommandState.FAILED, strings.get(R.string.chat_command_restart_unconfirmed))
        }
    }

    private fun commandResult(key: String, state: CommandState, output: String) {
        edit { current -> current.copy(items = current.items.map { item ->
            if (item is ChatItem.Command && item.key == key) item.copy(state = state, output = output) else item
        }) }
    }


    /**
     * Whether the server may have taken the prompt: an answer that never came (a timeout or a lost
     * connection) after the submit went out is unknown; a refusal or a failure before it is sent.
     */
    private fun deliveryFor(e: Exception, submitted: Boolean): Delivery =
        when {
            !submitted -> Delivery.FAILED
            // Publishing the pending row can fail after the server committed the admission.
            e is RpcException && (e.code == -32603 || (e.data as? JsonObject)?.string("reason") in
                setOf("SESSION_OWNER_UNCONFIRMED", "storage_unavailable", "internal_error")) -> Delivery.UNKNOWN
            e is RpcException -> Delivery.FAILED
            e is IOException || e is TimeoutCancellationException -> Delivery.UNKNOWN
            else -> Delivery.FAILED
        }

    private fun admissionEvent(event: GatewayEvent, owner: WorkOwner, answer: String?) {
        val id = event.admissionId?.takeIf { it.isNotBlank() } ?: return
        val origin = ReceiptOrigin(owner.profileId, owner.generation, event.sessionId ?: return, event.transport, liveRemoteProfile)
        answerKeys[origin to id] = answer
        // shortcut: retain recent events only, revisit if receipts lag by many turns.
        if (answerKeys.size > 64) answerKeys.remove(answerKeys.keys.first())
        applyAdmission(origin, id)
    }

    /** Called under lock after either side of the event/receipt pair arrives. */
    private fun applyAdmission(origin: ReceiptOrigin, id: String) {
        if (origin.live != liveId || origin.transport != validJoin() || (origin to id) !in answerKeys) return
        val user = observationBook.admittedUser(origin, id) ?: return
        val answer = answerKeys.remove(origin to id)
        val delivery = if (answer == null) Delivery.CANCELLED else Delivery.STARTED
        observationBook.delivery(user.key, delivery)
        edit { state ->
            val items = state.items
            val index = items.indexOfFirst { it.key == answer }
            val updated = user.copy(delivery = delivery)
            state.copy(items = when {
                items.any { it.key == user.key } -> items.map { if (it.key == user.key) updated else it }
                index >= 0 -> items.toMutableList().apply { add(index, updated) }
                else -> items
            }, pending = state.pending.filterNot { it.submissionId == user.submissionId })
        }
        syncObservations()
    }

    private fun markDelivery(key: String, delivery: Delivery) {
        edit { state -> state.copy(items = state.items.map { item -> if (item is ChatItem.User && item.key == key) item.copy(delivery = delivery) else item }) }
        publish(operation().owner) { synchronized(lock) { observationBook.delivery(key, delivery); syncObservations() } }
    }

    private fun failDelivery(sendId: Long, observationId: String, key: String, delivery: Delivery, error: String) {
        sends.finish(sendId)
        val origin = operation()
        session.publish(origin.owner) { synchronized(lock) {
            if (!holds(origin.owner) || !observationProducerEligible(origin)) return@synchronized
            if (!publicationEligible(origin)) {
                // A rejoin can beat the old waiter. Settle only its local row, never the new turn.
                val writer = observationWrites[observationId] ?: return@synchronized
                if (writer.owner != origin.owner || !session.observations.valid(writer.ticket, _state.value.storedId.orEmpty())) return@synchronized
                observationBook.delivery(key, delivery)
                editNow(false) { state -> state.copy(
                    items = state.items.map { if (it is ChatItem.User && it.key == key) it.copy(delivery = delivery) else it },
                    observations = observationBook.snapshot(),
                ) }
                stageObservations()
                persistObservations()
                return@synchronized
            }
            if (observationBook.snapshot().any { it.id == observationId && it.standalone }) {
                observationBook.delivery(key, delivery)
                observationBook.failed(observationId, emptyList(), error)
                syncObservations()
                return@synchronized
            }
            // A START may already have given the stream to another admission on this same socket.
            if (!awaitingStart && _state.value.running) {
                markDelivery(key, delivery)
                return@synchronized
            }
            awaitingStart = false
            stopPending = false
            edit { state -> state.copy(
                items = state.items.map { if (it is ChatItem.User && it.key == key) it.copy(delivery = delivery) else it },
                running = false,
                error = error,
            ) }
            observationBook.failed(observationId, _state.value.items, error)
            syncObservations()
        } }
    }

    private suspend fun trackLegacyStart(live: String, submit: suspend () -> JsonElement): JsonElement {
        if (canonicalGateway) return submit()
        val admission = session.legacyAdmission(operation().owner, live)
        admission.submitting() // START may overtake the receipt.
        try {
            val ack = submit()
            when (receiptDelivery(ack)) {
                Delivery.QUEUED -> admission.queued()
                Delivery.REDIRECTED, Delivery.STEERED, Delivery.FAILED, Delivery.CANCELLED -> admission.release()
                else -> Unit
            }
            return ack
        } catch (error: RpcException) {
            if (deliveryFor(error, submitted = true) == Delivery.FAILED) admission.release()
            throw error
        }
    }

    private suspend fun <T> withPictureStaging(live: String, hasPhoto: Boolean = false, submit: suspend (String) -> T): T {
        if (canonicalGateway) return submit(live)
        // A reopened controller must not detach or consume another controller's in-flight pictures.
        val admission = session.legacyAdmission(operation().owner, live)
        return admission.staging.withLock {
            if (hasPhoto && admission.awaitingPickup()) throw IOException(strings.get(R.string.error_picture_wait_start))
            if (live in session.unconfirmedPictures) throw IOException(strings.get(R.string.error_picture_unconfirmed))
            for (picture in session.stagedPictures.filter { it.first == live }) {
                // A streaming ACK can precede the worker taking the picture. Detach is idempotent.
                val result = rpc("image.detach", buildJsonObject { put("session_id", live); put("path", picture.second) })
                session.stagedPictures.remove(picture)
                if ((result as? JsonObject)?.bool("detached") == true) {
                    edit { it.copy(error = strings.get(R.string.error_picture_unclaimed)) }
                }
            }
            submit(live)
        }
    }

    /** Canonical pictures are explicit; legacy pictures must be claimed by the matching submit. */
    private suspend fun attach(live: String, file: LocalAttachment, images: MutableList<JsonObject>): String? {
        val base64 = Base64.getEncoder().encodeToString(file.bytes)
        return if (file.image) {
            val legacy = !canonicalGateway
            // Without a returned path we cannot detach an image that may already be staged.
            if (legacy && !session.unconfirmedPictures.add(live)) throw IOException(strings.get(R.string.error_picture_unconfirmed))
            val result = try {
                rpc(
                    "image.attach_bytes",
                    buildJsonObject {
                        put("session_id", live)
                        put("content_base64", base64)
                        put("filename", file.name)
                    },
                    timeoutMillis = 120_000,
                ) as? JsonObject
            } catch (error: RpcException) {
                if (legacy && error.code in setOf(4001, 4015, 4016)) session.unconfirmedPictures.remove(live)
                throw error
            }
            val path = requireNotNull(result?.string("path")?.takeIf { it.isNotBlank() })
            if (!legacy) images += buildJsonObject {
                put("path", path)
                put("mime", requireNotNull(result?.string("mime")))
            } else {
                session.stagedPictures.add(live to path)
                session.unconfirmedPictures.remove(live)
            }
            null
        } else {
            val result = rpc(
                "file.attach",
                buildJsonObject {
                    put("session_id", live)
                    put("data_url", "data:${file.mime ?: "application/octet-stream"};base64,$base64")
                    put("name", file.name)
                },
                timeoutMillis = 120_000,
            ) as? JsonObject
            requireNotNull(result?.string("ref_text")?.takeIf { it.isNotBlank() })
        }
    }

    fun stop() = withRoot { origin ->
        val live = synchronized(lock) {
            if (stopping) return@withRoot
            stopping = true
            liveId
        }
        launchOwned(origin) {
            if (live == null) {
                // The join that names the session sends the interrupt.
                synchronized(lock) { stopPending = true }
            } else {
                interrupt(live)
            }
            awaitingStart = false
            sends.stopAll()
            edit { state ->
                val items = closeOpen(state.items, interrupted = true)
                if (items !== state.items) stoppedAnswerKey = (items.last() as ChatItem.Assistant).key
                state.copy(items = items, running = false, prompt = null)
            }
        }.invokeOnCompletion {
            synchronized(lock) { stopping = false }
        }
    }

    /** Interrupts the live turn; a refusal is reported on the chat. */
    private suspend fun interrupt(live: String) {
        try {
            rpc("session.interrupt", buildJsonObject { put("session_id", live) })
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            edit { it.copy(error = e.message) }
        }
    }

    /** Asks for the last answer again: the server drops the last turn and the same text goes again. */
    fun regenerate() = rewriteLast(null)

    /** Replaces the last user message with [text] and answers it anew. */
    fun editLast(text: String) = rewriteLast(text)

    private fun rewriteLast(replacement: String?) = withRoot(publicAction = "rewrite") { origin ->
        val users = current.items.filterIsInstance<ChatItem.User>()
        val lastUser = users.lastOrNull() ?: return@withRoot
        val rowId = lastUser.rowId ?: observationBook.snapshot().asSequence()
            .filter { it.generation == origin.owner.generation && it.session == origin.chat }
            .flatMap { it.bindings }.singleOrNull { it.key == lastUser.key && it.admissible }?.userRow
        val anchor = users.indexOfLast { it.rowId != null }
        // Earlier refusals never reached storage. Keep the target and any uncertain deliveries.
        val localPrompts = users.drop(anchor + 1)
            .filterNot { it.delivery == Delivery.FAILED && it.key != lastUser.key }
            .map { it.sent }
        val sendId = sends.begin()
        val again = lastUser.rewritten(replacement, "local$localNamespace:${keys.incrementAndGet()}").copy(rowId = null, delivery = Delivery.SENDING, time = nowSeconds())
        val text = again.sent
        val oldFiles = observationBook.snapshot().filter { row ->
            val writer = observationWrites[row.id]
            writer != null && writer.owner == origin.owner && session.observations.valid(writer.ticket, row.session)
        }.flatMap { it.files }.filter { it.userKey == lastUser.key }.map { it.copy(userKey = again.key) }
        observationBook.active?.let { id -> observationWrites[id]?.let { if (!session.observations.valid(it.ticket, _state.value.storedId.orEmpty())) observationBook.sealActive() } }
            val observationId = observationBook.begin(origin.owner.profileId, session.observationServer, _state.value.storedId.orEmpty(), origin.owner.generation, again, oldFiles)
        observationWrites[observationId] = ObservationWrite(origin.owner, checkNotNull(origin.observationTicket))
        stageObservations()
        edit { it.copy(observations = observationBook.snapshot(), currentObservationId = observationId) }
        var hold: TurnHold? = null
        launchOwned(origin) {
            var submitted = false
            try {
                synchronized(lock) { persistObservations() }
                withPictureStaging(ensureLive()) { live ->
                    if (_state.value.running) rpc("session.interrupt", buildJsonObject { put("session_id", live) })
                    val historyScope = origin.chat?.let { session.historyScope(origin.owner, it) }
                    rpc("session.undo", buildJsonObject { put("session_id", live); put("intent", "retry") })
                    invalidateEarlier()
                    if (origin.chat != null && historyScope != null) withContext(NonCancellable) {
                        session.undoHistory(origin.owner, origin.chat, rowId, users.getOrNull(anchor)?.rowId, localPrompts, historyScope) { next ->
                            val previous = readingPlace
                            if (previous?.scope == historyScope && previous.owner == origin.owner) readingPlace = next
                        }
                    }
                    val index = current.items.indexOfLast { it is ChatItem.User }
                    val kept = if (index >= 0) current.items.subList(0, index) else current.items
                    edit { it.copy(items = kept + again, storedHistory = kept, earlierLoading = false, running = true, error = null) }
                    awaitingStart = true
                    hold = onTurnStart().also { it.live(live) }
                    sends.submitted(sendId)
                    submitted = true
                    val proofOrigin = ReceiptOrigin(origin.owner.profileId, origin.owner.generation, live, operation().transport.get(), liveRemoteProfile)
                    val ack = trackLegacyStart(live) {
                        rpc("prompt.submit", buildJsonObject { put("session_id", live); put("text", text) })
                    }
                    publish(origin.owner) { synchronized(lock) { observationBook.bind(observationId, again.key, proofOrigin, text, ack); syncObservations() } }
                    markDelivery(again.key, Delivery.SENT)
                    hold?.submitted()
                }
            } catch (e: Exception) {
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                hold?.release()
                val delivery = deliveryFor(e, submitted)
                val error = if (delivery == Delivery.UNKNOWN) strings.get(R.string.error_send_unknown) else e.message ?: strings.get(R.string.error_failed)
                failDelivery(sendId, observationId, again.key, delivery, error)
            }
        }.invokeOnCompletion { cause ->
            if (cause != null) {
                hold?.release()
                sends.finish(sendId)
            }
        }
    }

    fun rename(title: String) = withRoot { origin ->
        val id = _state.value.storedId ?: return@withRoot
        recordContinuation(launchOwned(origin) {
            var httpFailed = false
            try {
                // A rename touches no pin.
                ChatMutations(apiForWork(), socket, liveOf = { stored -> liveId.takeIf { stored == id } }, pinLocally = { _, _ -> }, owner = origin.owner, wanted = { holds(origin.owner) && !closed }, transport = origin.transport.get())
                    .rename(id, title) { httpFailed = true }
                edit { it.copy(title = title) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (httpFailed) {
                    currentCoroutineContext().ensureActive()
                    // A REST failure belongs to the user's action, not the socket it started beside.
                    session.publish(origin.owner) { synchronized(lock) {
                        if (!closed && holds(origin.owner) && _state.value.storedId == id) {
                            editNow(flush = false) { it.copy(error = e.message) }
                        }
                    } }
                } else edit { it.copy(error = e.message) }
            }
        })
    }

    fun dismissError() = edit { when {
        it.error != null -> it.copy(error = null)
        it.historyError != null -> it.copy(historyError = null)
        else -> it.copy(resumeError = null)
    } }

    /** Switches the model of this chat; a running turn finishes on the old one. */
    fun chooseModel(provider: String, model: String, confirmed: Boolean = false) = withRoot { origin ->
        edit { it.copy(modelConfirm = null) }
        if (liveId == null && _state.value.storedId == null) {
            draftModel = provider to model
            edit { it.copy(model = model, provider = provider, modelPending = false) }
            // The draft session was built for the model before; a new one is created with the pick.
            jobs += launchOwned(origin) { renewDraft() }
            return@withRoot
        }
        launchOwned(origin) {
            try {
                val result = withLive { live ->
                    rpc(
                        "config.set",
                        buildJsonObject {
                            put("session_id", live)
                            put("key", "model")
                            put("value", "$model --provider $provider")
                            if (confirmed) put("confirm_expensive_model", true)
                        },
                    ) as? JsonObject
                }
                if (result?.bool("confirm_required") == true) {
                    edit { it.copy(modelConfirm = Triple(provider, model, result.string("confirm_message") ?: strings.get(R.string.chat_model_expensive))) }
                } else {
                    // A turn already runs: the server switches at the next turn, so the pick is shown
                    // with that caveat instead of claiming the running turn already uses it.
                    edit {
                        it.copy(
                            model = model,
                            provider = provider,
                            modelPending = result?.bool("deferred") == true,
                            error = result?.string("warning")?.takeIf { w -> w.isNotBlank() },
                        )
                    }
                }
            } catch (e: Exception) {
                edit { it.copy(error = e.message) }
            }
        }
    }

    fun dismissModelConfirm() = edit { it.copy(modelConfirm = null) }

    /**
     * Answers the approval the user actually tapped. [rendered] is the Prompt the sheet drew: a tap
     * whose card was replaced (another prompt, a newer generation, or a rejoin) sends nothing. A
     * legacy request takes the JSON-RPC answer with the same id; a canonical `approval.request`
     * takes `approval.respond` with exactly its session, execution generation and prompt id, over
     * the connection that carries its join. The card stays until the server answers that call.
     */
    fun answerApproval(choice: String) {
        (_state.value.prompt as? Prompt.Approval)?.let { answerApproval(it, choice) }
    }

    fun answerApproval(rendered: Prompt.Approval, choice: String) = withRoot(liveOwner ?: lastLoadOwner ?: initialWork.owner) { origin ->
        val prompt = _state.value.prompt as? Prompt.Approval ?: return@withRoot
        if (!samePrompt(prompt, rendered)) return@withRoot
        val canonical = rendered.canonical
        if (canonical == null) {
            respond(origin, rendered.request.id, buildJsonObject { put("choice", choice) })
            edit { if (samePrompt(it.prompt, rendered)) it.afterPromptCleared() else it }
            return@withRoot
        }
        if (choice !in rendered.choices) return@withRoot
        val on = rendered.request.transport
        if (on == 0L || on != socket.transport.value || validJoin() != on) {
            edit(flush = false) { it.copy(error = strings.get(R.string.chat_question_offline)) }
            return@withRoot
        }
        val key = approvalKey(canonical.sessionId, canonical.promptId)
        val attempt = canonical.generation to on
        val accepted = synchronized(lock) {
            if (!samePrompt(_state.value.prompt, rendered) || answeringApprovals[key] == attempt) false
            else { answeringApprovals[key] = attempt; true }
        }
        if (!accepted) return@withRoot
        launchOwned(origin) {
            try {
                rpc(
                    "approval.respond",
                    buildJsonObject {
                        put("session_id", canonical.sessionId)
                        put("execution_generation", canonical.generation)
                        put("prompt_id", canonical.promptId)
                        put("choice", choice)
                    },
                    timeoutMillis = 30_000,
                )
                synchronized(lock) {
                    if (answeringApprovals[key] == attempt) answeringApprovals.remove(key)
                    rememberSettledApproval(key, canonical.generation)
                    val queued = canonicalApprovals[key]
                    if (queued?.canonical?.generation == canonical.generation) canonicalApprovals.remove(key)
                    editNow(flush = false) { state ->
                        if (samePrompt(state.prompt, rendered)) state.afterPromptCleared() else state
                    }
                }
            } catch (e: CancellationException) {
                synchronized(lock) { if (answeringApprovals[key] == attempt) answeringApprovals.remove(key) }
                throw e
            } catch (e: Exception) {
                val stillShown = synchronized(lock) {
                    if (answeringApprovals[key] == attempt) answeringApprovals.remove(key)
                    samePrompt(_state.value.prompt, rendered)
                }
                if (stillShown) edit { it.copy(error = e.message ?: strings.get(R.string.error_failed)) }
            }
        }
    }

    /**
     * Answers question [id], once and only while its card is pending: a second tap, or a card the
     * server closed meanwhile, sends nothing. A question without words is sent as skipped.
     */
    fun answerQuestion(id: String, answers: Map<String, String?>) = resolveQuestion(id) { card ->
        val given = card.questions.associate { q -> q.id to answers[q.id]?.trim()?.takeIf { it.isNotEmpty() } }
        card.copy(state = QuestionState.SUBMITTED, answers = given) to buildJsonObject {
            put("answers", JsonObject(given.mapValues { (_, v) -> if (v == null) JsonNull else JsonPrimitive(v) }))
            put("outcome", "submitted")
        }
    }

    /** The answers written on the card of [card] and not sent yet. */
    fun answersOf(card: QuestionCard) = questionMemory.answers(_state.value.storedId.orEmpty(), card.id, card.prefilled)

    /** Tells the agent the user will not answer question [id]; only the button of its card says so. */
    fun cancelQuestion(id: String) = resolveQuestion(id) { card ->
        card.copy(state = QuestionState.CANCELLED) to buildJsonObject { put("outcome", "cancelled") }
    }

    /**
     * Settles a pending question and sends the one answer [settle] gives for it. The answer is a frame
     * that gets no reply, so without a connection it would be lost unseen: then nothing is sent, the
     * card stays open and the chat says why.
     */
    private fun resolveQuestion(id: String, settle: (QuestionCard) -> Pair<QuestionCard, JsonElement>) = withRoot(liveOwner ?: lastLoadOwner ?: initialWork.owner) { origin ->
        synchronized(lock) {
            // A closed chat answers nothing, and a card this chat's join has not confirmed may be one the server ended.
            if (closed) return@withRoot
            val card = _state.value.questions.firstOrNull { it.id == id && it.state == QuestionState.PENDING } ?: return@withRoot
            val chat = _state.value.storedId.orEmpty()
            if (questionMemory.ended(chat, id) != null) return@withRoot
            if (socket.state.value != SocketState.READY) {
                edit(flush = false) { it.copy(error = strings.get(R.string.chat_question_offline)) }
                return@withRoot
            }
            // Only over the connection of the join that confirmed it, and only while the socket is still on it.
            val on = validJoin()
            if (!card.confirmed || on == 0L) return@withRoot
            val (settled, result) = settle(card)
            if (!socket.respondOwned(origin.owner, on, id, result)) return@withRoot
            questionMemory.heard(chat, id, socket.connections.value)
            questionMemory.answered(chat, id, on)
            edit(flush = false) { state -> state.copy(questions = state.questions.map { if (it.id == id) settled else it }) }
        }
    }

    /**
     * Shows a `clarify` request as a card under the answer whose tool asked it, and confirms it takes
     * an answer: it is open on the session this chat has joined, live or [listed] by the join. The
     * request comes again with every join while it waits: a card the chat has stays one card, with
     * what the user wrote on it. A request the server ended stays ended, whatever an older answer
     * still lists: its card shows how it ended, also when the chat had not shown it yet. A card the
     * user settled opens again only when the server still holds the request over a connection later
     * than the one its answer went over, which lost the answer. [ordinal] is the place a live request
     * came in among all [observe] took. The connection, not a count of connections, tells which join
     * came later: another connection can carry the same count.
     */
    private fun showQuestion(request: ServerRequest, generation: Int, listed: Boolean, ordinal: Long) = edit(flush = false) { state ->
        val chat = state.storedId.orEmpty()
        if (!listed) seenLive[request.id] = maxOf(seenLive[request.id] ?: 0L, ordinal)
        val known = state.questions.firstOrNull { it.id == request.id }
        val heard = questionMemory.heardOn(chat, request.id)
        val answeredOn = questionMemory.answeredOn(chat, request.id)
        val ended = questionMemory.ended(chat, request.id)
        fun replaced(card: QuestionCard) = state.copy(questions = state.questions.map { if (it.id == request.id) card else it })
        // Confirmed only by a join the chat can still trust: one over the connection the socket is on now.
        val valid = validJoin() != 0L
        when {
            known == null -> {
                if (ended == null) questionMemory.heard(chat, request.id, generation)
                val card = questionCardOf(request, lastTool(state.items), time = nowSeconds())
                state.copy(questions = state.questions + if (ended == null) card.copy(confirmed = valid) else card.copy(state = ended))
            }
            ended != null -> state
            known.state == QuestionState.PENDING -> {
                questionMemory.heard(chat, request.id, maxOf(heard ?: 0, generation))
                if (known.confirmed == valid) state else replaced(known.copy(confirmed = valid))
            }
            answeredOn != null && answeredOn < request.transport -> {
                questionMemory.heard(chat, request.id, generation)
                val given = known.answers.mapNotNull { (qid, answer) -> answer?.let { qid to it } }.toMap()
                replaced(known.copy(state = QuestionState.PENDING, answers = emptyMap(), prefilled = known.prefilled + given, confirmed = valid))
            }
            else -> state
        }
    }

    /**
     * Closes the pending questions that a join does not [listed] as open, unless heard live after the
     * join asked: the server no longer waits for them, and they take no answer. [asked] is the count
     * of [heardLive] when the join asked.
     */
    private fun closeUnlisted(listed: Set<String>, asked: Long) = edit(flush = false) { state ->
        val chat = state.storedId.orEmpty()
        val gone = state.questions.filter { it.state == QuestionState.PENDING && it.id !in listed && (seenLive[it.id] ?: 0) <= asked }
        gone.forEach { questionMemory.end(chat, it.id, QuestionState.CLOSED) }
        if (gone.isEmpty()) {
            state
        } else {
            state.copy(questions = state.questions.map { if (it in gone) it.copy(state = QuestionState.CLOSED, confirmed = false) else it })
        }
    }

    /**
     * Closes the approval, secret or canonical approval a join does not list, when its request came
     * over a connection the chat has left: the server withdrew it while the socket was down, and the
     * sheet would otherwise cover the chat, taking answers that reach nobody. A canonical prompt that
     * is still open stays queued and shows next when the present one goes.
     */
    private fun withdrawPrompt(listed: Set<String>, transport: Long) = edit(flush = false) { state ->
        canonicalApprovals.entries
            .filter { (_, prompt) -> prompt.request.id !in listed && prompt.request.transport != transport }
            .forEach { (key, prompt) ->
                prompt.canonical?.let { canonical ->
                    rememberSettledApproval(key, canonical.generation)
                    if (approvalGenerations[key] == canonical.generation) approvalGenerations.remove(key)
                }
                canonicalApprovals.remove(key)
            }
        val prompt = state.prompt
        val gone = prompt != null && prompt.request.id !in listed && prompt.request.transport != transport
        if (!gone) state else state.copy(prompt = canonicalApprovals.values.firstOrNull())
    }

    fun answerSecret(value: String?) {
        (_state.value.prompt as? Prompt.Secret)?.let { answerSecret(it, value) }
    }

    fun answerSecret(rendered: Prompt.Secret, value: String?) = withRoot(liveOwner ?: lastLoadOwner ?: initialWork.owner) { origin ->
        if (!samePrompt(_state.value.prompt, rendered)) return@withRoot
        if (value == null) {
            respond(origin, rendered.request.id, null, error = "cancelled")
            edit { if (samePrompt(it.prompt, rendered)) it.afterPromptCleared() else it }
        } else {
            respond(origin, rendered.request.id, buildJsonObject { put("value", value) })
            edit { if (samePrompt(it.prompt, rendered)) it.afterPromptCleared() else it }
        }
    }

    fun cancelPrompt() {
        _state.value.prompt?.let(::cancelPrompt)
    }

    /** Cancels the rendered prompt only: a stale sheet closes nothing else. */
    fun cancelPrompt(rendered: Prompt) {
        when (rendered) {
            is Prompt.Approval -> answerApproval(rendered, "deny")
            is Prompt.Secret -> answerSecret(rendered, null)
        }
    }

    /** A newer snapshot of a known operation replaces it; a new operation joins the chat. */
    private fun showConnection(connection: ConnectionOp) = edit(flush = false) { state ->
        val known = state.connections.indexOfFirst { it.opId == connection.opId }
        when {
            known < 0 -> state.copy(connections = state.connections + connection)
            connection.seq > state.connections[known].seq -> state.copy(connections = state.connections.toMutableList().also { it[known] = connection })
            else -> state
        }
    }

    private fun owner(live: String) = buildJsonObject {
        put("type", "session")
        put("session_id", live)
    }

    /** Approves or skips rows of the card; the server answers with `connection.update`. */
    fun answerConnection(opId: String, answers: List<TargetAnswer>) = respondConnection(opId) {
        put(
            "targets",
            JsonArray(
                answers.map { answer ->
                    buildJsonObject {
                        put("name", answer.name)
                        put("status", if (answer.approved) "approved" else "skipped")
                        if (answer.env.isNotEmpty()) put("env", JsonObject(answer.env.mapValues { (_, v) -> JsonPrimitive(v) }))
                    }
                },
            ),
        )
    }

    /** Ends the operation now with whatever is not resolved: the agent goes on without it. */
    fun continueConnection(opId: String) = respondConnection(opId) { put("settled_by", "continue") }

    private fun respondConnection(opId: String, result: JsonObjectBuilder.() -> Unit) = withRoot(liveOwner ?: lastLoadOwner ?: initialWork.owner) { origin ->
        val live = liveId ?: return@withRoot
        if (_state.value.connections.none { it.opId == opId && !it.settled }) return@withRoot
        launchOwned(origin) {
            try {
                rpc(
                    "connection.respond",
                    buildJsonObject {
                        put("owner", owner(live))
                        put("op_id", opId)
                        put("result", buildJsonObject(result))
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                edit { it.copy(error = e.message ?: strings.get(R.string.error_failed)) }
            }
        }
    }

    /** A new link for a row whose sign-in failed or expired; the row gets it through `connection.update`. */
    fun retryConnection(opId: String, name: String) = withRoot(liveOwner ?: lastLoadOwner ?: initialWork.owner) { origin ->
        val live = liveId ?: return@withRoot
        if (_state.value.connections.none { it.opId == opId && !it.settled }) return@withRoot
        launchOwned(origin) {
            try {
                rpc(
                    "connectors.connect",
                    buildJsonObject {
                        put("owner", owner(live))
                        put("connectors", JsonArray(listOf(JsonPrimitive(name))))
                        put("reconnect", true)
                    },
                    timeoutMillis = 45_000,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                edit { it.copy(error = strings.get(R.string.connect_retry_failed, name)) }
            }
        }
    }

    /**
     * Installs a catalog plugin again after its card settled, with the choices the user approved;
     * the row shows the result itself, since the operation is over.
     */
    fun reinstallPlugin(opId: String, name: String) = withRoot(liveOwner ?: lastLoadOwner ?: initialWork.owner) { origin ->
        val target = _state.value.connections.firstOrNull { it.opId == opId }?.targets?.firstOrNull { it.name == name } ?: return@withRoot
        val catalog = target.catalog ?: return@withRoot
        launchOwned(origin) {
            try {
                val result = rpc(
                    "plugins.manage",
                    buildJsonObject {
                        put("action", "install")
                        put("identifier", "")
                        put("catalog_name", name)
                        put("force", catalog.approved?.force ?: false)
                        put("enable", catalog.approved?.enable ?: true)
                        catalog.approved?.ref?.let { put("ref", it) }
                        catalog.targetProfile?.let { put("profile", it) }
                    },
                    timeoutMillis = 120_000,
                ) as? JsonObject
                if (result?.bool("ok") == false) error(result.string("error") ?: strings.get(R.string.error_failed))
                replaceTarget(opId, name) {
                    it.copy(state = TargetState.CONNECTED, detail = "", catalog = catalog.copy(alreadyInstalled = false, enabled = result?.bool("enabled") ?: catalog.enabled))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                replaceTarget(opId, name) { it.copy(state = TargetState.FAILED, detail = e.message.orEmpty()) }
            }
        }
    }

    private fun replaceTarget(opId: String, name: String, change: (ConnectionTarget) -> ConnectionTarget) = edit { state ->
        state.copy(
            connections = state.connections.map { c ->
                if (c.opId != opId) c else c.copy(targets = c.targets.map { if (it.name == name) change(it) else it })
            },
        )
    }

    /** The user opened the sign-in link of a row; it waits for the browser now. */
    fun linkOpened(opId: String, name: String) = edit { state ->
        state.copy(connections = state.connections.map { if (it.opId == opId) it.copy(opened = it.opened + name) else it })
    }

    /**
     * The user came back from the browser. The server gives the phone no link back to the app, so it
     * is told now to read the accounts instead of at its next check, and the card takes the result.
     */
    fun browserReturned() = withRoot(liveOwner ?: lastLoadOwner ?: initialWork.owner) { origin ->
        val live = liveId ?: return@withRoot
        val waiting = _state.value.connections.filter { it.awaitsBrowser }
        if (waiting.isEmpty()) return@withRoot
        launchOwned(origin) {
            for (connection in waiting) {
                val params = buildJsonObject {
                    put("owner", owner(live))
                    put("op_id", connection.opId)
                }
                try {
                    rpc("connectors.operation.wake", params)
                    val status = rpc("connectors.operation.status", params) as? JsonObject ?: continue
                    edit { state -> state.copy(connections = state.connections.map { it.applying(status) }) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // The server checks the accounts by itself as well; the card moves with its update.
                    Log.w(TAG, "Wake of ${connection.opId} failed", e)
                }
            }
        }
    }

    /** The apps the user can connect through Nous, for a directory card. */
    suspend fun connectorDirectory(): List<ConnectorApp> = withContext(workContext.asContextElement(captureWork())) {
        val result = rpc("connectors.list", buildJsonObject { put("owner", buildJsonObject { put("type", "account") }) }) as? JsonObject
        if (result?.bool("available") == false) return@withContext emptyList()
        return@withContext (result?.get("connectors") as? JsonArray).orEmpty().mapNotNull { row ->
            val obj = row as? JsonObject ?: return@mapNotNull null
            ConnectorApp(obj.string("connector") ?: return@mapNotNull null, obj.bool("connected") ?: false, obj.string("connection_status"))
        }
    }

    /** Starts connecting [app] to the account from a directory card; the link to sign in, if there is one to open. */
    suspend fun connectApp(app: ConnectorApp): String? = withContext(workContext.asContextElement(captureWork())) {
        val result = rpc(
            "connectors.connect",
            buildJsonObject {
                put("owner", buildJsonObject { put("type", "account") })
                put("connectors", JsonArray(listOf(JsonPrimitive(app.slug))))
                put("reconnect", app.status in setOf("failed", "expired", "revoked", "inactive"))
            },
            timeoutMillis = 45_000,
        ) as? JsonObject
        return@withContext (result?.get("targets") as? JsonArray)?.firstNotNullOfOrNull { (it as? JsonObject)?.string("connect_url")?.takeIf { url -> url.startsWith("https://") } }
    }

    /** Incoming frames inherit an admitted socket or in-flight join, never current credentials. */
    private fun incomingWork(transport: Long): Work? {
        if (transport == 0L || transport != socket.transport.value) return null
        val real = socket as? org.evsyukov.hermes.data.remote.GatewaySocket
        if (real != null) return real.ownerOn(transport)?.let { Work(it, _state.value.storedId, transport, liveObservationTicket) }
        // Synthetic GatewayChannel peers carry the actual join's already-captured work.
        return lastWork?.takeIf { it.transport.get() == transport }
            ?: liveOwner?.let { Work(it, _state.value.storedId, transport, liveObservationTicket) }
    }

    private fun withWork(origin: Work, block: () -> Unit) {
        val prior = workContext.get()
        workContext.set(origin)
        try { publish(origin.owner, block) } finally { workContext.set(prior) }
    }

    private fun GatewayEvent.cancelledInQueue() = type == "message.complete" && !admissionId.isNullOrBlank() &&
        executionGeneration == null && payload.string("outcome") == "cancelled"

    private fun onEvent(event: GatewayEvent) {
        val origin = incomingWork(event.transport) ?: return
        if (event.owner != null && event.owner != origin.owner) return
        withWork(origin) {
            when (event.type) {
                // Withdrawals and canonical approvals can precede the resume answer that identifies
                // their live session: they wait for the join over their connection, then apply.
                "request.cancel", "approval.request", "approval.settled" -> takeWithdrawal(event)
                else -> synchronized(lock) {
                    if (liveOwner != origin.owner) return@synchronized
                    if (event.transport == joinedOn) return@synchronized applyEvent(event, origin.owner)
                    val id = event.sessionId ?: return@synchronized
                    if (event.type.startsWith("subagent.") && event.type != "subagent.text") {
                        earlySubagents?.takeIf { it.owner == origin.owner && it.transport == event.transport &&
                            it.transport == socket.transport.value && !closed }?.let { children ->
                            if (children.frames.size < EARLY_SUBAGENT_LIMIT) children.frames.add(event)
                            else children.overflowed = true
                        }
                    } else if (event.type == "message.start" || event.type == "message.complete" || event.type == "session.info") {
                        earlyTurns?.let { frames ->
                            // Coalesce snapshots only. Turn boundaries carry independent admission IDs.
                            if (event.type == "session.info") frames.removeAll { it.sessionId == id && it.type == event.type }
                            frames.add(event)
                        }
                    }
                }
            }
        }
    }

    @Volatile internal var afterCurrentEvent: ((String) -> Unit)? = null

    private fun applyEvent(event: GatewayEvent, origin: WorkOwner) {
        val live = liveId
        when (event.type) {
            "session.title" -> if (event.payload.string("session_id") == _state.value.storedId || event.sessionId == live) {
                edit { it.copy(title = event.payload.string("title").orEmpty()) }
            }
        }
        if (live == null || event.sessionId != live) return
        if (event.type == "request.cancel") return
        // An event already covered by resume may reach the collector after the join was bound.
        val cursor = resumeCursor
        if (cursor != null && event.seq != null && event.seq <= cursor &&
            (event.type in TRANSCRIPT_EVENTS || event.type == "session.info" || event.type == "error")) return
        // A cancellation without an execution belongs to the queued admission, not the active turn.
        if (event.cancelledInQueue()) return admissionEvent(event, origin, null)
        when (event.type) {
            "session.info" -> updateAdmission(event.payload, event.payload.runningFlag())
            "message.start" -> {
                executionGeneration = event.executionGeneration ?: event.payload.long("execution_generation") ?: executionGeneration
            }
            "message.complete", "error" -> executionGeneration = null
        }
        // Delegated children are application state, not part of the answer: they leave the transcript
        // and the busy flag alone, and can keep reporting after the parent's turn ended.
        if (event.type.startsWith("subagent.")) {
            if (event.transport == 0L || event.transport != validJoin()) return
            edit(flush = false) { state ->
                val anchor = (state.items.lastOrNull() as? ChatItem.Assistant)?.key
                val cards = applySubagentEvent(state.subagents, event.type, event.payload, anchor)
                if (cards !== state.subagents) event.payload.rosterSubagentId()?.let { id ->
                    // A spawn request can be queued before the gateway adds the child to its live registry.
                    if (cards.any { it.id == id && it.status == SubagentStatus.RUNNING && !it.terminal }) {
                        runningSubagents[id] = SubagentSeen(origin, event.transport)
                    } else runningSubagents.remove(id)
                }
                state.copy(subagents = cards)
            }
            return
        }
        if (event.type in TRANSCRIPT_EVENTS || event.type == "error" || event.type == "thinking.delta") currentEventRevision++
        val sent = sentAt
        if (sent != 0L) {
            when (event.type) {
                "message.start" -> Log.i(TIMING_TAG, "Turn started ${System.currentTimeMillis() - sent} ms after sending")
                "message.delta" -> {
                    Log.i(TIMING_TAG, "First words of the reply ${System.currentTimeMillis() - sent} ms after sending")
                    sentAt = 0L
                }
                "message.complete", "error" -> sentAt = 0L
            }
        }
        when (event.type) {
            "message.start" -> {
                awaitingStart = false
                if (!canonicalGateway) session.legacyAdmission(origin, live).boundary(event.seq, start = true)
                sends.started()
            }
            // The turn this chat's send waited for is over: an idle answer taken before that send is
            // no longer newer than the outcome, so it may speak for the chat again. An outcome of an
            // older or adopted turn has no started local send and leaves the local sends alone.
            "message.complete", "error" -> {
                awaitingStart = false
                // A legacy initialization failure emits an error notice before its terminal frame.
                if (!canonicalGateway && event.type == "message.complete") {
                    val failed = event.payload.string("status") == "error"
                    session.legacyAdmission(origin, live).boundary(event.seq, start = false, failed = failed)
                }
                sends.ended()
            }
        }
        synchronized(lock) {
            // Hidden, the words of the answer go to their buffer: no transcript is rebuilt for them.
            if (!visible && buffer(event)) return
            // The fields of the turn leave the transcript alone, so the buffered words wait for a change that needs them.
            when (event.type) {
                // A turn starts only after a queued model switch has been applied, so the pick is the model now.
                "message.start" -> edit(flush = false) { stoppedAnswerKey = null; it.copy(running = true, status = null, modelPending = false) }
                "message.complete" -> {
                    edit(flush = false) { it.copy(running = false, status = null) }
                    refreshUsage(origin)
                    // A new chat has no stored history on the phone until one is read; the first finished
                    // turn writes it so switching away and back does not redraw the chat from nothing.
                    if (!warmed) warmHistory(origin)
                }
                "session.info" -> edit(flush = false) { state ->
                    // Idle before the sent turn started is the state the session had before the prompt, not the end of the turn.
                    val running = event.payload.runningFlag()?.takeUnless { !it && awaitingStart }
                    if (running != null && running != state.running) currentEventRevision++
                    val model = event.payload.string("model")
                    val provider = event.payload.string("provider")
                    // A pick the server dropped (an unconfirmed expensive model, a failed switch) reports
                    // the old model; one still queued reports the pick. Only the former ends the pending state.
                    val pending = state.modelPending && (model == null ||
                        (model == state.model && (provider == null || state.provider == null || provider == state.provider)))
                    // Older payloads omit the provider: keep it only when the same model is still named.
                    val nextProvider = when {
                        provider != null -> provider
                        model != null && model == state.model -> state.provider
                        model != null -> null
                        else -> state.provider
                    }
                    state.copy(
                        running = running ?: state.running,
                        model = model ?: state.model,
                        provider = nextProvider,
                        modelPending = pending,
                    )
                }
                "status.update" -> edit(flush = false) { it.copy(status = event.payload.string("text")?.takeIf { t -> t.isNotBlank() }) }
                "thinking.delta" -> strings.get(R.string.chat_thinking).let { thinking ->
                    edit(flush = false) { if (it.status == thinking) it else it.copy(status = thinking) }
                }
                "error" -> edit(flush = false) { it.copy(error = event.payload.string("message"), running = false) }
                "connection.request" -> connectionOf(event.payload)?.let(::showConnection)
                "connection.update" -> edit(flush = false) { state -> state.copy(connections = state.connections.map { it.applying(event.payload) }) }
            }
            if (event.type in TRANSCRIPT_EVENTS) edit {
                // The terminal frame of a turn whose answer a local stop closed belongs to that
                // answer: it opens for this one frame, so the text lands where the user expects it
                // instead of in a new, empty bubble under it.
                val tail = it.items.lastOrNull() as? ChatItem.Assistant
                val reopened = if (event.type == "message.complete" && tail != null && tail.key == stoppedAnswerKey && !tail.streaming) {
                    stoppedAnswerKey = null
                    it.items.dropLast(1) + tail.copy(streaming = true)
                } else {
                    it.items
                }
                it.copy(items = reduce(reopened, event, keyOf = { "live$localNamespace:${keys.incrementAndGet()}" }))
            }
            if (event.type == "message.start") {
                val answer = _state.value.items.lastOrNull() as? ChatItem.Assistant
                if (answer != null) admissionEvent(event, origin, answer.key)
            }
            if (event.type in setOf("message.start", "message.interim", "reasoning.available", "tool.start", "tool.complete", "message.complete", "error")) {
                val observed = observationBook.snapshot()
                if (observed.none { it.id == observationBook.active && !it.completed }) {
                    val tail = _state.value.items.lastOrNull() as? ChatItem.Assistant
                    if (tail != null && observed.none { row -> row.items.any { it.key == tail.key } }) {
                        val id = observationBook.continuation(origin.profileId, session.observationServer, _state.value.storedId.orEmpty(), origin.generation, tail)
                        observationWrites[id] = ObservationWrite(origin, operation().observationTicket ?: liveObservationTicket)
                        edit { it.copy(currentObservationId = id) }
                    }
                }
                observationBook.semantic(ReceiptOrigin(origin.profileId, origin.generation, event.sessionId.orEmpty(), event.transport, liveRemoteProfile), event.type, event.payload)
                observationBook.refreshItems(_state.value.items)
                syncObservations()
            }
            if (event.type == "message.complete" || event.type == "error") {
                observationBook.terminal(ReceiptOrigin(origin.profileId, origin.generation, event.sessionId.orEmpty(), event.transport, liveRemoteProfile), event.payload, _state.value.items, _state.value.error, admissionId = event.admissionId)
                syncObservations()
                if (event.type == "message.complete") {
                    captureLiveProof(origin, event)
                }
            }
            afterCurrentEvent?.invoke(event.type)
        }
    }

    /**
     * Appends a delta of words or reasoning to the buffer of a hidden chat: to the last run when it is
     * of the same kind, as the transcript would grow its last piece, or as a new run. False for any
     * other event, which is applied as it comes.
     */
    private fun buffer(event: GatewayEvent): Boolean {
        val text = when (event.type) {
            "message.delta" -> (event.payload["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            "reasoning.delta" -> event.payload.string("text")
            else -> null
        } ?: return false
        if (streamed.isEmpty()) streamedAt = nowSeconds()
        val last = streamed.lastOrNull()
        if (last != null && last.first == event.type) last.second.append(text) else streamed += event.type to StringBuilder(text)
        return true
    }

    private fun syncObservations() {
        val page = observedHistory
        val groups = if (page == null) observationBook.snapshot() else observationBook.reconcile(page.receiptRows, page.session, page.profile, operation().owner.generation)
        val retired = groups.filter { it.reconciled }.flatMap { it.items }.mapTo(HashSet()) { it.key }
        edit { it.copy(observations = groups, items = if (retired.isEmpty()) it.items else it.items.filterNot { item -> item.key in retired }) }
        stageObservations()
        persistObservations()
    }

    private fun stageObservations() {
        observationBook.snapshot().forEach { row -> observationWrites[row.id]?.let { session.observations.stage(it.owner, it.ticket, row) } }
    }
    private fun observationWarning(owner: WorkOwner) = session.observations.hasFailures(owner.profileId, session.observationServer, _state.value.storedId.orEmpty())
    private suspend fun saveObservation(pair: Pair<ObservationWrite, LocalObservation>) {
        val id = pair.second.id
        try {
            session.observations.put(pair.first.owner, pair.first.ticket, pair.second)
            publish(pair.first.owner) { synchronized(lock) { if (!closed) edit(flush = false) { it.copy(observationStorageError = observationWarning(pair.first.owner)) } } }
        }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { publish(pair.first.owner) { synchronized(lock) {
            if ((scheduledObservationRevision[id] ?: -1) <= pair.second.revision) scheduledObservationRevision.remove(id)
            if (!closed) edit(flush = false) { it.copy(observationStorageError = observationWarning(pair.first.owner)) }
        } } }
    }
    private fun persistObservations() {
        observationBook.snapshot().forEach { row ->
            if (!observationWrites.containsKey(row.id) || (scheduledObservationRevision[row.id] ?: -1) >= row.revision) return@forEach
            val writer = observationWrites[row.id] ?: return@forEach
            val payload = writer to row
            scheduledObservationRevision[row.id] = row.revision
            recordContinuation(scope.launch(Dispatchers.IO) { saveObservation(payload) })
        }
    }
    private suspend fun restoreObservations(owner: WorkOwner, id: String) {
        val lineage = session.observationServer
        val saved = try { session.observations.load(owner, lineage, id) }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { session.observations.pending(owner, lineage, id) }
        val recoveryTicket = operation().observationTicket ?: observationRecoveryTicket
        publish(owner) { synchronized(lock) {
            if (closed) return@synchronized
            val keep = observationBook.snapshot().filter { row -> observationWrites[row.id]?.let { session.holds(it.owner) && session.observations.valid(it.ticket, row.session) } == true }.mapTo(HashSet()) { it.id }
            val admitted = if (session.observations.valid(recoveryTicket, id)) saved else emptyList()
            observationBook.restore(admitted, keep)
            admitted.forEach { row -> observationWrites.putIfAbsent(row.id, ObservationWrite(owner, recoveryTicket)) }
            val groups = observationBook.snapshot()
            edit(flush = false) { it.copy(observations = groups, currentObservationId = it.currentObservationId?.takeIf { key -> groups.any { row -> row.id == key } }, observationStorageError = session.observations.hasFailures(owner.profileId, lineage, id)) }
        } }
    }
    fun reviewObservation(id: String, collapsed: Boolean) = withRoot { origin ->
        synchronized(lock) {
            val row = observationBook.snapshot().firstOrNull { it.id == id } ?: return@synchronized
            val ticket = session.observations.capture(origin.owner.profileId, session.observationServer, row.session)
            observationBook.collapse(id, collapsed)
            edit { it.copy(observations = observationBook.snapshot()) }
            recordContinuation(scope.launch(Dispatchers.IO) {
                try { session.observations.presentation(origin.owner, ticket, id, collapsed); publish(origin.owner) { synchronized(lock) { if (!closed) edit(flush = false) { it.copy(observationStorageError = observationWarning(origin.owner)) } } } }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { publish(origin.owner) { if (!closed) edit(flush = false) { it.copy(observationStorageError = observationWarning(origin.owner)) } } }
            })
        }
    }

    /**
     * Reads the stored history into the phone's cache. A failure leaves the cache as it was; the
     * next finished turn or [close] tries again. The page kept is the bounded newest one an open
     * shows, not the whole history: a first turn is no reason to pull every old row.
     */
    private fun warmHistory(owner: WorkOwner) {
        val id = _state.value.storedId ?: return
        val chat = session.chatFor(owner)
        recordContinuation(scope.launch {
            if (holds(owner)) runCatching {
                val recent = chat.recentHistory(id)
                session.retainHistory(owner, observationRecoveryTicket, id, recent)
            }.onSuccess { publish(owner) { warmed = true } }
        })
    }

    /**
     * The server totals tokens and cost in the stored chat when a turn ends; the socket reports tokens
     * alone, counted only since the session was joined. The detail's `last_active` is activity, not an
     * answer: it does not stamp a read mark, which only a displayed stored answer may raise.
     */
    private fun refreshUsage(owner: WorkOwner) {
        val id = _state.value.storedId ?: return
        val chat = session.chatFor(owner)
        recordContinuation(scope.launch {
            try {
                chat.get(id)?.usage?.let { usage -> publish(owner) { edit { it.copy(usage = usage) } } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The last known totals stay; the next turn or opening the chat reads them again.
                Log.w(TAG, "Usage not read", e)
            }
        })
    }

    /**
     * Opens or rebinds the canonical approval card of an `approval.request` event, or of a prompt a
     * resume answered. Several approvals can wait at once: they stay in arrival order, and only the
     * first is shown. The event may come again with every join while a prompt waits; an equal
     * generation moves the card to the new connection, a newer one replaces it, and an older one,
     * a settled one, or a malformed one changes nothing.
     */
    private fun showApproval(event: GatewayEvent) = edit(flush = false) { state ->
        val session = event.sessionId ?: return@edit state
        val payload = event.payload
        val promptId = payload.string("prompt_id") ?: return@edit state
        val generation = payload.long("execution_generation") ?: return@edit state
        val key = approvalKey(session, promptId)
        val settled = settledApprovals[key]
        if (settled != null && generation <= settled) return@edit state
        val open = approvalGenerations[key]
        if (open != null && generation < open) return@edit state
        val approval = canonicalApprovalOf(session, payload, event.transport) ?: return@edit state
        val answering = answeringApprovals[key]
        if (answering != null && (answering.first < generation || answering.second != event.transport)) {
            answeringApprovals.remove(key)
        }
        rememberOpenApproval(key, generation)
        canonicalApprovals[key] = approval
        state.afterApprovalChange()
    }

    /**
     * `approval.settled` ends only the prompt it names: another client answered it, it timed out, or
     * the turn ended. The settlement is remembered even when no card is shown, so a replay cannot
     * reopen it; another canonical approval still waiting stays in the queue and is shown next.
     */
    private fun settleApproval(event: GatewayEvent) = edit(flush = false) { state ->
        val session = event.sessionId ?: return@edit state
        val promptId = event.payload.string("prompt_id") ?: return@edit state
        val generation = event.payload.long("execution_generation") ?: return@edit state
        val key = approvalKey(session, promptId)
        rememberSettledApproval(key, generation)
        val waiting = canonicalApprovals[key]
        if (waiting?.canonical != null && generation >= waiting.canonical.generation) canonicalApprovals.remove(key)
        if (approvalGenerations[key]?.let { it <= generation } == true) approvalGenerations.remove(key)
        val answering = answeringApprovals[key]
        if (answering != null && answering.first <= generation) answeringApprovals.remove(key)
        state.afterApprovalChange()
    }

    /**
     * The server stopped waiting for a request: at its deadline, or because the turn or the session
     * ended or another client answered. A card the user settled keeps its outcome. Remembered even for
     * a request the chat has not shown yet: a join answered before the withdrawal may still list it,
     * and must not open it again. Called by [observe] alone.
     */
    private fun withdraw(event: GatewayEvent) = edit(flush = false) { state ->
        val id = event.payload.string("id")
        val ended = if (event.payload.string("reason") == "timeout") QuestionState.EXPIRED else QuestionState.CLOSED
        if (id != null && questionMemory.ended(state.storedId.orEmpty(), id) == null) questionMemory.end(state.storedId.orEmpty(), id, ended)
        if (id != null) canonicalApprovals.entries.firstOrNull { it.value.request.id == id }?.let { (key, prompt) ->
            prompt.canonical?.let { canonical ->
                rememberSettledApproval(key, canonical.generation)
                if (approvalGenerations[key] == canonical.generation) approvalGenerations.remove(key)
            }
            canonicalApprovals.remove(key)
        }
        state.copy(
            prompt = if (state.prompt?.request?.id == id) canonicalApprovals.values.firstOrNull() else state.prompt,
            questions = state.questions.map { if (it.id == id && it.state == QuestionState.PENDING) it.copy(state = ended) else it },
        )
    }

    /**
     * A request of the server, live or [listed] among the open requests of a join answered over
     * connection [generation].
     */
    private fun onRequest(request: ServerRequest, generation: Int = socket.connections.value, listed: Boolean = false) {
        val origin = if (listed) operation() else incomingWork(request.transport) ?: return
        withWork(origin) { applyRequest(request, generation, listed, origin.owner) }
    }

    private fun applyRequest(request: ServerRequest, generation: Int, listed: Boolean, owner: WorkOwner) {
        val live = liveId
        val sessionId = request.params.string("session_id")
        if (request.method == "clarify") {
            takeQuestion(request, generation, listed = listed)
            return
        }
        if (live == null || sessionId != live || request.transport == 0L || request.transport != joinedOn) return
        val params = request.params
        val prompt = when (request.method) {
            "approval" -> approvalOf(request)
            "sudo" -> Prompt.Secret(request, strings.get(R.string.chat_sudo_password, params.string("command").orEmpty()), sudo = true)
            "secret" -> Prompt.Secret(request, params.string("prompt") ?: strings.get(R.string.chat_secret_value, params.string("env_var").orEmpty()), sudo = false)
            else -> {
                // Desktop-only questions (window, terminal, theme): saying no at once keeps the agent from waiting.
                socket.respondOwned(owner, request.transport, request.id, null, error = "Method not supported by the Android client")
                null
            }
        }
        if (prompt != null) edit(flush = false) { it.copy(prompt = prompt) }
    }

    private fun JsonObject.runningFlag(): Boolean? = when ((get("running") as? JsonPrimitive)?.content) {
        "1", "true" -> true
        "0", "false" -> false
        else -> null
    }

    private companion object {
        const val TAG = "HermesChat"

        /** How many approval identities keep a replay/tombstone record; enough for one long turn. */
        const val APPROVAL_HISTORY = 64
        const val EARLY_SUBAGENT_LIMIT = 128

        /** The events [reduce] builds the transcript from. */
        val TRANSCRIPT_EVENTS = setOf(
            "message.start", "message.delta", "message.interim", "reasoning.delta", "reasoning.available",
            "tool.start", "tool.complete", "message.complete",
        )
    }
}

/** True when an RPC error says the live session is gone and a resume by the stored id will help. */
fun RpcException.sessionGone(): Boolean = code == 4001

/**
 * The join answer reports `running` as 0 or 1, not as a boolean (docs/fixtures/socket/resume.json);
 * the older boolean form is still taken. This is the wire of this one field: a general
 * [JsonObject.bool] would read `0` as null and quietly call a running turn idle.
 */
private fun JsonObject.runningFlag(): Boolean? =
    this["running"]?.let { (it as? JsonPrimitive)?.contentOrNull?.let { value ->
        value.toBooleanStrictOrNull() ?: when (value) {
            "0" -> false
            "1" -> true
            else -> null
        }
    } }
