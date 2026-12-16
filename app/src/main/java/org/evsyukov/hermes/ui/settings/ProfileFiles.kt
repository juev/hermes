package org.evsyukov.hermes.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import org.evsyukov.hermes.R
import org.evsyukov.hermes.data.remote.HermesException
import org.evsyukov.hermes.data.remote.ProfileDocuments
import org.evsyukov.hermes.data.server.ServerSession
import org.evsyukov.hermes.data.server.WorkOwner
import org.evsyukov.hermes.ui.admin.AdminScaffold
import org.evsyukov.hermes.ui.admin.ConfirmDialog
import org.evsyukov.hermes.ui.theme.ChatTheme

private fun loadFailure(e: Exception) =
    if ((e as? HermesException)?.status == 404) R.string.profile_unsupported else R.string.profile_load_failed

private class Entry(text: String) {
    var original by mutableStateOf(text)
    var draft by mutableStateOf(text)
    val dirty get() = draft != original
    val normalized get() = draft.replace("\r\n", "\n").replace('\r', '\n')
    // Python str.strip also treats NEXT LINE as whitespace.
    val memoryText get() = normalized.trim { it.isWhitespace() || it == '\u0085' }
}

private class Document(val name: String, val label: Int, val source: String? = null, val agents: Boolean = false) {
    var entries by mutableStateOf(emptyList<Entry>())
    var status by mutableIntStateOf(0)
    var saving by mutableStateOf(false)
    val dirty get() = entries.any { it.dirty }

    suspend fun load(read: suspend () -> List<String>) {
        try {
            val texts = read()
            require(texts.distinct().size == texts.size)
            entries = texts.map(::Entry)
            if (entries.isEmpty()) status = R.string.profile_empty
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            status = loadFailure(e)
        }
    }

    suspend fun save(api: ProfileDocuments, profile: String) {
        val changed = entries.filter { it.dirty }
        if (saving || changed.isEmpty()) return
        saving = true
        status = 0
        var confirmed = 0
        try {
            if (api.current() != profile) throw HermesException(409, "Profile changed")
            if (source == null) {
                val entry = entries.single()
                val text = entry.normalized
                if (text != entry.original) {
                    if (agents) api.saveAgents(profile, entry.original, text) else api.saveSoul(profile, entry.original, text)
                }
                entry.original = text
                entry.draft = text
            } else {
                val edits = changed.associate { it.original to it.memoryText }
                // The server reads UTF-8 with BOM stripping, which can erase the first entry.
                if (edits.values.any { it.startsWith('\uFEFF') }) {
                    status = R.string.profile_bom
                    return
                }
                if (edits.values.any { it.isEmpty() || it.lineSequence().any { line -> line == "§" } } ||
                    entries.map { it.memoryText }.distinct().size != entries.size) {
                    status = R.string.profile_invalid
                    return
                }
                val byText = changed.associateBy { it.original }
                api.saveEntries(profile, source, edits.filter { it.key != it.value }) { original ->
                    val entry = byText.getValue(original)
                    entry.original = edits.getValue(original)
                    entry.draft = entry.original
                    confirmed++
                }
                for (entry in changed) entry.draft = entry.original
            }
            status = R.string.profile_saved
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            status = if (confirmed > 0) R.string.profile_partial else when ((e as? HermesException)?.status) {
                409 -> R.string.profile_conflict
                400, 401, 403, 404, 413, 422 -> R.string.profile_refused
                else -> R.string.profile_unknown
            }
        } finally {
            saving = false
        }
    }
}

@Composable
internal fun ProfileFiles(session: ServerSession, owner: WorkOwner, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    // Keep private text in this editor only, never in the response cache or saved instance state.
    val files = remember(session, owner, refresh) {
        listOf(
            Document("SOUL.md", R.string.profile_soul),
            Document("AGENTS.md", R.string.profile_agents, agents = true),
            Document("MEMORY.md", R.string.profile_memory, "memory"),
            Document("USER.md", R.string.profile_user, "profile"),
        )
    }
    val api = remember(session, owner) { ProfileDocuments(session.http, owner) }
    var profile by remember(files) { mutableStateOf("") }
    var loading by remember(files) { mutableStateOf(true) }
    LaunchedEffect(files) {
        try {
            profile = api.current()
            supervisorScope {
                val graph = async { api.graph(profile) }
                for (file in files) launch {
                    file.load {
                        val source = file.source
                        if (source == null) listOfNotNull(if (file.agents) api.agents(profile) else api.soul(profile))
                        else api.entries(profile, source, graph.await()[source].orEmpty())
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            files.forEach { it.status = loadFailure(e) }
        } finally {
            loading = false
        }
    }
    val busy = files.any { it.saving }
    var discard by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun leave(action: () -> Unit) {
        if (files.any { it.saving }) return
        if (files.any { it.dirty }) discard = action else action()
    }
    BackHandler { leave(onBack) }
    AdminScaffold(
        stringResource(R.string.profile_files), onBack = { leave(onBack) },
        loading = busy || loading, onRefresh = if (busy) null else ({ leave { refresh++ } }),
    ) {
        Column(Modifier.imePadding().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(listOf(session.profile.name, profile).filter { it.isNotEmpty() }.joinToString(" · "), color = ChatTheme.colors.secondaryText)
            Text(stringResource(R.string.profile_hint))
            for (file in files) {
                Text(stringResource(file.label))
                for ((index, entry) in file.entries.withIndex()) {
                    OutlinedTextField(
                        value = entry.draft,
                        onValueChange = { if (!file.saving) { entry.draft = it; file.status = 0 } },
                        label = { Text(if (file.source == null) file.name else stringResource(R.string.profile_entry, file.name, index + 1)) },
                        enabled = !file.saving,
                        minLines = if (file.source == null) 5 else 2, maxLines = 12, modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (file.status != 0) {
                    Text(stringResource(file.status), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
                Button(onClick = { scope.launch { file.save(api, profile) } }, enabled = file.dirty && !busy) {
                    Text(stringResource(R.string.profile_save, file.name))
                }
            }
        }
    }
    discard?.let { action ->
        ConfirmDialog(stringResource(R.string.profile_discard_title), stringResource(R.string.profile_discard_hint),
            stringResource(R.string.profile_discard), onConfirm = action, onDismiss = { discard = null })
    }
}
