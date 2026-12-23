package org.evsyukov.hermes.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.evsyukov.hermes.R
import org.evsyukov.hermes.chat.ApprovalKind
import org.evsyukov.hermes.chat.Prompt
import org.evsyukov.hermes.data.remote.ModelChoices
import org.evsyukov.hermes.data.remote.ModelProvider
import org.evsyukov.hermes.ui.theme.ChatTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive

@Composable
private fun choiceLabel(choice: String): String = when (choice) {
    "once" -> stringResource(R.string.chat_choice_once)
    "session" -> stringResource(R.string.chat_choice_session)
    "always" -> stringResource(R.string.chat_choice_always)
    "deny" -> stringResource(R.string.chat_choice_deny)
    else -> choice
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PromptSheet(
    prompt: Prompt,
    onApproval: (Prompt.Approval, String) -> Unit,
    onSecret: (Prompt.Secret, String?) -> Unit,
    onCancel: (Prompt) -> Unit,
    connected: Boolean = true,
) {
    var value by remember(prompt) { mutableStateOf("") }
    if (!connected) return
    val colors = ChatTheme.colors
    ModalBottomSheet(onDismissRequest = { onCancel(prompt) }, containerColor = colors.background) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).navigationBarsPadding().padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when (prompt) {
                is Prompt.Approval -> {
                    val title = when (val kind = prompt.kind) {
                        ApprovalKind.Command -> stringResource(R.string.chat_approval_title)
                        is ApprovalKind.Tool -> stringResource(R.string.chat_approval_tool_title, kind.name)
                        ApprovalKind.Mcp -> stringResource(R.string.chat_approval_mcp_title)
                    }
                    Text(title, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = colors.text)
                    // The server's question is prose, unlike a command.
                    if (prompt.kind == ApprovalKind.Mcp && prompt.command.isNotBlank()) Text(prompt.command, color = colors.text)
                    if (prompt.description.isNotBlank()) Text(prompt.description, color = colors.secondaryText)
                    if (prompt.kind == ApprovalKind.Command && prompt.command.isNotBlank()) {
                        SelectionContainer {
                            Text(
                                prompt.command,
                                fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = colors.text,
                                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colors.codeBackground)
                                    .heightIn(max = 240.dp).horizontalScroll(rememberScrollState()).padding(12.dp),
                            )
                        }
                    }
                    prompt.choices.filter { it != "deny" }.forEachIndexed { index, choice ->
                        if (index == 0) {
                            Button(
                                onClick = { onApproval(prompt, choice) }, modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(containerColor = colors.contrast, contentColor = colors.onContrast),
                            ) { Text(choiceLabel(choice)) }
                        } else {
                            OutlinedButton(onClick = { onApproval(prompt, choice) }, modifier = Modifier.fillMaxWidth()) { Text(choiceLabel(choice), color = colors.text) }
                        }
                    }
                    TextButton(onClick = { onApproval(prompt, "deny") }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.chat_choice_deny), color = colors.dangerText) }
                }
                is Prompt.Secret -> {
                    Text(stringResource(if (prompt.sudo) R.string.chat_need_sudo else R.string.chat_need_secret), fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = colors.text)
                    Text(prompt.title, color = colors.secondaryText)
                    OutlinedTextField(value, { value = it }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                    Button(
                        onClick = { onSecret(prompt, value) }, enabled = value.isNotEmpty(), modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = colors.contrast, contentColor = colors.onContrast),
                    ) { Text(stringResource(R.string.chat_submit)) }
                    TextButton(onClick = { onSecret(prompt, null) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.chat_refuse)) }
                }
            }
        }
    }
}

/**
 * The providers and models whose provider name/slug or model name contains [query], in the order
 * the server gave. A provider with no matching model is left out, so its heading never sits over an
 * empty list; an empty query gives the whole list back. A provider whose own name matches keeps all
 * of its models so the search can show that provider's choices across collapsed groups.
 */
internal fun matchingProviders(choices: ModelChoices, query: String): List<ModelProvider> {
    val needle = query.trim()
    if (needle.isEmpty()) return choices.providers
    return choices.providers.mapNotNull { provider ->
        if (provider.name.contains(needle, ignoreCase = true) || provider.slug.contains(needle, ignoreCase = true)) {
            provider
        } else {
            val models = provider.models.filter { it.contains(needle, ignoreCase = true) }
            if (models.isEmpty()) null else provider.copy(models = models)
        }
    }
}

/** The provider that owns the chat's current model, or null when an older payload is ambiguous. */
internal fun currentProviderSlug(choices: ModelChoices, current: String?, currentProvider: String?): String? {
    if (!currentProvider.isNullOrBlank()) return currentProvider.takeIf { slug -> choices.providers.any { it.slug == slug } }
    if (current != null) return choices.providers.singleOrNull { current in it.models }?.slug
    choices.provider?.takeIf { slug -> choices.providers.any { it.slug == slug } }?.let { return it }
    choices.providers.firstOrNull { it.current }?.let { return it.slug }
    return null
}

