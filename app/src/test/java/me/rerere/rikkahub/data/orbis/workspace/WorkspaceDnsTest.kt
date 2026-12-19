package me.rerere.rikkahub.data.orbis.workspace

import org.junit.Assert.assertEquals
import org.junit.Test

class WorkspaceDnsTest {

    @Test
    fun fallsBackToDomesticFriendlyPublicDnsWhenActiveListIsEmptyOrLocalOnly() {
        assertEquals(
            listOf("223.5.5.5", "119.29.29.29", "1.1.1.1"),
            buildWorkspaceDnsList(emptyList()),
        )
        assertEquals(
            listOf("223.5.5.5", "119.29.29.29", "1.1.1.1"),
            buildWorkspaceDnsList(listOf("127.0.0.1", "127.0.0.53", "::1", "fe80::1%wlan0", "169.254.1.1")),
        )
    }

    @Test
    fun keepsActiveSystemDnsFirstWithReliablePublicFallbackInThirdSlot() {
        assertEquals(
            listOf("192.168.1.1", "223.5.5.5", "119.29.29.29"),
            buildWorkspaceDnsList(listOf("192.168.1.1")),
        )
        assertEquals(
            listOf("198.18.0.2", "1.1.1.1", "223.5.5.5"),
            buildWorkspaceDnsList(listOf("fe80::1%wlan0", "2400:3200::1", "198.18.0.2", "1.1.1.1")),
        )
        assertEquals(
            listOf("223.5.5.5", "114.114.114.114", "119.29.29.29"),
            buildWorkspaceDnsList(listOf("223.5.5.5", "114.114.114.114", "8.8.8.8")),
        )
    }
}
