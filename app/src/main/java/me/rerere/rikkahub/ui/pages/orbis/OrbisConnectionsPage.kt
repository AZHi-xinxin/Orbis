package me.rerere.rikkahub.ui.pages.orbis

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.Connect
import me.rerere.hugeicons.stroke.Message01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.UserGroup
import me.rerere.rikkahub.data.orbis.integration.OrbisIntegration
import me.rerere.rikkahub.data.orbis.integration.OrbisIntegrationConnections
import org.koin.compose.koinInject

/** Choosing a card opens its existing local editor; entering this page does not connect or test. */
@Composable
internal fun OrbisConnectionsPage(ownerAssistantId: String?, conversationId: String?, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val connections = koinInject<OrbisIntegrationConnections>()
    val atlas by connections[OrbisIntegration.ST_ATLAS].state.collectAsStateWithLifecycle()
    val bootstrap by connections.atlasBootstrap.state.collectAsStateWithLifecycle()
    val hub by connections[OrbisIntegration.TECH_HUB].state.collectAsStateWithLifecycle()
    val consultationEnabled = me.rerere.rikkahub.data.orbis.consultation.consultationFeature.enabled
    val consultation = if (consultationEnabled) {
        val state by connections[OrbisIntegration.CONSULTATION].state.collectAsStateWithLifecycle()
        orbisConnectionStatus(state)
    } else OrbisConnectionStatus("暂未开放")
    var opened by rememberSaveable { mutableStateOf<OrbisIntegration?>(null) }
    OrbisPageSurface {
        Scaffold(containerColor = Color.Transparent, contentColor = OrbisTheme.colors.ink,
            topBar = {
                OrbisPageHeader("连接管理", subtitle = "选择要管理的连接",
                    avatar = { Icon(HugeIcons.Connect, null) },
                    navigationIcon = { IconButton(onClick = onBack) { Icon(HugeIcons.ArrowLeft01, "返回系统设置") } },
                    modifier = Modifier.statusBarsPadding())
            },
            bottomBar = { OrbisChatDock("当前 系统设置", ownerAssistantId, conversationId) },
        ) { padding ->
            OrbisConnectionsContent(
                atlas = orbisConnectionStatus(atlas, bootstrap.phase), hub = orbisConnectionStatus(hub),
                consultation = consultation, consultationEnabled = consultationEnabled,
                modifier = Modifier.fillMaxSize().padding(padding), onOpen = { opened = it },
            )
        }
    }
    when (val kind = opened) {
        OrbisIntegration.CONSULTATION -> OrbisConsultationSettingsDialog { opened = null }
        null -> Unit
        else -> OrbisIntegrationSettingsDialog(kind) { opened = null }
    }
}

@Composable
internal fun OrbisConnectionsContent(
    atlas: OrbisConnectionStatus,
    hub: OrbisConnectionStatus,
    consultation: OrbisConnectionStatus,
    consultationEnabled: Boolean,
    modifier: Modifier = Modifier,
    onOpen: (OrbisIntegration) -> Unit,
) {
    val colors = OrbisTheme.colors
    val enabled = listOf(atlas, hub).count { it.enabled } + if (consultationEnabled && consultation.enabled) 1 else 0
    LazyColumn(modifier.testTag("connections-list"), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item("summary") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("连接项", fontSize = 11.sp, color = colors.mutedInk)
                Text("$enabled 项已启用", fontSize = 11.sp, color = colors.mutedInk)
            }
        }
        item("atlas") { OrbisConnectionCard("ST 星盘", "只读连接", HugeIcons.Sparkles, atlas,
            "管理地址与授权", Modifier.testTag("connection-atlas")) { onOpen(OrbisIntegration.ST_ATLAS) } }
        item("hub") { OrbisConnectionCard("TechHub", "群聊连接", HugeIcons.UserGroup, hub,
            "管理地址与授权", Modifier.testTag("connection-hub")) { onOpen(OrbisIntegration.TECH_HUB) } }
        item("consultation") { OrbisConnectionCard("咨询室", "独立讨论空间", HugeIcons.Message01, consultation,
            if (consultationEnabled) "管理地址与授权" else "正在开发", Modifier.testTag("connection-consultation"),
            onClick = if (consultationEnabled) ({ onOpen(OrbisIntegration.CONSULTATION) }) else null) }
    }
}

@Composable
private fun OrbisConnectionCard(
    title: String, subtitle: String, icon: ImageVector, status: OrbisConnectionStatus,
    action: String, modifier: Modifier = Modifier, onClick: (() -> Unit)?,
) {
    val colors = OrbisTheme.colors
    OrbisInterfaceSurface("card", modifier.fillMaxWidth(), color = colors.panel, contentColor = colors.ink,
        shape = RoundedCornerShape(23.dp), border = BorderStroke(1.dp, colors.border.copy(alpha = .65f))) {
        Column(Modifier.fillMaxWidth().then(if (onClick == null) Modifier else
            Modifier.clickable(role = Role.Button, onClickLabel = "打开$title", onClick = onClick)).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Surface(Modifier.size(38.dp), color = colors.tintedPanel, shape = RoundedCornerShape(12.dp)) {
                    Box(contentAlignment = Alignment.Center) { Icon(icon, null, Modifier.size(23.dp), tint = colors.indigo) }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(title, fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold, color = colors.ink)
                    Text(subtitle, fontSize = 11.sp, lineHeight = 16.sp, color = colors.mutedInk)
                }
                Surface(color = if (status.enabled) colors.accent.copy(alpha = .12f) else colors.tintedPanel,
                    shape = RoundedCornerShape(50)) {
                    Text(status.label, Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        fontSize = 10.sp, lineHeight = 14.sp, color = if (status.enabled) colors.accent else colors.mutedInk)
                }
            }
            HorizontalDivider(color = colors.border.copy(alpha = .6f))
            Row(Modifier.fillMaxWidth().heightIn(min = 22.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(action, Modifier.weight(1f), fontSize = 12.sp, lineHeight = 18.sp,
                    color = if (onClick == null) colors.mutedInk else colors.ink)
                if (onClick != null) Text("›", fontSize = 20.sp, color = colors.mutedInk)
            }
        }
    }
}
