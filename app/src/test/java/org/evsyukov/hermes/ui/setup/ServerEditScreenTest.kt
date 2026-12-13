package org.evsyukov.hermes.ui.setup

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import org.evsyukov.hermes.R
import org.evsyukov.hermes.data.server.ServerProfile
import org.evsyukov.hermes.ui.theme.HermesTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = "w360dp-h640dp", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ServerEditScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Application>()

    private fun string(id: Int) = context.getString(id)

    private fun directProfile() = ServerProfile(
        id = "direct",
        name = "Direct",
        baseUrl = "https://hermes.example.org",
    )

    private fun show(
        existing: ServerProfile? = null,
        draft: ServerProfile? = null,
        servers: List<ServerProfile> = listOfNotNull(existing),
        onCheck: suspend (ServerProfile) -> String = { string(R.string.setup_check_ok) },
        onSave: suspend (ServerProfile) -> Unit = {},
        onSaved: () -> Unit = {},
        fontScale: Float = 1f,
    ) {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                HermesTheme {
                    ServerEditContent(
                        existing = existing,
                        draft = draft,
                        servers = servers,
                        onCheck = onCheck,
                        onSave = onSave,
                        onDelete = { true },
                        onBack = {},
                        onSaved = onSaved,
                    )
                }
            }
        }
    }

    @Test
    fun `a fresh direct server link can be checked and saved without a route picker`() {
        val draft = checkNotNull(org.evsyukov.hermes.data.server.parseServerLink(
            "org.evsyukov.hermes://add-server?url=hermes.example.org&name=Home",
        ))
        var checked: ServerProfile? = null
        var saved: ServerProfile? = null
        show(draft = draft, onCheck = { checked = it; "OK" }, onSave = { saved = it })
        for (name in listOf("HTTP", "SOCKS5", "Tailscale")) compose.onNodeWithText(name).assertDoesNotExist()
        compose.onNodeWithText(string(R.string.setup_check)).performScrollTo().performClick()
        compose.waitForIdle()
        assertThat(checked).isEqualTo(draft)
        compose.onNodeWithText(string(R.string.common_save)).performScrollTo().performClick()
        compose.waitForIdle()
        assertThat(saved).isEqualTo(draft)
    }

    @Test
    fun `a saved direct server stays editable`() {
        val direct = directProfile()
        var saved: ServerProfile? = null
        show(existing = direct, onSave = { saved = it })
        compose.onNodeWithText(string(R.string.setup_check)).assertIsEnabled()
        compose.onNodeWithText(string(R.string.common_save)).performScrollTo().performClick()
        compose.waitForIdle()
        assertThat(saved).isEqualTo(direct)
    }

    @Test
    @Config(qualifiers = "ru-w360dp-h800dp")
    fun `a routed profile needs explicit consent even with a large font`() {
        val pending = directProfile().copy(requiresDirectConfirmation = true)
        var saved: ServerProfile? = null
        show(existing = pending, fontScale = 1.5f, onSave = { saved = it })
        val root = compose.onRoot().getBoundsInRoot()
        val explanation = compose.onNodeWithText(string(R.string.setup_direct_notice)).performScrollTo().assertIsDisplayed().getBoundsInRoot()
        assertThat(explanation.left.value).isAtLeast(root.left.value)
        assertThat(explanation.right.value).isAtMost(root.right.value)
        compose.onNodeWithText(string(R.string.setup_check)).assertIsNotEnabled()
        compose.onNodeWithText(string(R.string.common_save)).assertDoesNotExist()
        assertThat(saved).isNull()
        compose.onNodeWithText(string(R.string.setup_confirm_direct)).performScrollTo().assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertThat(saved).isEqualTo(directProfile())
    }
}
