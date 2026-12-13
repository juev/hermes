package org.evsyukov.hermes.ui.setup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.evsyukov.hermes.R
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.evsyukov.hermes.AppContainer
import org.evsyukov.hermes.data.server.ServerProfile
import org.evsyukov.hermes.data.server.ServerSession
import org.evsyukov.hermes.data.server.baseClient
import org.evsyukov.hermes.data.server.normalizeBaseUrl
import org.evsyukov.hermes.ui.theme.ChatTheme

/** Adds or edits a server; the first run of the app starts here with [onBack] null. */
@Composable
fun ServerEditScreen(
    container: AppContainer,
    id: String?,
    onBack: (() -> Unit)?,
    onSaved: () -> Unit,
    onRemove: suspend (ServerProfile) -> Boolean,
    draft: ServerProfile? = null,
    prepareRemoval: ((ServerProfile) -> suspend () -> Boolean)? = null,
) {
    val servers by container.servers.state.collectAsStateWithLifecycle()
    val existing = servers.servers.firstOrNull { it.id == id }
    ServerEditContent(
        existing = existing,
        draft = draft,
        servers = servers.servers,
        onCheck = { check(container, it) },
        onSave = { profile ->
            if (existing != null && existing.requiresDirectConfirmation) container.servers.confirmDirect(existing)
            else container.servers.save(profile)
        },
        onDelete = onRemove,
        prepareRemoval = prepareRemoval,
        onBack = onBack,
        onSaved = onSaved,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ServerEditContent(
    existing: ServerProfile?,
    draft: ServerProfile?,
    servers: List<ServerProfile>,
    onCheck: suspend (ServerProfile) -> String,
    onSave: suspend (ServerProfile) -> Unit,
    onDelete: suspend (ServerProfile) -> Boolean,
    onBack: (() -> Unit)?,
    onSaved: () -> Unit,
    prepareRemoval: ((ServerProfile) -> suspend () -> Boolean)? = null,
) {
    // A server from a link fills the form; the user still checks and saves it.
    val source = draft ?: existing
    var name by remember(source) { mutableStateOf(source?.name ?: "Hermes") }
    var url by remember(source) { mutableStateOf(source?.baseUrl ?: "") }

    val pending = existing?.requiresDirectConfirmation == true
    var checking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    // The profile the remove dialog was opened for; it is dropped if the form moves to another one.
    var deleteTarget by remember { mutableStateOf<ServerProfile?>(null) }
    var deleting by remember { mutableStateOf(false) }
    var deleteError by remember { mutableStateOf<String?>(null) }
    val currentExisting by rememberUpdatedState(existing)
    val scope = rememberCoroutineScope()
    val resources by rememberUpdatedState(LocalResources.current)

    LaunchedEffect(existing?.id) {
        val target = deleteTarget ?: return@LaunchedEffect
        if (existing?.id != target.id) {
            deleteTarget = null
            deleteError = null
        }
    }

    fun profile() = ServerProfile(
        id = existing?.id ?: draft?.id ?: UUID.randomUUID().toString(),
        name = name.trim().ifEmpty { "Hermes" },
        baseUrl = normalizeBaseUrl(url) ?: url.trim(),
    )

    val valid = normalizeBaseUrl(url) != null

    Scaffold(
        containerColor = ChatTheme.colors.background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(if (existing == null) R.string.setup_new_server else R.string.setup_server), fontSize = 18.sp) },
                navigationIcon = {
                    if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.common_back)) }
                },
                actions = {
                    if (existing != null && servers.size > 1) {
                        IconButton(enabled = !deleting, onClick = {
                            deleteError = null
                            deleteTarget = existing
                        }) {
                            Icon(Icons.Outlined.Delete, stringResource(R.string.setup_delete_server))
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = ChatTheme.colors.background),
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (onBack == null) {
                Text(stringResource(R.string.setup_title), fontSize = 26.sp, color = ChatTheme.colors.text)
                Text(
                    stringResource(R.string.setup_intro),
                    color = ChatTheme.colors.secondaryText,
                )
            }
            OutlinedTextField(name, { name = it }, readOnly = pending, label = { Text(stringResource(R.string.setup_name)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(
                url, { url = it }, readOnly = pending,
                label = { Text(stringResource(R.string.setup_address)) },
                placeholder = { Text("https://hermes.example.org") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )

            if (pending) {
                Text(stringResource(R.string.setup_direct_notice), color = ChatTheme.colors.secondaryText)
            }
            Spacer(Modifier.height(4.dp))
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(
                    enabled = valid && !pending && !checking,
                    onClick = {
                        checking = true
                        result = null
                        scope.launch {
                            result = onCheck(profile())
                            checking = false
                        }
                    },
                ) {
                    if (checking) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp) else Text(stringResource(R.string.setup_check))
                }
                Button(
                    enabled = valid,
                    colors = ButtonDefaults.buttonColors(containerColor = ChatTheme.colors.contrast, contentColor = ChatTheme.colors.onContrast),
                    onClick = {
                        scope.launch {
                            try {
                                onSave(profile())
                                onSaved()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                result = resources.getString(R.string.setup_save_failed)
                            }
                        }
                    },
                ) { Text(stringResource(if (pending) R.string.setup_confirm_direct else R.string.common_save)) }
            }
            result?.let { Text(it, color = ChatTheme.colors.secondaryText) }
            Spacer(Modifier.height(24.dp))
        }
    }
    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = {
                if (!deleting) {
                    deleteTarget = null
                    deleteError = null
                }
            },
            title = { Text(stringResource(R.string.setup_remove_confirm_title, target.name)) },
            text = {
                Column {
                    Text(stringResource(R.string.setup_remove_confirm_text))
                    deleteError?.let {
                        Text(it, color = ChatTheme.colors.danger, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !deleting,
                    onClick = {
                        if (deleting) return@TextButton
                        // The dialog names one profile; a form switched to another is left alone.
                        if (currentExisting?.id != target.id) {
                            deleteTarget = null
                            deleteError = null
                            return@TextButton
                        }
                        deleting = true
                        deleteError = null
                        val action = prepareRemoval?.invoke(target) ?: { onDelete(target) }
                        scope.launch {
                            try {
                                if (action()) {
                                    deleteTarget = null
                                    val moved = currentExisting
                                    // A removal that ends late must not pop the screen of another server.
                                    if (moved == null || moved.id == target.id) onBack?.invoke()
                                } else {
                                    deleteError = resources.getString(R.string.setup_remove_failed, target.name)
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                deleteError = resources.getString(R.string.setup_remove_failed, target.name)
                            } finally {
                                deleting = false
                            }
                        }
                    },
                ) { Text(stringResource(R.string.setup_remove_confirm_action), color = ChatTheme.colors.danger) }
            },
            dismissButton = {
                TextButton(enabled = !deleting, onClick = {
                    deleteTarget = null
                    deleteError = null
                }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }
}

private suspend fun check(container: AppContainer, profile: ServerProfile): String = try {
    val session = ServerSession(profile, baseClient(), container.servers, container.strings)
    val info = session.authInfo()
    buildString {
        append(container.strings.get(R.string.setup_check_ok))
        info.version?.let { append(container.strings.get(R.string.setup_check_version, it)) }
        append(". ")
        append(
            when {
                !info.required -> container.strings.get(R.string.setup_check_no_auth)
                info.nativePkce -> container.strings.get(R.string.setup_check_auth_via, info.providers.joinToString().ifEmpty { container.strings.get(R.string.setup_check_browser) })
                else -> container.strings.get(R.string.setup_check_unsupported)
            },
        )
    }
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    container.strings.get(R.string.setup_check_failed, e.message ?: e.javaClass.simpleName)
}
