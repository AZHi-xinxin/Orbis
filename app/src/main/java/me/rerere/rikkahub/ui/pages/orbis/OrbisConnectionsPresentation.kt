package me.rerere.rikkahub.ui.pages.orbis

import me.rerere.rikkahub.data.orbis.integration.OrbisAtlasBootstrapPhase
import me.rerere.rikkahub.data.orbis.integration.OrbisConnectionState

/** Only local configuration state is described; an enabled card is not a network health check. */
internal data class OrbisConnectionStatus(val label: String, val enabled: Boolean = false)

internal fun orbisConnectionStatus(
    state: OrbisConnectionState,
    atlasPhase: OrbisAtlasBootstrapPhase? = null,
): OrbisConnectionStatus = when {
    atlasPhase == OrbisAtlasBootstrapPhase.UNREADABLE || state.error != null -> OrbisConnectionStatus("待处理")
    atlasPhase == OrbisAtlasBootstrapPhase.PENDING || atlasPhase == OrbisAtlasBootstrapPhase.REVOKING ->
        OrbisConnectionStatus("待确认")
    atlasPhase == OrbisAtlasBootstrapPhase.REVOKED -> OrbisConnectionStatus("已撤销")
    !state.loaded -> OrbisConnectionStatus("读取中")
    state.available -> OrbisConnectionStatus("已启用", enabled = true)
    else -> OrbisConnectionStatus("未启用")
}
