package org.evsyukov.hermes.ui.settings

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class LicensesTest {
    @Test
    fun `a text is cut into paragraphs at empty lines`() {
        assertThat(paragraphs("First line\nsame paragraph\r\n\r\n\u000cSecond\n  \n\nThird\n"))
            .containsExactly("First line same paragraph", "Second", "Third").inOrder()
    }

    @Test
    fun `wrapped lines are joined while list items keep their own lines`() {
        val text = "are met:\n\n   * Redistributions of source code must retain\nthe notice.\n   * Redistributions in binary form\nmust reproduce it.\n\n(1) One\ncontinued\n(2) Two"
        assertThat(paragraphs(text)).containsExactly(
            "are met:",
            "* Redistributions of source code must retain the notice.\n* Redistributions in binary form must reproduce it.",
            "(1) One continued\n(2) Two",
        ).inOrder()
    }
}
