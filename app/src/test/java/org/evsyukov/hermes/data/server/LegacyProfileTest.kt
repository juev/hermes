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
class LegacyProfileTest {
    @Test fun `a legacy channel preference keeps its profile and credentials on read and save`() = runBlocking<Unit> {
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
                    "servers":[{"id":"old","name":"Home","baseUrl":"https://dashboard.example",
                        "proxy":{"type":"TAILSCALE"},"tailnet":{"controlUrl":"https://control.example","authKey":"test-key","hostname":"phone"},
                        "androidChannel":true}],
                    "activeId":"old","tokens":{"old":{"accessToken":"test-access","refreshToken":"test-refresh"}}
                }""".trimIndent()
            }
            val store = ServerStore(app, cipher, scope, serverData = backing)
            val state = store.load()
            val profile = checkNotNull(state.active)
            assertThat(profile.url).isNull()
            assertThat(profile.id).isEqualTo("old")
            assertThat(profile.name).isEqualTo("Home")
            assertThat(profile.baseUrl).isEqualTo("https://dashboard.example")
            assertThat(state.tokens["old"]).isEqualTo(Tokens("test-access", "test-refresh"))
            store.save(profile)
            assertThat(store.load()).isEqualTo(state)
            assertThat(backing.data.first()[key]).doesNotContain("androidChannel")
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
            check(!file.exists() || file.delete())
        }
    }
}
