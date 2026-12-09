package org.evsyukov.hermes.push

import android.app.Application
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.evsyukov.hermes.AppStrings
import org.evsyukov.hermes.data.auth.TokenCipher
import org.evsyukov.hermes.data.server.ServerProfile
import org.evsyukov.hermes.data.server.ServerSession
import org.evsyukov.hermes.testing.ChatTestResources
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class PushChannelTest {
    @Test
    fun `an obsolete mode marker does not retire a valid push endpoint`() = runBlocking<Unit> {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val resources = ChatTestResources()
        val server = MockWebServer()
        val file = File.createTempFile("push-retirement-", ".preferences_pb", app.cacheDir)
        val backing = PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
        server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse = MockResponse.Builder().body(
                if (request.url.encodedPath.endsWith("/key")) """{"key":"fixture-vapid"}"""
                else """{"ok":true}"""
            ).build()
        }
        server.start()
        try {
            val profile = ServerProfile("push-retirement", "Dashboard", server.url("/").toString())
            backing.edit {
                it[stringPreferencesKey("endpoint:${profile.id}")] = "https://push.example/old-phone"
                it[stringPreferencesKey("mode:${profile.id}")] = "api_server"
            }
            val cipher = object : TokenCipher {
                override fun encrypt(plain: String) = plain
                override fun decrypt(sealed: String) = sealed
            }
            val store = resources.store(app, cipher, scope, profile)
            val session = ServerSession(profile, OkHttpClient(), store, AppStrings(app.resources))
            val distributor = object : PushDistributor {
                override fun installed() = listOf(Distributor("fixture", "Fixture distributor"))
                override fun saved() = "fixture"
                override fun save(packageName: String) {}
                override fun register(instance: String, name: String, vapid: String) = true
                override fun unregister(instance: String) {}
            }
            val manager = PushManager(app, distributor, { session }, { true }, backing)
            manager.reconcile()
            manager.onNewEndpoint(profile.id, "https://push.example/old-phone", "fixture-public", "fixture-auth")
            assertThat(server.takeRequest().url.encodedPath).isEqualTo("/api/plugins/hermes-push/key")
            assertThat(server.takeRequest().url.encodedPath).isEqualTo("/api/plugins/hermes-push/subscriptions")
            assertThat(server.requestCount).isEqualTo(2)
            assertThat(manager.status.value.state).isEqualTo(PushState.ON)
        } finally {
            resources.finish(scope.coroutineContext.job, listOf("close server" to { server.close() }, "delete push preferences" to { check(!file.exists() || file.delete()) }))
        }
    }

    @Test
    fun `dashboard push rejects scoped payloads and inactive profiles`() = runBlocking<Unit> {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val resources = ChatTestResources()
        val server = MockWebServer()
        val file = File.createTempFile("push-channel-", ".preferences_pb", app.cacheDir)
        val backing = PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
        server.start()
        try {
            server.enqueue(MockResponse.Builder().body("""{"key":"fixture-vapid"}""").build())
            val profile = ServerProfile("push-channel", "Dashboard", server.url("/").toString())
            val cipher = object : TokenCipher {
                override fun encrypt(plain: String) = plain
                override fun decrypt(sealed: String) = sealed
            }
            val store = resources.store(app, cipher, scope, profile)
            val session = ServerSession(profile, OkHttpClient(), store, AppStrings(app.resources))
            val distributor = object : PushDistributor {
                override fun installed() = listOf(Distributor("fixture", "Fixture distributor"))
                override fun saved() = "fixture"
                override fun save(packageName: String) {}
                override fun register(instance: String, name: String, vapid: String) = true
                override fun unregister(instance: String) {}
            }
            var current: ServerSession? = session
            val manager = PushManager(app, distributor, { current }, { true }, backing)
            manager.reconcile()
            val owned = PushMessage("turn", "dashboard-chat", "android", preview = "Readable")
            assertThat(manager.accepts(owned.copy(channel = "android-minimal-v1"), profile.id)).isFalse()
            assertThat(manager.accepts(owned, "another-profile")).isFalse()
            assertThat(manager.accepts(owned, profile.id)).isTrue()
            assertThat(session.signOut(profile.id)).isInstanceOf(org.evsyukov.hermes.data.server.NativeResult.Applied::class.java)
            current = null
            assertThat(manager.accepts(owned, profile.id)).isFalse()
        } finally {
            resources.finish(scope.coroutineContext.job, listOf("close server" to { server.close() }, "delete push preferences" to { check(!file.exists() || file.delete()) }))
        }
    }
}
