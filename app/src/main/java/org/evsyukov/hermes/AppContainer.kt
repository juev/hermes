package org.evsyukov.hermes

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.launch
import org.evsyukov.hermes.background.ActivityCheck
import org.evsyukov.hermes.background.Notifications
import org.evsyukov.hermes.background.TurnWatcher
import org.evsyukov.hermes.chat.LocalPins
import org.evsyukov.hermes.chat.LocalReads
import org.evsyukov.hermes.chat.QuestionMemory
import org.evsyukov.hermes.data.auth.KeystoreTokenCipher
import org.evsyukov.hermes.data.auth.TokenCipher
import org.evsyukov.hermes.data.cache.CacheDatabase
import org.evsyukov.hermes.data.cache.ResponseCache
import org.evsyukov.hermes.data.files.AttachmentCache
import org.evsyukov.hermes.data.remote.GatewayChannel
import org.evsyukov.hermes.data.remote.GatewaySocket
import org.evsyukov.hermes.data.remote.SocketState
import org.evsyukov.hermes.data.server.ServerSession
import org.evsyukov.hermes.data.server.ServerStore
import org.evsyukov.hermes.data.server.baseClient
import org.evsyukov.hermes.data.settings.AppSettings
import org.evsyukov.hermes.push.PushManager
import org.evsyukov.hermes.push.PushMessages
import org.evsyukov.hermes.push.UnifiedPushDistributor
import org.evsyukov.hermes.ui.chat.ProfileDraftMemory
import java.io.File
import java.net.InetAddress

/** The server the app works with now, its HTTP routes and its chat channel. */
class Connection(val session: ServerSession, val socket: GatewayChannel) {
    /**
     * The questions of the agent in the chats of this server, for as long as it is the app's: a chat
     * opened again finds them, another server, profile or route starts without them.
     */
    val questions = QuestionMemory()
}

