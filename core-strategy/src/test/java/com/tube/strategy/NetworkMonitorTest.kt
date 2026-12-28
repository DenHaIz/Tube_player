package com.tube.strategy

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NetworkMonitorTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    private fun networkWith(vararg transports: Int): NetworkId? {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        transports.forEach { shadowOf(caps).addTransportType(it) }
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        return NetworkMonitor(context).current.value
    }

    /** Чужой VPN поверх мобильной сети — отдельная сеть: её итоги не должны записываться на оператора. */
    @Test
    fun vpnHasItsOwnKey() {
        val vpn = networkWith(NetworkCapabilities.TRANSPORT_CELLULAR, NetworkCapabilities.TRANSPORT_VPN)
        assertEquals(VPN_KEY, vpn?.key)
        assertEquals(NetworkKind.Cellular, vpn?.kind)
        assertTrue(networkWith(NetworkCapabilities.TRANSPORT_CELLULAR)!!.key.startsWith("cell:"))
    }
}
