package me.rerere.rikkahub.web

import kotlinx.coroutines.flow.MutableStateFlow
import java.net.Inet4Address
import java.net.InetAddress

internal fun selectLanIpv4(
    links: () -> Sequence<InetAddress>,
    wifiIp: () -> Int?,
): Inet4Address? {
    fun usable(ip: Inet4Address) = !ip.isAnyLocalAddress && !ip.isLoopbackAddress &&
        !ip.isLinkLocalAddress && !ip.isMulticastAddress && (ip.address[0].toInt() and 255) in 1..223
    val current = runCatching { links().filterIsInstance<Inet4Address>().firstOrNull(::usable) }.getOrNull()
    if (current != null) return current
    val legacy = runCatching { wifiIp() }.getOrNull() ?: return null
    val bytes = ByteArray(4) { (legacy ushr (8 * it)).toByte() }
    return (InetAddress.getByAddress(bytes) as Inet4Address).takeIf(::usable)
}

/** Runs under SerialWebOperations. An IP address is usable independently of mDNS. */
internal suspend fun MutableStateFlow<WebServerState>.refreshLanAddress(
    resolve: () -> Inet4Address?,
    unregister: suspend () -> Unit,
    register: suspend (WebServerState, Inet4Address) -> String?,
) {
    val current = value
    if (!current.isRunning || current.localhostOnly) return
    val address = resolve()
    if (address != null && current.address == address.hostAddress && current.hostname != null) return
    val direct = current.copy(address = address?.hostAddress, hostname = null)
    if (!compareAndSet(current, direct)) return
    if (address == null) {
        unregister()
        return
    }
    val hostname = register(direct, address) ?: return
    compareAndSet(direct, direct.copy(hostname = hostname))
}
