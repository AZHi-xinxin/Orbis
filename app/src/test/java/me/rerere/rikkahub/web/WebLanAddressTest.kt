package me.rerere.rikkahub.web

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress

class WebLanAddressTest {
    private val lan = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 7)) as Inet4Address
    private val link = WebServerState(isRunning = true, port = 8181, serviceName = "device")

    @Test fun linkPropertiesWorkEvenWithoutLegacyWifiIp() {
        assertEquals(lan, selectLanIpv4({ sequenceOf(InetAddress.getByAddress(ByteArray(16)), lan) }, { 0 }))
        assertNull(selectLanIpv4({ emptySequence() }, { 0 }))
    }

    @Test fun legacyWifiFallbackUsesNetworkByteOrder() {
        assertEquals(lan, selectLanIpv4({ throw SecurityException() }, { 0x0700000a }))
        assertNull(selectLanIpv4({ emptySequence() }, { throw SecurityException() }))
    }

    @Test fun invalidAddressesDoNotEnableCopy() {
        val invalid = listOf("0.0.0.0", "127.0.0.1", "169.254.1.8", "224.0.0.251", "255.255.255.255")
        assertNull(selectLanIpv4({ invalid.asSequence().map { InetAddress.getByName(it) } }, { 0x0100007f }))
    }

    @Test fun ipIsAvailableBeforeDiscoveryAndSurvivesFailure() = runTest {
        val state = MutableStateFlow(link)
        state.refreshLanAddress({ lan }, { fail() }) { config, ip ->
            assertEquals(lan, ip)
            assertEquals(8181, config.port)
            assertEquals("device", config.serviceName)
            assertEquals("10.0.0.7", state.value.address)
            null
        }
        assertEquals(link.copy(address = "10.0.0.7"), state.value)
    }

    @Test fun wifiBecomesAvailableAfterStartAndRefreshIsRepeatable() = runTest {
        val state = MutableStateFlow(link)
        state.refreshLanAddress({ null }, {}) { _, _ -> error("missing address") }
        assertEquals(link, state.value)
        state.refreshLanAddress({ lan }, { fail() }) { _, _ -> "device.local" }
        state.refreshLanAddress({ lan }, { fail() }) { _, _ -> error("duplicate advertisement") }
        assertEquals(link.copy(address = "10.0.0.7", hostname = "device.local"), state.value)
    }

    @Test fun switchAndDisconnectInvalidateOldEndpoints() = runTest {
        val state = MutableStateFlow(link.copy(address = "192.168.1.2", hostname = "device.local"))
        state.refreshLanAddress({ lan }, { fail() }) { _, _ -> null }
        assertEquals(link.copy(address = "10.0.0.7"), state.value)
        var closed = false
        state.refreshLanAddress({ null }, { closed = true }) { _, _ -> error("disconnected") }
        assertTrue(closed)
        assertEquals(link, state.value)
    }

    @Test fun stoppedAndLoopbackOnlyServersNeverResolveOrAdvertise() = runTest {
        listOf(link.copy(isRunning = false), link.copy(localhostOnly = true)).forEach { initial ->
            val state = MutableStateFlow(initial)
            state.refreshLanAddress({ error("unexpected discovery") }, { fail() }) { _, _ -> error("unexpected registration") }
            assertEquals(initial, state.value)
        }
    }

    @Test fun lateRegistrationCannotReviveStoppedService() = runTest {
        val state = MutableStateFlow(link)
        val stopped = WebServerState()
        state.refreshLanAddress({ lan }, { fail() }) { _, _ ->
            state.value = stopped
            "device.local"
        }
        assertEquals(stopped, state.value)
    }
}
