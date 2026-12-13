package org.evsyukov.hermes.data.server

import android.app.Application
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.evsyukov.hermes.data.auth.TokenCipher
import org.evsyukov.hermes.data.auth.Tokens
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class RouteCapabilityTest {
    @Test fun `upgrade strips route secrets and preserves access only for direct profiles`() = runBlocking<Unit> {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val file = File.createTempFile("legacy-profile-", ".preferences_pb", app.cacheDir)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val backing = PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
        val cipher = object : TokenCipher {
            override fun encrypt(plain: String) = plain
            override fun decrypt(sealed: String) = sealed
        }
        try {
            val key = stringPreferencesKey("state")
            backing.edit {
                it[key] = """{
                    "servers":[
                        {"id":"a","name":"A","baseUrl":"https://a.example","proxy":{"type":"NONE","password":"unused"}},
                        {"id":"b","name":"B","baseUrl":"https://b.example","proxy":{"type":"HTTP","password":"obsolete"}},
                        {"id":"c","name":"C","baseUrl":"https://c.example","proxy":{"type":"SOCKS5"}},
                        {"id":"d","name":"D","baseUrl":"https://d.example","proxy":{"type":"TAILSCALE"},"tailnet":{"authKey":"obsolete"}},
                        {"id":"e","name":"E","baseUrl":"https://e.example","proxy":{"type":"unknown"}},
                        {"id":"f","name":"F","baseUrl":"https://f.example"}
                    ],
                    "activeId":"b","tokens":{"b":{"accessToken":"test-access","refreshToken":"test-refresh"}},
                    "historyIds":{"b":"saved-history"}
                }""".trimIndent()
            }
            val store = ServerStore(app, cipher, scope, serverData = backing)
            val state = store.state.first { it.servers.isNotEmpty() }
            assertThat(state.servers.filter { it.url != null }.map { it.id }).containsExactly("a", "f")
            assertThat(state.servers.map { it.id }).containsExactly("a", "b", "c", "d", "e", "f").inOrder()
            assertThat(state.activeId).isEqualTo("b")
            assertThat(state.historyIds["b"]).isEqualTo("saved-history")
            assertThat(state.tokens["b"]).isEqualTo(Tokens("test-access", "test-refresh"))
            val raw = checkNotNull(backing.data.first()[key])
            for (field in listOf("proxy", "tailnet", "obsolete", "unused")) assertThat(raw).doesNotContain(field)
            assertThat(store.loadDurable()).isEqualTo(Persisted.Known(state))
            val pending = checkNotNull(state.active)
            store.activate("c")
            store.save(pending.copy(requiresDirectConfirmation = false))
            assertThat(store.load().active?.url).isNull()
            store.confirmDirect(pending.copy(baseUrl = "https://other.example"))
            assertThat(store.load().active?.url).isNull()
            store.confirmDirect(pending)
            val restored = store.load()
            assertThat(restored.active?.url.toString()).isEqualTo("https://b.example/")
            assertThat(restored.tokens).isEqualTo(state.tokens)
            assertThat(restored.historyIds).isEqualTo(state.historyIds)
            assertThat(restored.servers.first { it.id == "c" }.url).isNull()
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
            check(!file.exists() || file.delete())
        }
    }
}
