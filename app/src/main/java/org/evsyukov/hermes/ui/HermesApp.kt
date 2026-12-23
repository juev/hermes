package org.evsyukov.hermes.ui

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.evsyukov.hermes.Connection
import org.evsyukov.hermes.R
import org.evsyukov.hermes.chat.ChatItem
import org.evsyukov.hermes.chat.transcriptOf
import org.evsyukov.hermes.data.server.ServerProfile
import org.evsyukov.hermes.data.server.historyPrefix
import org.evsyukov.hermes.data.remote.ChatSummary
import org.evsyukov.hermes.data.server.normalizeBaseUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.evsyukov.hermes.ui.setup.WebSignIn
import org.evsyukov.hermes.data.remote.ConnectorsApi
import org.evsyukov.hermes.ui.admin.AdminScreen
import org.evsyukov.hermes.ui.chat.ChatHeader
import org.evsyukov.hermes.ui.chat.ChatScreen
import org.evsyukov.hermes.ui.chat.ReconnectBanner
import org.evsyukov.hermes.ui.search.SearchScreen
import org.evsyukov.hermes.ui.settings.LicensesScreen
import org.evsyukov.hermes.ui.settings.SettingsScreen
import org.evsyukov.hermes.ui.setup.ServerEditScreen
import org.evsyukov.hermes.ui.sidebar.ServerFooter
import org.evsyukov.hermes.ui.sidebar.Sidebar
import org.evsyukov.hermes.ui.sidebar.SidebarActions
import org.evsyukov.hermes.ui.theme.ChatTheme
import org.evsyukov.hermes.ui.theme.HermesTheme
import org.evsyukov.hermes.ui.viewer.ViewerFile
import org.evsyukov.hermes.ui.viewer.ViewerScreen
import java.io.IOException

