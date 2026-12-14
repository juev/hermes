package org.evsyukov.hermes.data.server

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.evsyukov.hermes.data.auth.TokenCipher
import org.evsyukov.hermes.data.auth.Tokens

private val Context.serverStore by preferencesDataStore(name = "servers")

/** What the durable state says: real content, or that the sealed value cannot be read at all. */
internal sealed interface Persisted {
    data class Known(val state: ServerState) : Persisted
    data object Unreadable : Persisted
}

/** Everything the app keeps about its servers; sealed as a whole, since it holds credentials. */
@Serializable
data class ServerState(
    val servers: List<ServerProfile> = emptyList(),
    val activeId: String? = null,
    val tokens: Map<String, Tokens> = emptyMap(),
    val historyIds: Map<String, String> = emptyMap(),
) {
    val active: ServerProfile? get() = servers.firstOrNull { it.id == activeId } ?: servers.firstOrNull()
}

class ServerStore(private val context: Context, private val cipher: TokenCipher, scope: CoroutineScope, observationData: DataStore<Preferences>? = null, serverData: DataStore<Preferences>? = null) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** The actual backing store; the authority registry is keyed by this identity, not by a tag. */
    internal val backing: DataStore<Preferences> = serverData ?: context.serverStore

    /** The one generation and credential authority of [backing], shared by every wrapper. */
    val authority: ProfileLifetime = ProfileLifetime.forStore(backing)
    val observations = org.evsyukov.hermes.chat.LocalObservationStore(context, authority, observationData)

    private val _loaded = MutableStateFlow(false)

    /** False until the state was read from disk once; the first screen waits for it. */
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    /** A cold-start notification belongs to the first profile on disk, not the first one online. */
    internal var initialActiveId: String? = null
        private set

    val state: StateFlow<ServerState> = backing.data
        .map { prefs ->
            val sealed = prefs[KEY] ?: return@map ServerState()
            val decoded = open(sealed) ?: return@map ServerState()
            if (decoded.legacy) {
                try {
                    backing.edit { current ->
                        // Do not overwrite a newer profile or credential write during migration.
                        if (current[KEY] == sealed) current[KEY] = seal(decoded.state)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    android.util.Log.w("ServerStore", "Could not retire old route data; will retry on next load")
                }
            }
            decoded.state
        }
        .onEach {
            if (!_loaded.value) initialActiveId = it.active?.id
            _loaded.value = true
        }
        .stateIn(scope, SharingStarted.Eagerly, ServerState())

    /** The state as it is on disk, for callers that run before [state] has loaded. */
    suspend fun load(): ServerState = backing.data.first()[KEY]?.let(::open)?.state ?: ServerState()

    /**
     * The durable state for recovery after a failed write. Unlike [load], an undecryptable or
     * malformed value is not reported as an empty state: absent, present and unreadable are three
     * different answers, and only a readable value can decide whether a write reached the disk.
     */
    internal suspend fun loadDurable(): Persisted = try {
        val raw = backing.data.first()[KEY]
        if (raw == null) {
            Persisted.Known(ServerState())
        } else {
            Persisted.Known(decode(raw).state)
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Persisted.Unreadable
    }

    /**
     * The writer of profile metadata. It runs under the authority gate, and the
     * authority never rebinds an existing generation here: credentials change only through an
     * auth transition that publishes a new owner.
     */
    private suspend fun update(change: (ServerState) -> ServerState) = authority.updateProfiles(this) {
        updateNow(change)
    }

    private suspend fun updateNow(change: (ServerState) -> ServerState) {
        backing.edit { prefs ->
            val current = prefs[KEY]?.let(::open)?.state ?: ServerState()
            prefs[KEY] = seal(change(current))
        }
    }

    suspend fun save(profile: ServerProfile, makeActive: Boolean = true) = update { state ->
        if (state.servers.any { it.id == profile.id && it.requiresDirectConfirmation }) return@update state
        val others = state.servers.filterNot { it.id == profile.id }
        val ids = if (others.size == state.servers.size) state.historyIds + (profile.id to java.util.UUID.randomUUID().toString()) else state.historyIds
        state.copy(servers = others + profile, activeId = if (makeActive) profile.id else state.activeId, historyIds = ids)
    }

    suspend fun confirmDirect(expected: ServerProfile) = update { state ->
        if (!expected.requiresDirectConfirmation || expected !in state.servers) return@update state
        state.copy(servers = state.servers.map {
            if (it == expected) it.copy(requiresDirectConfirmation = false) else it
        }, activeId = expected.id)
    }

    suspend fun remove(id: String, expected: WorkOwner = authority.owner(id)): NativeResult {
        val result = authority.removeProfile(this, id, expected)
        if (result !is NativeResult.Applied) return result
        var error: Exception? = result.cleanupError
        val cleaned = authority.withRemoval(id, result.owner.generation) {
            try { observations.clearAdmitted(id) }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (failure: Exception) { val first = error; if (first == null) error = failure else first.addSuppressed(failure) }
            true
        }
        return result.copy(cleanupError = error, cleanupSuperseded = result.cleanupSuperseded || cleaned == null)
    }

    suspend fun activate(id: String) = update { it.copy(activeId = id) }

    /**
     * An authorization that did not come through a native session. It is not a raw setter: the
     * authority gives the bytes a fresh generation, so an API that captured the previous owner
     * cannot send them, and a removed profile is rejected.
     */
    suspend fun setTokens(serverId: String, tokens: Tokens): NativeResult =
        authority.authorizeExternal(this, serverId, tokens)

    /**
     * Writes the credential field of the persisted state, re-reading the state it joins, so a
     * profile edit made before this write is preserved. The one raw credential writer;
     * backend callers must hold the authority gate.
     */
    @Volatile
    internal var afterCredentialWrite: (suspend () -> Unit)? = null

    internal suspend fun writeCredentialsNow(serverId: String, tokens: Tokens?, historyId: String? = null) {
        backing.edit { prefs ->
            val current = prefs[KEY]?.let(::open)?.state ?: ServerState()
            val updated = current.copy(
                tokens = if (tokens == null) current.tokens - serverId else current.tokens + (serverId to tokens),
                historyIds = if (historyId == null) current.historyIds else current.historyIds + (serverId to historyId),
            )
            prefs[KEY] = seal(updated)
        }
        afterCredentialWrite?.invoke()
    }

    /** Removes a profile, its credentials and its active selection in one serialized edit. */
    internal suspend fun deleteProfileNow(id: String) = updateNow { state ->
        val rest = state.servers.filterNot { it.id == id }
        state.copy(servers = rest, tokens = state.tokens - id, historyIds = state.historyIds - id, activeId = if (state.activeId == id) rest.firstOrNull()?.id else state.activeId)
    }

    private fun seal(state: ServerState) = cipher.encrypt(json.encodeToString(ServerState.serializer(), state))

    private data class Decoded(val state: ServerState, val legacy: Boolean)

    private fun decode(sealed: String): Decoded {
        val root = json.parseToJsonElement(cipher.decrypt(sealed)).jsonObject
        val state = json.decodeFromJsonElement(ServerState.serializer(), root)
        val entries = root["servers"]?.jsonArray ?: return Decoded(state, false)
        if (entries.none { "proxy" in it.jsonObject || "tailnet" in it.jsonObject }) return Decoded(state, false)
        val profiles = state.servers.mapIndexed { index, profile ->
            val proxy = entries[index].jsonObject["proxy"]
            if (proxy == null || (proxy as? JsonObject)?.get("type") == JsonPrimitive("NONE")) profile
            else profile.copy(requiresDirectConfirmation = true)
        }
        return Decoded(state.copy(servers = profiles), true)
    }

    private fun open(sealed: String): Decoded? = try {
        decode(sealed)
    } catch (e: Exception) {
        // A key lost with a restore to a new phone: the servers are entered again.
        null
    }

    private companion object {
        val KEY = stringPreferencesKey("state")
    }
}
