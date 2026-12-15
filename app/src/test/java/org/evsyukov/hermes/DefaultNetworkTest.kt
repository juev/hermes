package org.evsyukov.hermes

import android.app.Application
import android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED
import android.net.NetworkCapabilities.TRANSPORT_CELLULAR
import android.net.NetworkCapabilities.TRANSPORT_ETHERNET
import android.net.NetworkCapabilities.TRANSPORT_VPN
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class DefaultNetworkTest {
    private val wifi = ShadowNetwork.newInstance(1)
    private val mobile = ShadowNetwork.newInstance(2)
    private val local = ShadowNetworkCapabilities.newInstance()
    private val validated = ShadowNetworkCapabilities.newInstance().also {
        shadowOf(it).addCapability(NET_CAPABILITY_VALIDATED)
    }
    private val signals = mutableListOf<Boolean>()
    private val callback = DefaultNetworkCallback { signals.add(it) }

    @Test
    fun `a private network can recover without internet validation`() {
        callback.onAvailable(wifi)
        callback.onCapabilitiesChanged(wifi, local)
        assertThat(signals).containsExactly(true)
    }

    @Test
    fun `losing and regaining validation on the same network probes then wakes recovery once`() {
        callback.onAvailable(wifi)
        callback.onCapabilitiesChanged(wifi, validated)
        callback.onCapabilitiesChanged(wifi, local)
        callback.onCapabilitiesChanged(wifi, local)
        callback.onCapabilitiesChanged(wifi, validated)
        callback.onCapabilitiesChanged(wifi, validated)
        assertThat(signals).containsExactly(true, false, true).inOrder()
    }

    @Test
    fun `first validation after a captive portal wakes recovery`() {
        callback.onAvailable(wifi)
        callback.onCapabilitiesChanged(wifi, local)
        callback.onCapabilitiesChanged(wifi, validated)
        assertThat(signals).containsExactly(true, true).inOrder()
    }

    private fun vpn(transport: Int? = null) = ShadowNetworkCapabilities.newInstance().also {
        shadowOf(it).addTransportType(TRANSPORT_VPN)
        if (transport != null) shadowOf(it).addTransportType(transport)
    }

    @Test
    fun `a VPN with no remaining uplink probes but does not announce recovery`() {
        callback.onAvailable(wifi)
        callback.onCapabilitiesChanged(wifi, vpn(TRANSPORT_WIFI))
        callback.onCapabilitiesChanged(wifi, vpn())
        callback.onCapabilitiesChanged(wifi, vpn())
        callback.onCapabilitiesChanged(wifi, vpn(TRANSPORT_CELLULAR))
        assertThat(signals).containsExactly(true, false, true).inOrder()
    }

    @Test
    fun `a VPN switching from wifi to ethernet wakes recovery without validation`() {
        callback.onAvailable(wifi)
        callback.onCapabilitiesChanged(wifi, vpn(TRANSPORT_WIFI))
        callback.onCapabilitiesChanged(wifi, vpn(TRANSPORT_ETHERNET))
        callback.onCapabilitiesChanged(wifi, vpn(TRANSPORT_ETHERNET))
        assertThat(signals).containsExactly(true, true).inOrder()
    }

    @Test
    fun `gaining validation wakes recovery even when the VPN stops reporting its uplink`() {
        callback.onAvailable(wifi)
        callback.onCapabilitiesChanged(wifi, vpn(TRANSPORT_WIFI))
        callback.onCapabilitiesChanged(wifi, vpn().also { shadowOf(it).addCapability(NET_CAPABILITY_VALIDATED) })
        assertThat(signals).containsExactly(true, true).inOrder()
    }

    @Test
    fun `a VPN switching underlying transports wakes recovery without a new default network`() {
        callback.onAvailable(wifi)
        callback.onCapabilitiesChanged(wifi, vpn(TRANSPORT_WIFI))
        callback.onCapabilitiesChanged(wifi, vpn(TRANSPORT_CELLULAR))
        callback.onCapabilitiesChanged(wifi, vpn(TRANSPORT_CELLULAR))
        assertThat(signals).containsExactly(true, true).inOrder()
    }

    @Test
    fun `handoff ignores late callbacks from the old network and loss never means online`() {
        callback.onAvailable(wifi)
        callback.onAvailable(mobile)
        callback.onAvailable(mobile)
        callback.onCapabilitiesChanged(mobile, validated)
        callback.onLost(wifi)
        callback.onCapabilitiesChanged(wifi, local)
        callback.onLost(mobile)
        callback.onLost(mobile)
        callback.onCapabilitiesChanged(mobile, validated)
        callback.onAvailable(wifi)
        assertThat(signals).containsExactly(true, true, false, true).inOrder()
    }
}
