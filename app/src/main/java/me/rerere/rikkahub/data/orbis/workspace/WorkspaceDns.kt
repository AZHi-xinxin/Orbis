package me.rerere.rikkahub.data.orbis.workspace

import android.content.Context
import android.net.ConnectivityManager

private val WORKSPACE_FALLBACK_DNS = listOf(
    "223.5.5.5",
    "119.29.29.29",
    "1.1.1.1",
)

internal fun buildWorkspaceDnsList(activeSystemServers: List<String>): List<String> {
    val cleaned = activeSystemServers
        .map { it.trim().substringBefore('%').trim() }
        .filter { ip ->
            if (ip.isEmpty() || ip.any(Char::isWhitespace)) return@filter false
            val lower = ip.lowercase()
            lower != "127.0.0.1" &&
                lower != "127.0.0.53" &&
                lower != "::1" &&
                lower != "0.0.0.0" &&
                !lower.startsWith("127.") &&
                !lower.startsWith("169.254.") &&
                !lower.startsWith("fe80:")
        }
        .distinct()
    val orderedActive = cleaned.filter { ':' !in it } + cleaned.filter { ':' in it }
    if (orderedActive.isEmpty()) return WORKSPACE_FALLBACK_DNS
    // Keep up to 2 active system DNS servers first (respecting carrier, Wi-Fi, or VPN DNS),
    // and reserve the 3rd glibc slot for a reliable public fallback so network switches or flaky
    // router DNS fail over cleanly within timeout:2 instead of hanging.
    val primary = orderedActive.take(2)
    val result = primary.toMutableList()
    for (fallback in WORKSPACE_FALLBACK_DNS) {
        if (result.size >= 3) break
        if (fallback !in result) result += fallback
    }
    return result
}

internal fun Context.activeWorkspaceDnsServers(): List<String> {
    val connectivityManager =
        getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return WORKSPACE_FALLBACK_DNS
    val network = connectivityManager.activeNetwork ?: return WORKSPACE_FALLBACK_DNS
    val raw = runCatching {
        connectivityManager.getLinkProperties(network)
            ?.dnsServers
            ?.mapNotNull { it.hostAddress }
            .orEmpty()
    }.getOrDefault(emptyList())
    return buildWorkspaceDnsList(raw)
}