/** Objects shared by the whole app. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.coroutines.FlowPreview::class)
class AppContainer(
    private val context: Context,
    cipher: TokenCipher = KeystoreTokenCipher(),
    responseCache: ResponseCache? = null,
    connectionConstructionObserver: ((Connection, org.evsyukov.hermes.data.server.ServerProfile, Long?) -> Unit)? = null,
    settingsData: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>? = null,
    serverData: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>? = null,
    pinData: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>? = null,
    readData: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>? = null,
    observationData: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>? = null,
    pushData: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>? = null,
    pushDistributor: org.evsyukov.hermes.push.PushDistributor? = null,
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val http = baseClient()

    val strings = AppStrings(context.resources)
    val settings = AppSettings(context, scope, settingsData)
    val servers = ServerStore(context, cipher, scope, observationData, serverData)
    val attachments = AttachmentCache(File(context.cacheDir, "attachments"))
    internal val cacheDatabase by lazy { CacheDatabase.open(context) }
    val responses = responseCache ?: ResponseCache(cacheDatabase.responses(), scope, { settings.cacheLimitMb.value?.let { it * MEGABYTE } })
    val pins = LocalPins(context, pinData)
    val reads = LocalReads(context, readData)

    /**
     * The unsent words, files and reading place of the chats of each profile, kept for the lifetime
     * of the process. A profile is a stable id, so rebuilding its connection or switching away and
     * back finds the drafts; signing out or removing the profile drops only its store.
     */
    val drafts = ProfileDraftMemory()

    @Volatile internal var beforeDraftRemoval: (suspend (String) -> Unit)? = null
    @Volatile internal var afterDraftRemoval: ((org.evsyukov.hermes.data.server.WorkOwner) -> Unit)? = null

    /**
     * The generation of each server, shared by every session built for it: a sign-out or a removal
     * moves it on, and work that started in the old generation is not published any more.
     */
    val lifetime = servers.authority

    /** Pauses only the fixture observer after a real active-profile value was delivered. */
    @Volatile internal var afterActiveProfileObservation: (suspend () -> Unit)? = null

    /**
     * Rebuilt when the active server or its address changes, and only after the
     * authority adopted the persisted profiles. A re-added identical profile has a fresh
     * incarnation even if observation skipped its absence. Tokens alone do not rebuild it: the session
     * reads the bound credentials on every request.
     */
    val connection: StateFlow<Connection?> = combine(
        servers.state.transform { state ->
            emit(state.active)
            afterActiveProfileObservation?.invoke()
        }.distinctUntilChanged(),
        lifetime.ready,
        lifetime.incarnations,
    ) { profile, ready, incarnations ->
        Triple(profile, ready, incarnations[profile?.id])
    }
        .distinctUntilChanged()
        .runningFold(null as Connection?) { previous, (profile, ready, incarnation) ->
            previous?.socket?.stop()
            if (!ready || profile?.url == null) return@runningFold null
            val session = ServerSession(profile, http, servers, strings, responses)
            Connection(session, GatewaySocket(session.http, scope, strings)).also { connection ->
                connectionConstructionObserver?.invoke(connection, profile, incarnation)
            }
        }
        .stateIn(scope, SharingStarted.Eagerly, null)

    val notifications = Notifications(context) { settings.activitySettings.value?.notifyActivity == true }
    val activity = ActivityCheck(context)
    val turns = TurnWatcher(
        context, scope, connection, notifications, settings.keepConnected,
        replyReady = { origin ->
            if (connection.value === origin && settings.activitySettings.value?.notifyActivity == true) {
                ActivityCheck.request(context, origin.session.profile.id)
            }
        },
    )
    val push = PushManager(context, pushDistributor ?: UnifiedPushDistributor(context), { connection.value?.session }, { settings.activitySettings.value?.push == true }, pushData)
    val pushMessages = PushMessages(this)

    internal fun requestActivityCheck(profile: String?) {
        val origin = connection.value ?: return
        if (profile != null && profile != origin.session.profile.id) return
        ActivityCheck.request(context, origin.session.profile.id)
    }

    internal suspend fun checkActivity(origin: Connection) {
        if (connection.value !== origin || settings.activitySettings.value?.notifyActivity != true) return
        val owner = origin.session.owner()
        val wanted = { connection.value === origin && settings.activitySettings.value?.notifyActivity == true }
        activity.run(origin.session, { id, title, text, own ->
            origin.session.publish(owner) {
                if (wanted()) turns.announce(id, title, text, own = own, fromHistory = true)
            }
        }, visibleChat = null, owner = owner, wanted = wanted)
    }

    private val _recoveryWakeups = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Wakes offline access checks on foreground, a new route, restored validation, or changed DNS. */
    internal val recoveryWakeups: SharedFlow<Unit> = _recoveryWakeups.asSharedFlow()

    internal fun wakeAccessRecovery() { _recoveryWakeups.tryEmit(Unit) }

    init {
        // The authority adopts the persisted profiles and credentials once, before a session is exposed.
        scope.launch { servers.authority.bootstrap(servers) }
        scope.launch {
            settings.activitySettings.filterNotNull().map { it.notifyActivity to it.checkMinutes }.distinctUntilChanged().collect { (on, minutes) ->
                if (on) ActivityCheck.schedule(context, minutes) else ActivityCheck.cancel(context)
            }
        }
        scope.launch {
            connection.filterNotNull().collect { if (turns.inForeground) activity.initialize(it.session) }
        }
        // The screens open the socket only while the app is in front; a permanent connection opens
        // every connection itself, also one built while only the service runs. A connection replaced
        // meanwhile has its socket stopped, and a stopped socket does not open again.
        scope.launch {
            connection.keptOpen(settings.keepConnected.filterNotNull()).collect { it.socket.start() }
        }
        // For the log: how long after the start of the process the first socket could take calls.
        scope.launch {
            connection.filterNotNull().flatMapLatest { it.socket.state }.first { it == SocketState.READY }
            Log.i(TIMING_TAG, "Gateway ready ${SystemClock.uptimeMillis() - Process.getStartUptimeMillis()} ms after the app started")
        }
        // A network that came back or changed is tried at once, not after the pause of the socket.
        context.getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(
            DefaultNetworkCallback(dnsChanged = {
                // DNS only affects new connections; don't probe or interrupt a connected socket.
                connection.value?.socket?.let { if (it.state.value == SocketState.DISCONNECTED) it.checkAlive() }
                wakeAccessRecovery()
            }) { recover ->
                val socket = connection.value?.socket
                if (recover) {
                    socket?.checkAlive()
                    wakeAccessRecovery()
                } else {
                    socket?.probe()
                }
            },
        )
        // Connected clients can check sooner; the periodic check remains a fallback.
        scope.launch {
            connection.filterNotNull().flatMapLatest { c -> c.socket.events.map { c to it } }
                .filter { (_, event) -> event.type == "sessions.changed" }
                .debounce(2_000)
                .collect { (c, _) ->
                    val current = settings.current.value
                    if (current.keepConnected) {
                        try { checkActivity(c) }
                        catch (cancel: CancellationException) { throw cancel }
                        catch (error: Exception) { Log.w(TIMING_TAG, "Activity check failed", error) }
                    }
                }
        }
        // A new server or the push switch registers again; a sign-in does it through MainViewModel.
        scope.launch {
            combine(connection.map { it?.session?.profile?.id }.distinctUntilChanged(), settings.activitySettings.filterNotNull().map { it.push }.distinctUntilChanged()) { _, _ -> }
                .collect { runCatching { push.reconcile() } }
        }
        // A removal event can lag same-ID recreation. Only its still-current removal marker
        // may drop the captured memory, ordered with authorization through the existing gate.
        scope.launch {
            lifetime.removalOwners.collect { removals ->
                removals.forEach { (id, removed) ->
                    val memory = drafts.existing(id) ?: return@forEach
                    beforeDraftRemoval?.invoke(id)
                    lifetime.withRemoval(id, removed.generation) { drafts.forgetCaptured(id, memory) }
                    afterDraftRemoval?.invoke(removed)
                }
            }
        }
        // A lowered limit evicts at once, not with the next write.
        scope.launch {
            settings.cacheLimitMb.filterNotNull().distinctUntilChanged().collect { runCatching { responses.trim() } }
        }
        scope.launch(Dispatchers.IO) {
            // Old installations kept the embedded node identity outside the encrypted profiles.
            if (!File(context.filesDir, "tailnet").deleteRecursively()) {
                Log.w(TIMING_TAG, "Could not remove obsolete network state; will retry on next launch")
            }
        }
    }
}

