package org.evsyukov.hermes.ui.chat

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import org.evsyukov.hermes.chat.SubagentCard
import org.evsyukov.hermes.chat.SubagentStatus
import org.evsyukov.hermes.ui.theme.HermesTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The live card of a delegated child shows its goal, its status and one newest tool preview. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = "w411dp-h891dp", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SubagentCardsViewTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `each child card shows its goal status and only the latest tool`() {
        val running = SubagentCard(
            id = "sub-a", goal = "Read the docs", status = SubagentStatus.RUNNING, taskIndex = 0, taskCount = 2,
            toolName = "read_file", preview = "docs/protocol.md",
        )
        val finished = SubagentCard(
            id = "sub-b", goal = "Fetch the issues", status = SubagentStatus.COMPLETED, terminal = true, taskIndex = 1, taskCount = 2,
        )
        compose.setContent {
            HermesTheme {
                Column {
                    SubagentCardView(running)
                    SubagentCardView(finished)
                }
            }
        }

        compose.onNodeWithText("Read the docs").assertExists()
        compose.onNodeWithText("Fetch the issues").assertExists()
        compose.onNodeWithText("Running").assertExists()
        compose.onNodeWithText("Completed").assertExists()
        compose.onNodeWithText("read_file · docs/protocol.md").assertExists()
        // No sibling preview leaks into the card without a tool, and nothing else of the child is shown.
        assertThat(compose.onAllNodes(hasText("rg --files", substring = true)).fetchSemanticsNodes()).isEmpty()
        assertThat(compose.onAllNodes(hasText("1/2", substring = true)).fetchSemanticsNodes()).isNotEmpty()
        assertThat(compose.onAllNodes(hasText("2/2", substring = true)).fetchSemanticsNodes()).isNotEmpty()
    }

    @Test
    fun `a named tool without a preview is shown as the latest action`() {
        compose.setContent {
            HermesTheme { SubagentCardView(SubagentCard("sub-d", "Inspect the tree", status = SubagentStatus.RUNNING, toolName = "terminal", preview = null)) }
        }

        compose.onNodeWithText("terminal").assertExists()
        compose.onNodeWithText("Inspect the tree").assertExists()
    }

    @Test
    fun `a finished card without a reported status says finished and not running`() {
        compose.setContent {
            HermesTheme { SubagentCardView(SubagentCard("sub-c", "Check the build", status = null, terminal = true)) }
        }

        compose.onNodeWithText("Finished").assertExists()
        assertThat(compose.onAllNodes(hasText("Running", substring = true)).fetchSemanticsNodes()).isEmpty()
    }
}
