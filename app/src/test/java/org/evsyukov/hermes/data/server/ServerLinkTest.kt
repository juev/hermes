package org.evsyukov.hermes.data.server

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class ServerLinkTest {
    @Test
    fun `only direct links fill the server form`() {
        val link = "org.evsyukov.hermes://add-server?url=hermes.example.org&name=Home"
        for (suffix in listOf("", "&route=direct")) {
            val profile = checkNotNull(parseServerLink(link + suffix))
            assertThat(profile.baseUrl).isEqualTo("https://hermes.example.org")
            assertThat(profile.name).isEqualTo("Home")
        }
        for (route in listOf("tailscale", "socks5", "socks", "http", "http&route=direct")) {
            assertThat(parseServerLink("$link&route=$route")).isNull()
        }
    }

    @Test
    fun `a link without an address, of another host or with an unknown route is refused`() {
        assertThat(parseServerLink("org.evsyukov.hermes://add-server?route=tailscale")).isNull()
        assertThat(parseServerLink("org.evsyukov.hermes://signed-in?url=hermes.example.org")).isNull()
        assertThat(parseServerLink("org.evsyukov.hermes://add-server?url=hermes.example.org&route=carrier-pigeon")).isNull()
    }
}