/** Validation can wake recovery, but is not a prerequisite for reaching a private server. */
internal class DefaultNetworkCallback(
    private val dnsChanged: () -> Unit = {},
    private val changed: (Boolean) -> Unit,
) : ConnectivityManager.NetworkCallback() {
    // The VPN can survive a handoff or a gap between its underlying transports.
    private val uplinks = buildList {
        add(NetworkCapabilities.TRANSPORT_WIFI)
        add(NetworkCapabilities.TRANSPORT_CELLULAR)
        add(NetworkCapabilities.TRANSPORT_ETHERNET)
        add(NetworkCapabilities.TRANSPORT_BLUETOOTH)
        add(NetworkCapabilities.TRANSPORT_USB)
        add(NetworkCapabilities.TRANSPORT_WIFI_AWARE)
        add(NetworkCapabilities.TRANSPORT_LOWPAN)
        if (Build.VERSION.SDK_INT >= 34) add(NetworkCapabilities.TRANSPORT_THREAD)
        if (Build.VERSION.SDK_INT >= 35) add(NetworkCapabilities.TRANSPORT_SATELLITE)
    }
    private var current: Network? = null
    private var previous: NetworkCapabilities? = null
    private data class DnsConfig(
        val servers: List<InetAddress>,
        val domains: String?,
        val privateDnsActive: Boolean,
        val privateDnsName: String?,
    )
    private var previousDns: DnsConfig? = null

    override fun onAvailable(network: Network) {
        if (current == network) return
        current = network
        previous = null
        previousDns = null
        changed(true)
    }

    override fun onLost(network: Network) {
        if (current != network) return
        current = null
        previous = null
        previousDns = null
        changed(false)
    }

    override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
        if (current != network) return
        val before = previous
        previous = capabilities
        // Android reports initial capabilities right after onAvailable, which already woke recovery.
        if (before == null) return
        val validated = capabilities.hasCapability(NET_CAPABILITY_VALIDATED)
        val wasValidated = before.hasCapability(NET_CAPABILITY_VALIDATED)
        val gainedRoute = uplinks.any { capabilities.hasTransport(it) && !before.hasTransport(it) }
        if (gainedRoute || (validated && !wasValidated)) {
            changed(true)
        } else if (wasValidated != validated || uplinks.any { before.hasTransport(it) && !capabilities.hasTransport(it) }) {
            changed(false)
        }
    }

    override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
        if (current != network) return
        val before = previousDns
        val dns = with(linkProperties) { DnsConfig(dnsServers.toList(), domains, isPrivateDnsActive, privateDnsServerName) }
        previousDns = dns
        // The initial snapshot follows onAvailable, which already woke recovery.
        if (before != null && before != dns) dnsChanged()
    }
}

private const val MEGABYTE = 1_048_576L

/** The log tag of the timings of the connection and of the first reply. */
const val TIMING_TAG = "HermesTiming"

/** Each connection that must stay open: the current one whenever [keep] is on. */
internal fun <T : Any> Flow<T?>.keptOpen(keep: Flow<Boolean>): Flow<T> =
    combine(this, keep) { connection, on -> connection.takeIf { on } }.filterNotNull()
