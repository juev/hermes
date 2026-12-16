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
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.evsyukov.hermes.R
import org.evsyukov.hermes.data.remote.HermesException
import org.evsyukov.hermes.data.server.ServerSession
import org.evsyukov.hermes.data.server.WorkOwner
import org.evsyukov.hermes.ui.admin.AdminScaffold
import org.evsyukov.hermes.ui.admin.ConfirmDialog
import org.evsyukov.hermes.ui.theme.ChatTheme

private fun JsonObject.field(key: String): String =
    requireNotNull((get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content)

private class Document(val name: String, val label: Int) {
    val path = "api/plugins/hermes-profile-files/files/$name"
    var original by mutableStateOf("")
    var draft by mutableStateOf("")
    var revision: String? by mutableStateOf(null)
    var status by mutableIntStateOf(0)
    var loading by mutableStateOf(true)
    var saving by mutableStateOf(false)
    val dirty get() = original != draft

    suspend fun load(session: ServerSession, owner: WorkOwner) {
        try {
            val answer = session.http.getJson(owner, path).jsonObject
            original = answer.field("text")
            draft = original
            revision = answer.field("revision").also { require(it.isNotEmpty()) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            status = if ((e as? HermesException)?.status == 404) R.string.profile_unsupported else R.string.profile_load_failed
        } finally {
            loading = false
        }
    }

    suspend fun save(session: ServerSession, owner: WorkOwner) {
        if (saving || !dirty || revision == null) return
        saving = true
        val submitted = draft
        try {
            val body = buildJsonObject { put("text", submitted); put("revision", revision) }
            val answer = session.http.postJsonOnce(path, body, owner).jsonObject
            status = when (answer.field("sync")) {
                "pushed" -> R.string.profile_pushed
                "committed" -> R.string.profile_committed
                "not_committed" -> R.string.profile_not_committed
                "local", "unchanged" -> R.string.profile_saved
                else -> error("Unknown save result")
            }
            revision = answer.field("revision").also { require(it.isNotEmpty()) }
            original = submitted
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            status = when ((e as? HermesException)?.status) {
                409 -> R.string.profile_conflict
                401, 403, 404, 413, 422 -> R.string.profile_refused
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
        listOf(Document("SOUL.md", R.string.profile_soul), Document("MEMORY.md", R.string.profile_memory), Document("USER.md", R.string.profile_user))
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
        loading = busy || files.any { it.loading }, onRefresh = if (busy) null else ({ leave { refresh++ } }),
    ) {
        Column(Modifier.imePadding().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(session.profile.name, color = ChatTheme.colors.secondaryText)
            Text(stringResource(R.string.profile_hint))
            for (file in files) {
                LaunchedEffect(file) { file.load(session, owner) }
                OutlinedTextField(
                    value = file.draft,
                    onValueChange = { file.draft = it; file.status = 0 },
                    label = { Text(stringResource(file.label)) },
                    enabled = file.revision != null && !file.saving,
                    minLines = 4, maxLines = 12, modifier = Modifier.fillMaxWidth(),
                )
                if (file.status != 0) {
                    Text(stringResource(file.status), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
                Button(onClick = { scope.launch { file.save(session, owner) } }, enabled = file.dirty && !busy) {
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