@Composable
fun HermesApp(vm: MainViewModel) {
    val container = vm.container
    val settings by container.settings.current.collectAsStateWithLifecycle()
    val servers by container.servers.state.collectAsStateWithLifecycle()
    val draft by vm.draftServer.collectAsStateWithLifecycle()
    HermesTheme(settings.theme) {
        Box(Modifier.fillMaxSize().background(ChatTheme.colors.background)) {
            when {
                !servers.loaded -> Unit
                draft != null -> {
                    BackHandler { vm.closeDraftServer() }
                    ServerEditScreen(container, id = null, onBack = vm::closeDraftServer, onSaved = vm::closeDraftServer, onRemove = vm::removeServer, prepareRemoval = vm::prepareRemoval, draft = draft)
                }
                servers.servers.isEmpty() -> ServerEditScreen(container, id = null, onBack = null, onSaved = {}, onRemove = vm::removeServer, prepareRemoval = vm::prepareRemoval)
                else -> MainScreen(vm)
            }
        }
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@Composable
private fun MainScreen(vm: MainViewModel) {
    val container = vm.container
    val access by vm.access.collectAsStateWithLifecycle()
    val observedConnection by vm.connection.collectAsStateWithLifecycle()
    val servers by container.servers.state.collectAsStateWithLifecycle()
    val active = servers.active
    val connection = observedConnection?.takeIf { it.session.profile == active }
    val owners by container.lifetime.owners.collectAsStateWithLifecycle()
    val owner = owners[active?.id]
    val settings by container.settings.current.collectAsStateWithLifecycle()
    val search by vm.search.collectAsStateWithLifecycle()
    val searchEntry by vm.searchEntry.collectAsStateWithLifecycle()
    val searchJourney by vm.searchJourney.collectAsStateWithLifecycle()
    val chat by vm.chat.collectAsStateWithLifecycle()
    val drawer = key(active, owner) { rememberDrawerState(DrawerValue.Closed) }
    val scope = rememberCoroutineScope()
    val socketState = connection?.socket?.state?.collectAsStateWithLifecycle()
    val probing = connection?.socket?.probingLiveness?.collectAsStateWithLifecycle()
    val ready = connection != null && owner != null && chatReady(access, socketState?.value)
    fun current(check: () -> Boolean = { true }): Boolean = connection != null && owner != null && connection.session.publish(owner) {
        vm.connection.value === connection && container.servers.state.value.active == connection.session.profile &&
            !connection.session.revoked(owner) && vm.access.value != Access.SIGN_IN && check()
    } == true
    fun canUseServer(check: () -> Boolean): Boolean = connection != null && current {
        serverActionsReady(vm.access.value, connection.socket.state.value, connection.socket.probingLiveness.value) && check()
    }
    fun canUseHttp(): Boolean = current { httpAvailable(vm.access.value) }
    val httpActionsEnabled = current() && httpAvailable(access)
    val actionsEnabled = current() && serverActionsReady(access, socketState?.value, probing?.value == true)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val warning = if (connection != null && owner != null) key(connection, owner) {
        val signal = remember(vm, connection, lifecycle) {
            reconnectWarning(vm.access, connection.socket.state, lifecycle.currentStateFlow.map {
                it.isAtLeast(Lifecycle.State.STARTED)
            }, active = vm.chat.flatMapLatest { controller ->
                controller?.state?.map { it.running || it.connecting || it.loading || it.prompt != null || it.items.isEmpty() }
                    ?.distinctUntilChanged() ?: flowOf(true)
            })
        }
        signal.collectAsState(initial = false).value && !ready
    } else false
    val top = vm.stack.lastOrNull()

    val notice by vm.notice.collectAsStateWithLifecycle()
    val context = LocalContext.current
    LaunchedEffect(notice) {
        notice?.let {
            Toast.makeText(context, it, Toast.LENGTH_LONG).show()
            vm.noticeShown()
        }
    }

    // Opening the drawer puts the keyboard away, so the list is not half hidden behind it.
    val focus = LocalFocusManager.current
    LaunchedEffect(drawer.targetValue) { if (drawer.targetValue == DrawerValue.Open) focus.clearFocus() }

    BackHandler(enabled = drawer.isOpen) { scope.launch { drawer.close() } }
    BackHandler(enabled = !drawer.isOpen && top != null) { vm.pop() }
    // The chat under a search result is not the root of the journey: Back shows the results again.
    BackHandler(enabled = !drawer.isOpen && top == null && searchJourney != null) { vm.returnToSearch() }

    fun closeDrawer() = scope.launch { drawer.close() }

    when (top) {
        is Screen.Search -> {
            SearchScreen(
                search, vm::setQuery, onOpen = vm::openSearchHit, onBack = { vm.pop() },
                initialIndex = searchEntry.index,
                initialOffset = searchEntry.offset,
                requestFocusOnOpen = searchEntry.requestFocus,
                onListPosition = vm::searchScrolled,
            )
            return
        }
        is Screen.Admin -> {
            // A restored Admin route has not yet proved it can use the server.
            if (connection != null && canUseHttp()) {
                AdminScreen(
                    connection.session.admin, remember(connection) { ConnectorsApi(connection.socket) }, top.section,
                    onOpen = { vm.push(Screen.Admin(it)) }, onBack = { vm.pop() },
                    onMainModelChanged = vm::mainModelChanged,
                )
                return
            }
        }
        is Screen.Settings -> {
            SettingsScreen(container, onBack = { vm.pop() }, onLicenses = { vm.push(Screen.Licenses) }, onSignOut = vm::signOut, prepareSignOut = vm::prepareSignOut)
            return
        }
        is Screen.Licenses -> {
            LicensesScreen(onBack = { vm.pop() })
            return
        }
        is Screen.ServerEdit -> {
            ServerEditScreen(container, top.id, onBack = { vm.pop() }, onSaved = { vm.pop() }, onRemove = vm::removeServer, prepareRemoval = vm::prepareRemoval)
            return
        }
        is Screen.Viewer -> {
            ViewerScreen(top.file, onBack = { vm.pop() })
            return
        }
        null -> Unit
    }

    if (active != null && active.requiresDirectConfirmation) {
        key(active, owner) { PendingServer(vm, active, servers.servers) }
        return
    }

    if (access == Access.SIGN_IN && connection != null) {
        // The browser page, the job and the error belong to this server alone.
        key(connection, owner) { SignInScreen(vm, connection, servers.servers) }
        return
    }

    val retry: () -> Unit = { if (owner != null && connection != null && current()) vm.checkAccess(owner, connection) }
    val controller = chat
    val chatDraft = if (current()) controller?.let { vm.draftOf(it, connection) } else null
    // Discard the collected snapshot on any profile or authorization change.
    val listed = if (chatDraft != null && current()) key(connection, owner) {
        val source = remember(vm, connection, owner) {
            vm.sidebar.map { if (current()) it else SidebarState() }
        }
        source.collectAsStateWithLifecycle(initialValue = SidebarState()).value
    } else SidebarState()
    val saved = if (connection != null && owner != null && !httpActionsEnabled && current()) key(connection, owner) {
        produceState(emptyList<ChatSummary>()) {
            try {
                val chats = connection.session.savedChats(owner)
                connection.session.publish(owner) { if (current()) value = chats }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The regular list can still have a cached page.
            }
        }.value
    } else emptyList()
    val visibleSidebar = if (httpActionsEnabled) listed else listed.copy(
        mode = ListMode.CHATS,
        chats = (listed.chats + saved).distinctBy { it.id },
    )

    val actions = SidebarActions(
        onSearch = { if (canUseHttp()) { vm.showSearch(); closeDrawer() } },
        onNewChat = { if (current() && vm.newChat()) closeDrawer() },
        onOpen = { if (current()) { vm.openChat(it); closeDrawer() } },
        onRename = { id, title -> if (canUseHttp()) vm.renameChat(id, title) },
        onPin = { id, pinned -> if (canUseHttp()) vm.pinChat(id, pinned) },
        onArchive = { id, archived -> if (canUseHttp()) vm.archiveChat(id, archived) },
        onDelete = { id -> if (canUseHttp()) vm.deleteChat(id) },
        onLoadMore = { if (canUseHttp()) vm.loadMoreChats() },
        onRefresh = { if (canUseHttp()) vm.refreshChats() },
        onShowList = { if (canUseHttp()) vm.showList(it) },
        onAdmin = { if (canUseHttp()) { vm.push(Screen.Admin()); closeDrawer() } },
        onSettings = { vm.pushSettings(); closeDrawer() },
        onSwitchServer = { id -> vm.switchServer(id); closeDrawer() },
        onEditServer = { id -> vm.push(Screen.ServerEdit(id)); closeDrawer() },
        canUseHttpNow = ::canUseHttp,
    )

    ModalNavigationDrawer(
        drawerState = drawer,
        gesturesEnabled = true,
        scrimColor = ChatTheme.colors.background.copy(alpha = 0.6f),
        drawerContent = {
            // The drawer is composed while closed too: it follows the id of the chat, not each step of its answer.
            val currentChatId by remember(chat, chatDraft) {
                if (chatDraft != null) chat?.state?.map { it.storedId }?.distinctUntilChanged() ?: flowOf(null) else flowOf(null)
            }.collectAsStateWithLifecycle(null)
            key(active, owner) { Sidebar(visibleSidebar, currentChatId, servers.servers, active, actions, connected = httpActionsEnabled) }
        },
    ) {
        if (controller == null || connection == null || chatDraft == null) {
            Column(Modifier.fillMaxSize().statusBarsPadding()) {
                ChatHeader(
                    title = active?.name ?: "Hermes", model = null, usage = null, modelPending = false,
                    canRename = false, onMenu = { scope.launch { drawer.open() } },
                    onNewChat = { if (current()) vm.newChat() }, onModels = {}, onRename = {}, connected = false,
                )
                if (warning) ReconnectBanner(onRetry = retry)
            }
        } else {
            fun withChatAccess(action: () -> Unit): Boolean = canUseServer {
                if (vm.chat.value !== controller) false else { action(); true }
            }
            fun canUseChatHttp() = vm.chat.value === controller && canUseHttp()
            suspend fun loadRemote(path: String, chatId: String?) = withContext(Dispatchers.IO) {
                if (!canUseChatHttp()) throw IOException(container.strings.get(R.string.error_connection_failed))
                val file = container.attachments.get(connection.session, path, chatId)
                if (!current() || vm.chat.value !== controller) throw IOException(container.strings.get(R.string.error_connection_failed))
                file
            }
            key(connection, owner) {
                ChatScreen(
                    controller = controller,
                    settings = settings,
                    serverName = connection.session.profile.name,
                    connected = actionsEnabled,
                    onMenu = { scope.launch { drawer.open() } },
                    onNewChat = { if (current()) vm.newChat() },
                    openFile = { path ->
                        if (canUseChatHttp()) {
                            val chatId = controller.state.value.storedId
                            vm.push(Screen.Viewer(ViewerFile(path.substringAfterLast('/'), null) { loadRemote(path, chatId) }))
                        }
                    },
                    loadFile = { path ->
                        try { loadRemote(path, controller.state.value.storedId) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { null }
                    },
                    loadModels = { connection.session.admin.modelOptions() },
                    refreshModels = { connection.session.admin.modelOptions(refresh = true) },
                    openLocal = { attachment -> if (current()) vm.openLocalFile(container.attachments.put(attachment.name, attachment.bytes), attachment.name, attachment.mime) },
                    onShown = vm::chatShown,
                    draft = chatDraft,
                    shared = vm.shared.collectAsStateWithLifecycle().value,
                    onSharedTaken = vm::sharedTaken,
                    showReconnectWarning = warning,
                    retryAccess = retry,
                    canUseServerNow = { withChatAccess {} },
                    withModelAccess = ::withChatAccess,
                    remoteFilesEnabled = httpActionsEnabled,
                )
            }
        }
    }
}

/** Read the saved transcript without opening a session, loading remote images or following links. */
@Composable
private fun PendingServer(vm: MainViewModel, profile: ServerProfile, servers: List<ServerProfile>) {
    val app = vm.container
    val owner = app.lifetime.owner(profile.id)
    val address = normalizeBaseUrl(profile.baseUrl)?.toHttpUrlOrNull()?.toString()
    var saved by remember { mutableStateOf(emptyList<ChatSummary>()) }
    var selected by remember { mutableStateOf<String?>(null) }
    var messages by remember { mutableStateOf(emptyList<ChatItem>()) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(selected) {
        if (address == null) return@LaunchedEffect
        val id = selected
        failed = false
        try {
            withContext(Dispatchers.IO) {
                app.lifetime.withOwner(owner) {
                    val prefix = app.lifetime.historyPrefix(owner, address)
                    if (id == null) saved = app.responses.savedChats(profile.id, prefix)
                    else messages = transcriptOf(app.responses.saved(profile.id, prefix + id)?.second?.rows.orEmpty())
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    if (selected != null) {
        BackHandler { selected = null }
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
            TextButton(onClick = { selected = null }) { Text(stringResource(R.string.common_back)) }
            if (failed) Text(stringResource(R.string.setup_local_read_failed), color = ChatTheme.colors.dangerText)
            LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(messages) { item ->
                    when (item) {
                        is ChatItem.User -> Text(item.text, color = ChatTheme.colors.secondaryText)
                        is ChatItem.Assistant -> Text(item.text, color = ChatTheme.colors.text)
                        else -> Unit
                    }
                }
            }
        }
        return
    }
    RecoveryScaffold(vm, profile, servers) {
        Text(profile.name, color = ChatTheme.colors.text, fontSize = 24.sp)
        Text(stringResource(R.string.setup_direct_notice), color = ChatTheme.colors.secondaryText)
        Button(onClick = { vm.push(Screen.ServerEdit(profile.id)) }) { Text(stringResource(R.string.setup_server_settings)) }
        // A different address must not inherit the old server’s credentials.
        TextButton(onClick = { vm.push(Screen.ServerEdit(null)) }) { Text(stringResource(R.string.sidebar_add_server)) }
        if (failed) Text(stringResource(R.string.setup_local_read_failed), color = ChatTheme.colors.dangerText)
        saved.forEach { chat ->
            TextButton(onClick = { messages = emptyList(); selected = chat.id }) { Text(chat.label.ifBlank { chat.id }, maxLines = 2) }
        }
    }
}

/**
 * The recovery screens: the server on them does not work, so the way to another saved server and to
 * the local settings stays on the screen, under the content and outside its scroll.
 */
@Composable
private fun RecoveryScaffold(
    vm: MainViewModel,
    profile: ServerProfile,
    servers: List<ServerProfile>,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .heightIn(min = maxHeight)
                    .padding(horizontal = 32.dp, vertical = 24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
                content = content,
            )
        }
        HorizontalDivider(color = ChatTheme.colors.divider)
        ServerFooter(
            servers = servers,
            active = profile,
            onSwitchServer = vm::switchServer,
            onEditServer = { vm.push(Screen.ServerEdit(it)) },
            onSettings = { vm.pushSettings() },
        )
    }
}

@Composable
private fun SignInScreen(vm: MainViewModel, connection: Connection, servers: List<ServerProfile>) {
    val colors = ChatTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val profile = connection.session.profile
    var job by remember { mutableStateOf<Job?>(null) }
    var webUrl by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    fun start(inApp: Boolean) {
        if (vm.connection.value !== connection || vm.access.value != Access.SIGN_IN) return
        error = null
        val signIn = vm.captureSignIn()
        job = scope.launch {
            try {
                signIn { url ->
                    if (inApp) webUrl = url else CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(context, Uri.parse(url))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            } finally {
                webUrl = null
                job = null
            }
        }
    }

    val url = webUrl
    if (url != null) {
        WebSignIn(url, onCancel = { job?.cancel() })
        return
    }
    RecoveryScaffold(vm, profile, servers) {
        Text(stringResource(R.string.setup_signin_title, profile.name), color = colors.text, fontSize = 24.sp, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.setup_signin_browser_hint),
            color = colors.secondaryText, textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        Button(
            enabled = job == null,
            colors = ButtonDefaults.buttonColors(containerColor = colors.contrast, contentColor = colors.onContrast),
            onClick = { start(inApp = false) },
        ) { if (job != null) CircularProgressIndicator(Modifier.height(18.dp), strokeWidth = 2.dp) else Text(stringResource(R.string.setup_signin)) }
        TextButton(enabled = job == null, onClick = { start(inApp = true) }) {
            Text(stringResource(R.string.setup_signin_inapp))
        }
        if (job != null) TextButton(onClick = { job?.cancel() }) { Text(stringResource(R.string.setup_signin_cancel)) }
        error?.let {
            Spacer(Modifier.height(12.dp))
            Text(it, color = colors.dangerText, textAlign = TextAlign.Center)
        }
        TextButton(onClick = { vm.push(Screen.ServerEdit(profile.id)) }) { Text(stringResource(R.string.setup_server_settings)) }
    }
}