@Composable
internal fun ProviderGroupHeader(label: String, expanded: Boolean, toggle: (() -> Unit)?) {
    val colors = ChatTheme.colors
    val state = stringResource(if (expanded) R.string.chat_models_expanded else R.string.chat_models_collapsed)
    val action = if (toggle == null) Modifier else Modifier
        .clickable(role = Role.Button, onClick = toggle)
        .semantics { stateDescription = state }
    Row(
        Modifier.fillMaxWidth().then(action).heightIn(min = 48.dp).padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = colors.secondaryText, fontSize = 13.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
        if (toggle != null) {
            Icon(if (expanded) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown, null, tint = colors.secondaryText)
        }
    }
}

/** The providers, models and their filter; apart from the sheet so it can be tested on its own. */
@Composable
internal fun ModelList(
    choices: ModelChoices,
    current: String?,
    onPick: (String, String) -> Unit,
    connected: Boolean = true,
    currentProvider: String? = null,
) {
    val colors = ChatTheme.colors
    var query by remember { mutableStateOf("") }
    val currentSlug = remember(choices, current, currentProvider) { currentProviderSlug(choices, current, currentProvider) }
    val markedSlug = remember(choices, current, currentProvider) {
        currentProvider?.takeIf { it.isNotBlank() }
            ?: choices.providers.singleOrNull { current != null && current in it.models }?.slug
    }
    var expansion by remember { mutableStateOf(emptyMap<String, Boolean>()) }
    Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
        // A pick belongs to this chat, may wait for the next turn and does not change the default
        // a new chat starts from; the sheet says so before the list rather than only in settings.
        Text(
            stringResource(R.string.chat_models_scope),
            color = colors.faintText, fontSize = 13.sp,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp).testTag("model-scope"),
        )
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text(stringResource(R.string.chat_models_filter)) },
            singleLine = true,
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { query = "" }) { Icon(Icons.Outlined.Close, stringResource(R.string.search_clear)) }
                }
            },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).testTag("model-filter"),
        )
        val shown = remember(choices, query) { matchingProviders(choices, query) }
        val searching = query.isNotBlank()
        if (shown.isEmpty()) {
            Text(
                stringResource(R.string.chat_models_no_match, query.trim()),
                color = colors.faintText, fontSize = 15.sp, modifier = Modifier.padding(20.dp),
            )
        } else {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 520.dp)) {
                shown.forEach { provider ->
                    val open = expansion[provider.slug] ?: (provider.slug == currentSlug)
                    item(key = "p:${provider.slug}") {
                        ProviderGroupHeader(provider.name, searching || open, if (searching) null else {
                            { expansion = expansion + (provider.slug to !open) }
                        })
                    }
                    if (searching || open) {
                        items(provider.models, key = { "${provider.slug}/$it" }) { model ->
                            Row(
                                Modifier.fillMaxWidth().clickable(enabled = connected) { onPick(provider.slug, model) }.padding(horizontal = 20.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(model, color = colors.text, fontSize = 16.sp, modifier = Modifier.weight(1f))
                                if (provider.slug == markedSlug && model == current) {
                                    Icon(Icons.Outlined.Check, null, tint = colors.text, modifier = Modifier.size(20.dp))
                                }
                            }
                        }
                    }
                }
                item { Spacer(Modifier.size(24.dp)) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelSheet(
    current: String?,
    load: suspend () -> ModelChoices,
    onPick: (String, String) -> Unit,
    onDismiss: () -> Unit,
    connected: Boolean = true,
    currentProvider: String? = null,
    refresh: suspend () -> ModelChoices = load,
    withModelAccess: (() -> Unit) -> Boolean = { action -> connected.also { if (it) action() } },
) {
    val colors = ChatTheme.colors
    var choices by remember { mutableStateOf<ModelChoices?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var refreshRequest by remember { mutableIntStateOf(0) }
    var handledRequest by remember { mutableIntStateOf(0) }

    LaunchedEffect(connected, refreshRequest) {
        val force = refreshRequest != handledRequest
        handledRequest = refreshRequest
        if (!connected || (!force && choices != null) || !withModelAccess {}) {
            loading = false
            return@LaunchedEffect
        }
        loading = true
        try {
            val next = if (force) refresh() else load()
            currentCoroutineContext().ensureActive()
            // Live readiness can change before the sheet receives the new Compose state.
            withModelAccess {
                choices = next
                error = null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            withModelAccess { error = e.message ?: e.javaClass.simpleName }
        } finally {
            if (currentCoroutineContext().isActive) loading = false
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = colors.background) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.common_model),
                fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = colors.text,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = { refreshRequest++ }, enabled = connected && !loading) {
                Icon(Icons.Outlined.Refresh, stringResource(R.string.admin_refresh))
            }
        }
        val result = choices
        when {
            result == null && error != null ->
                Text(stringResource(R.string.chat_models_failed, error.orEmpty()), color = colors.dangerText, modifier = Modifier.padding(20.dp))
            result == null -> CircularProgressIndicator(Modifier.padding(32.dp).align(Alignment.CenterHorizontally))
            else -> {
                error?.let {
                    Text(
                        stringResource(R.string.chat_models_failed, it),
                        color = colors.dangerText,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                    )
                }
                ModelList(result, current, onPick, connected, currentProvider)
            }
        }
    }
}
