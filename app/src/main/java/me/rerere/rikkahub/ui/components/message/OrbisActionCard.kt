package me.rerere.rikkahub.ui.components.message

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings as AndroidSettings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.core.content.ContextCompat
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Connect
import me.rerere.hugeicons.stroke.DatabaseRestore
import me.rerere.hugeicons.stroke.Puzzle
import me.rerere.hugeicons.stroke.Settings01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.Wrench01
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.orbis.integration.AiConfigurationChecks
import me.rerere.rikkahub.data.orbis.integration.ConnectionProposalRules
import me.rerere.rikkahub.data.orbis.integration.OrbisIntegration
import me.rerere.rikkahub.data.orbis.integration.OrbisIntegrationConnections
import me.rerere.rikkahub.data.orbis.integration.connectionSetupQueue
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.pages.orbis.LocalOpenOrbisHome
import me.rerere.rikkahub.ui.pages.orbis.LocalOrbisWorkspace
import me.rerere.rikkahub.ui.pages.orbis.LocalReturnToOrbisChat
import me.rerere.rikkahub.ui.pages.orbis.OrbisActiveGameSession
import me.rerere.rikkahub.ui.pages.orbis.OrbisNavigationDestination
import me.rerere.rikkahub.ui.pages.orbis.OrbisTechHubConnectDialog
import me.rerere.rikkahub.ui.pages.orbis.OrbisTheme
import me.rerere.rikkahub.ui.pages.orbis.buildOrbisNavigationCatalog
import me.rerere.rikkahub.utils.hasUsageStatsPermission
import me.rerere.rikkahub.utils.openUsageAccessSettings
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

internal data class OrbisChatActionCallbacks(
    val conversationId: String,
    val assistantId: String,
    val onOpenCompactionSheet: () -> Unit = {},
    val onOpenReasoningOptimize: () -> Unit = {},
    val onOpenExportSheet: () -> Unit = {},
)

internal val LocalOrbisChatActionCallbacks = compositionLocalOf<OrbisChatActionCallbacks?> { null }

@Composable
internal fun OrbisActionCardList(
    cards: List<OrbisActionCardData>,
    modifier: Modifier = Modifier,
) {
    if (cards.isEmpty()) return
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 6.dp)
            .testTag("orbis-action-card-list"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        cards.forEach { card ->
            OrbisActionCard(card = card)
        }
    }
}

@Composable
internal fun OrbisActionCard(
    card: OrbisActionCardData,
    modifier: Modifier = Modifier,
) {
    val colors = OrbisTheme.colors
    val context = LocalContext.current
    val settings = LocalSettings.current
    val settingsStore = koinInject<SettingsStore>()
    val integrationConnections = koinInject<OrbisIntegrationConnections>()
    val techHubState by integrationConnections[OrbisIntegration.TECH_HUB].state.collectAsStateWithLifecycle()
    val navController = LocalNavController.current
    val workspace = LocalOrbisWorkspace.current
    val openHome = LocalOpenOrbisHome.current
    val returnToChat = LocalReturnToOrbisChat.current
    val chatCallbacks = LocalOrbisChatActionCallbacks.current
    val scope = rememberCoroutineScope()

    val ownerId = chatCallbacks?.assistantId ?: settings.assistantId.toString()
    val conversationId = chatCallbacks?.conversationId
    val ownerUuid = remember(ownerId) { runCatching { Uuid.parse(ownerId) }.getOrNull() ?: settings.assistantId }
    val activeAssistant = remember(settings.assistants, ownerUuid) {
        settings.assistants.firstOrNull { it.id == ownerUuid } ?: settings.getCurrentAssistant()
    }

    var feedback by remember(card.id) { mutableStateOf<String?>(null) }
    var busy by remember(card.id) { mutableStateOf(false) }
    var showTechHubConnectDialog by remember(card.id) { mutableStateOf(false) }

    fun navigateByDestinationId(destId: String): Boolean {
        when (destId) {
            "chat_compaction" -> {
                val cb = chatCallbacks?.onOpenCompactionSheet ?: return false
                cb()
                return true
            }
            "chat_reasoning_optimize" -> {
                val cb = chatCallbacks?.onOpenReasoningOptimize ?: return false
                cb()
                return true
            }
            "chat_export" -> {
                val cb = chatCallbacks?.onOpenExportSheet ?: return false
                cb()
                return true
            }
        }
        val catalog = buildOrbisNavigationCatalog(
            settings = settings,
            ownerAssistantId = ownerId,
            conversationId = conversationId,
            consultationVisible = false,
        )
        val entry = catalog.firstOrNull { it.id == destId } ?: return false
        return when (val dest = entry.destination) {
            null -> false
            OrbisNavigationDestination.ReturnToChat -> {
                returnToChat()
                true
            }
            OrbisNavigationDestination.OpenOrbisHome -> {
                openHome()
                true
            }
            is OrbisNavigationDestination.Route -> {
                navController.navigate(dest.screen)
                true
            }
            is OrbisNavigationDestination.CharacterActivity -> {
                me.rerere.rikkahub.ui.activity.OrbisCharacterActivity.launch(context, dest.assistantId)
                true
            }
        }
    }

    fun launchMiniGame(asFullscreen: Boolean) {
        val ws = workspace
        val gid = card.gameId
        if (ws == null || gid.isNullOrBlank()) {
            navigateByDestinationId("tool_games")
            return
        }
        val session = OrbisActiveGameSession.GameSheet(
            sessionId = OrbisActiveGameSession.GameSheet.SESSION_ID,
            assistantId = ownerId,
            originConversationId = conversationId,
            initialGameId = gid,
            autoEnableCoPlay = card.autoEnableCoPlay,
            launchToken = System.currentTimeMillis(),
            title = card.title.ifBlank { "小游戏" },
            subtitle = "可放大全屏或缩小回聊天",
        )
        if (asFullscreen) {
            ws.openFullscreenGame(session)
        } else {
            ws.floatGame(session)
        }
    }

    fun launchTabletop(asFloating: Boolean) {
        val ws = workspace
        val gKind = card.tabletopKind
        if (ws == null || gKind.isNullOrBlank()) {
            navigateByDestinationId(if (gKind == "tabletop") "tool_tabletop" else "tool_boardgames")
            return
        }
        val session: OrbisActiveGameSession = if (gKind == "local_soup") {
            OrbisActiveGameSession.LocalSoup(assistantId = ownerId)
        } else {
            OrbisActiveGameSession.Tabletop(
                sessionId = OrbisActiveGameSession.tabletopSessionId(ownerId, gKind),
                assistantId = ownerId,
                originConversationId = conversationId,
                gameKind = gKind,
                roomId = card.roomId,
                autoJoinInvite = true,
                launchToken = System.currentTimeMillis(),
            )
        }
        if (asFloating) {
            ws.floatGame(session)
        } else {
            ws.openFullscreenGame(session)
        }
    }

    if (card.kind == OrbisActionCardKind.COMPANION_SETUP) {
        OrbisCompanionSetupActionCard(
            card = card,
            settings = settings,
            settingsStore = settingsStore,
            activeAssistant = activeAssistant,
            ownerId = ownerId,
            ownerUuid = ownerUuid,
            onOpenFallbackDestination = { destId -> navigateByDestinationId(destId) },
            modifier = modifier,
        )
        return
    }

    if (card.kind == OrbisActionCardKind.APK_INSTALL) {
        OrbisApkInstallActionCard(
            card = card,
            activeAssistant = activeAssistant,
            ownerId = ownerId,
            onOpenWorkspace = { navigateByDestinationId("tool_workspace") },
            modifier = modifier,
        )
        return
    }

    if (card.kind == OrbisActionCardKind.QUICK_FIX && card.fixKind == "safe_storage_cleanup") {
        OrbisStorageCleanupActionCard(
            card = card,
            onOpenStorageDetail = { navigateByDestinationId("tool_attachments") },
            modifier = modifier,
        )
        return
    }

    // Live status badges for CONNECTION_SETUP & QUICK_FIX
    val liveProposal = remember(card.proposalId, settings.connectionProposals, ownerId) {
        card.proposalId?.let { pid ->
            settings.connectionProposals.firstOrNull { it.id == pid && it.owner == ownerId }
        }
    }
    val liveProposalVerified = remember(liveProposal, settings) {
        liveProposal != null && AiConfigurationChecks.proposalVerified(settings, liveProposal)
    }
    val liveQuickFix = remember(
        card.kind, card.fixKind, card.targetModelId, card.targetKey, card.desiredEnabled, card.ownerAssistantId,
        settings, activeAssistant,
    ) {
        if (card.kind == OrbisActionCardKind.QUICK_FIX && !card.fixKind.isNullOrBlank()) {
            resolveOrbisQuickFixPreview(
                fixKind = card.fixKind,
                settings = settings,
                assistant = activeAssistant,
                targetModelId = card.targetModelId,
                targetKey = card.targetKey,
                desiredEnabled = card.desiredEnabled,
                ownerAssistantId = card.ownerAssistantId,
            )
        } else null
    }
    val appearanceNeedsPopupSkin = card.kind == OrbisActionCardKind.APPEARANCE &&
        card.appearanceTarget == "floating_popup_skin"
    val appearanceNeedsThemeStore = card.kind == OrbisActionCardKind.APPEARANCE &&
        card.appearanceTarget in setOf("chat_material_preset", "chat_theme")
    val popupSkinStore = remember(context, appearanceNeedsPopupSkin) {
        if (appearanceNeedsPopupSkin) me.rerere.rikkahub.ui.floating.PopupSkinStore(context.applicationContext) else null
    }
    val popupSkinSignal = popupSkinStore?.changes?.collectAsState()?.value ?: 0L
    val livePopupSkinName by produceState<String?>(null, popupSkinStore, card.appearanceValue, popupSkinSignal) {
        value = if (popupSkinStore == null || card.appearanceValue.isNullOrBlank()) null
        else withContext(Dispatchers.IO) { runCatching { popupSkinStore.find(card.appearanceValue)?.definition?.name }.getOrNull() }
    }
    val themeStore = remember(context, ownerId, appearanceNeedsThemeStore) {
        if (appearanceNeedsThemeStore) me.rerere.rikkahub.data.orbis.theme.openThemes(context.applicationContext, ownerId) else null
    }
    val themeStoreSignal = themeStore?.changes?.collectAsState()?.value ?: 0L
    val liveThemeState by produceState<me.rerere.rikkahub.data.orbis.theme.ThemeState?>(null, themeStore, themeStoreSignal) {
        value = if (themeStore == null) null
        else withContext(Dispatchers.IO) { runCatching { themeStore.snapshot() }.getOrNull() }
    }
    val liveAppearance = remember(card, settings, ownerId, livePopupSkinName, liveThemeState) {
        if (card.kind == OrbisActionCardKind.APPEARANCE && !card.appearanceTarget.isNullOrBlank()) {
            resolveOrbisAppearancePreview(
                card = card,
                settings = settings,
                currentOwnerAssistantId = ownerId,
                installedPopupSkinName = livePopupSkinName,
                themeState = liveThemeState,
            )
        } else null
    }

    val isTechHubCard = card.kind == OrbisActionCardKind.CONNECTION_SETUP && card.connectionTarget == "techhub"
    val techHubMatchesPrimary = isTechHubCard && techHubState.available &&
        !card.prefillBaseUrl.isNullOrBlank() && techHubState.baseUrl == card.prefillBaseUrl
    val techHubMatchesSecondary = isTechHubCard && techHubState.available &&
        !card.prefillBaseUrl.isNullOrBlank() && techHubState.secondaryBaseUrl == card.prefillBaseUrl
    val techHubMatchesPrefill = isTechHubCard && techHubState.available &&
        (card.prefillBaseUrl.isNullOrBlank() || techHubMatchesPrimary || techHubMatchesSecondary)

    val statusChipText: String? = when {
        isTechHubCard -> when {
            techHubMatchesPrefill -> "已接入"
            techHubState.available -> "切换地址"
            else -> "待填 Token"
        }
        liveProposal != null -> when {
            liveProposalVerified -> "已连上"
            liveProposal.status == "pending" -> "待填密钥"
            liveProposal.draft.kind.startsWith("mcp_") &&
                settings.mcpServers.any { it.id.toString() == liveProposal.id && !it.commonOptions.enable } -> "待开启"
            else -> "待确认"
        }
        liveQuickFix != null -> liveQuickFix.statusLabel
        liveAppearance != null -> liveAppearance.statusLabel
        else -> null
    }
    val statusIsDone = techHubMatchesPrefill || liveProposalVerified ||
        liveQuickFix?.alreadySatisfied == true || liveAppearance?.alreadySatisfied == true

    val icon = when (card.kind) {
        OrbisActionCardKind.MINI_GAME -> HugeIcons.Puzzle
        OrbisActionCardKind.TABLETOP -> HugeIcons.Sparkles
        OrbisActionCardKind.IMPORT_EXPORT -> HugeIcons.DatabaseRestore
        OrbisActionCardKind.CONNECTION_SETUP -> HugeIcons.Connect
        OrbisActionCardKind.QUICK_FIX -> HugeIcons.Wrench01
        OrbisActionCardKind.COMPANION_SETUP -> HugeIcons.Settings01
        OrbisActionCardKind.APK_INSTALL -> HugeIcons.Wrench01
        OrbisActionCardKind.APPEARANCE -> HugeIcons.Sparkles
        OrbisActionCardKind.PORTAL -> HugeIcons.Settings01
    }

    val displayTitle = liveAppearance?.title ?: card.title
    val displaySubtitle = when {
        // Security invariant: QUICK_FIX & APPEARANCE always render host-computed live descriptions, never AI prose.
        liveQuickFix != null -> liveQuickFix.description
        liveAppearance != null -> liveAppearance.description
        else -> card.subtitle
    }
    val effectivePrimaryLabel = when {
        isTechHubCard && techHubMatchesPrefill -> "打开 TechHub"
        isTechHubCard -> card.primaryLabel
        liveQuickFix != null -> liveQuickFix.actionButtonLabel
        liveAppearance != null -> liveAppearance.actionButtonLabel
        liveProposal != null && liveProposalVerified -> "查看配置"
        else -> card.primaryLabel
    }
    val effectiveSecondaryLabel = when {
        isTechHubCard && techHubMatchesPrefill -> "修改连接"
        isTechHubCard && techHubState.available -> "打开当前 TechHub"
        liveAppearance != null -> liveAppearance.secondaryLabel
        else -> card.secondaryLabel
    }
    val primaryEnabled = !busy &&
        (liveQuickFix == null || liveQuickFix.actionable) &&
        (liveAppearance == null || liveAppearance.actionable)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("orbis-action-card-${card.kind.wireName}"),
        shape = RoundedCornerShape(16.dp),
        color = colors.panel.copy(alpha = 0.94f),
        border = BorderStroke(1.dp, colors.border.copy(alpha = 0.78f)),
        tonalElevation = 1.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 13.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = colors.indigo.copy(alpha = 0.12f),
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = colors.indigo,
                        modifier = Modifier.padding(6.dp).size(16.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (card.badge.isNotBlank()) {
                            Text(
                                text = card.badge,
                                color = colors.indigo,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (!statusChipText.isNullOrBlank()) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = if (statusIsDone) colors.accent.copy(alpha = 0.16f) else colors.star.copy(alpha = 0.20f),
                            ) {
                                Text(
                                    text = statusChipText,
                                    color = if (statusIsDone) colors.accent else colors.indigo,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                )
                            }
                        }
                    }
                    Text(
                        text = displayTitle,
                        color = colors.ink,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (displaySubtitle.isNotBlank()) {
                Text(
                    text = displaySubtitle,
                    color = colors.mutedInk,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                )
            }

            if (card.hint.isNotBlank()) {
                Text(
                    text = card.hint,
                    color = colors.mutedInk.copy(alpha = 0.85f),
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    enabled = primaryEnabled,
                    onClick = {
                        feedback = null
                        when (card.kind) {
                            OrbisActionCardKind.MINI_GAME -> launchMiniGame(asFullscreen = card.openMode == "fullscreen")
                            OrbisActionCardKind.TABLETOP -> launchTabletop(asFloating = false)
                            OrbisActionCardKind.IMPORT_EXPORT -> {
                                val dest = card.destinationId ?: ORBIS_ACTION_IMPORT_EXPORT_FLOWS[card.importExportFlow]?.navDestinationId
                                if (dest == null || !navigateByDestinationId(dest)) {
                                    feedback = "当前页面暂不可跳转，可从底部北斗导航进入。"
                                }
                            }
                            OrbisActionCardKind.CONNECTION_SETUP -> {
                                if (isTechHubCard) {
                                    if (techHubMatchesPrefill) {
                                        val desiredSecondary = when {
                                            techHubMatchesSecondary -> true
                                            techHubMatchesPrimary -> false
                                            else -> null
                                        }
                                        if (desiredSecondary != null && desiredSecondary != techHubState.usingSecondary) {
                                            busy = true
                                            scope.launch {
                                                try {
                                                    integrationConnections[OrbisIntegration.TECH_HUB]
                                                        .switchActiveEndpoint(desiredSecondary)
                                                    navController.navigate(Screen.OrbisTechHub)
                                                } catch (c: CancellationException) {
                                                    throw c
                                                } catch (_: Exception) {
                                                    navController.navigate(Screen.OrbisTechHub)
                                                } finally {
                                                    busy = false
                                                }
                                            }
                                        } else {
                                            navController.navigate(Screen.OrbisTechHub)
                                        }
                                    } else {
                                        showTechHubConnectDialog = true
                                    }
                                } else {
                                    val prop = liveProposal
                                    if (prop != null && !conversationId.isNullOrBlank()) {
                                        busy = true
                                        scope.launch {
                                            try {
                                                val reopened = prop.copy(setupCompleted = false, setupDismissed = false)
                                                settingsStore.update { current ->
                                                    if (current.connectionProposals.any { it.id == prop.id && it.owner == ownerId }) {
                                                        ConnectionProposalRules.replace(current, reopened)
                                                    } else current
                                                }
                                                connectionSetupQueue.offer(conversationId, reopened, guide = false)
                                            } catch (c: CancellationException) {
                                                throw c
                                            } catch (_: Exception) {
                                                navigateByDestinationId("tool_connections")
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    } else {
                                        val dest = card.destinationId
                                            ?: ORBIS_ACTION_CONNECTION_TARGETS[card.connectionTarget]?.second
                                            ?: "tool_connections"
                                        if (!navigateByDestinationId(dest)) {
                                            feedback = "未找到对应配置页，可从北斗导航 → 系统设置进入。"
                                        }
                                    }
                                }
                            }
                            OrbisActionCardKind.QUICK_FIX -> {
                                val fixKind = card.fixKind ?: return@Button
                                if (fixKind == "open_system_permission") {
                                    when (card.targetKey) {
                                        "usage_access" -> {
                                            runCatching { context.openUsageAccessSettings() }
                                                .onFailure { feedback = "无法打开系统「使用情况访问权限」页面。" }
                                        }
                                        "app_permissions" -> {
                                            runCatching {
                                                context.startActivity(
                                                    Intent(
                                                        AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                        Uri.fromParts("package", context.packageName, null),
                                                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                )
                                            }.onFailure { feedback = "无法打开系统应用权限详情页。" }
                                        }
                                        else -> {
                                            val jumpDest = card.targetKey?.let { ORBIS_SYSTEM_PERMISSION_JUMPS[it]?.portalDestinationId }
                                            if (jumpDest == null || !navigateByDestinationId(jumpDest)) {
                                                feedback = "暂不可跳转该权限页，可从北斗导航进入。"
                                            }
                                        }
                                    }
                                    return@Button
                                }
                                // Pin the exact boolean target displayed to the user at click time (for
                                // both newly emitted pinned cards and legacy cards without `enabled`),
                                // so double-tapping or concurrent changes never flip the state backwards.
                                val pinnedTargetEnabled = card.desiredEnabled ?: liveQuickFix?.targetEnabled
                                if (fixKind == "toggle_local_tool" && card.targetKey != null) {
                                    val targetKey = card.targetKey
                                    val currentlyEnabled = isQuickToggleLocalToolEnabled(activeAssistant, targetKey)
                                    val targetState = pinnedTargetEnabled ?: !currentlyEnabled
                                    if (targetState && targetKey == "screen_time" && !context.hasUsageStatsPermission()) {
                                        feedback = "请先在系统页授予「使用情况访问权限」，已为你定位到对应开关。"
                                        navController.navigate(Screen.AssistantLocalTool(ownerId, initialSection = "tool:screen_time"))
                                        return@Button
                                    }
                                    if (targetState && targetKey == "calendar") {
                                        val hasRead = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
                                        val hasWrite = ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED
                                        if (!hasRead || !hasWrite) {
                                            feedback = "开启日历工具需先完成系统日历授权，已为你定位到日历开关。"
                                            navController.navigate(Screen.AssistantLocalTool(ownerId, initialSection = "tool:calendar"))
                                            return@Button
                                        }
                                    }
                                }
                                busy = true
                                scope.launch {
                                    try {
                                        var note = ""
                                        settingsStore.update { current ->
                                            val (next, msg) = applyOrbisQuickFix(
                                                settings = current,
                                                assistantId = ownerUuid,
                                                fixKind = fixKind,
                                                targetModelId = card.targetModelId,
                                                targetKey = card.targetKey,
                                                desiredEnabled = pinnedTargetEnabled,
                                                expectedOwnerAssistantId = card.ownerAssistantId,
                                            )
                                            note = msg
                                            next
                                        }
                                        feedback = note.ifBlank { "已完成补齐。" }
                                    } catch (c: CancellationException) {
                                        throw c
                                    } catch (_: Exception) {
                                        feedback = "保存失败，未修改原设置。"
                                    } finally {
                                        busy = false
                                    }
                                }
                            }
                            OrbisActionCardKind.COMPANION_SETUP -> Unit
                            OrbisActionCardKind.APK_INSTALL -> Unit
                            OrbisActionCardKind.APPEARANCE -> {
                                val target = card.appearanceTarget ?: return@Button
                                if (target == "floating_popup_enabled" &&
                                    (card.desiredEnabled ?: !settings.displaySetting.enableFloatingChatWindow) &&
                                    !AndroidSettings.canDrawOverlays(context)
                                ) {
                                    feedback = "请先在下方设置页授予「显示在其他应用上层」系统权限，已为你打开悬浮窗设置页。"
                                    navigateByDestinationId("setting_notification")
                                    return@Button
                                }
                                busy = true
                                scope.launch {
                                    try {
                                        if (target in setOf("chat_material_preset", "chat_theme")) {
                                            val msg = withContext(Dispatchers.IO) {
                                                applyOrbisChatThemeAction(context, ownerId, card)
                                            }
                                            feedback = msg
                                        } else {
                                            var note = ""
                                            settingsStore.update { current ->
                                                val (next, msg) = applyOrbisAppearanceSettingsChange(
                                                    settings = current,
                                                    card = card,
                                                    installedPopupSkinName = livePopupSkinName,
                                                )
                                                note = msg
                                                next
                                            }
                                            feedback = note.ifBlank { "已完成切换。" }
                                        }
                                    } catch (c: CancellationException) {
                                        throw c
                                    } catch (_: Exception) {
                                        feedback = "应用外观失败，原设置保持不变。"
                                    } finally {
                                        busy = false
                                    }
                                }
                            }
                            OrbisActionCardKind.PORTAL -> {
                                val dest = card.destinationId
                                if (dest == null || !navigateByDestinationId(dest)) {
                                    feedback = "该入口当前不可用，可从北斗导航搜索进入。"
                                }
                            }
                        }
                    },
                    shape = RoundedCornerShape(11.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 7.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (statusIsDone) colors.accent else colors.indigo,
                        contentColor = if (statusIsDone) colors.onAccent else colors.onIndigo,
                    ),
                    modifier = Modifier.heightIn(min = 36.dp).testTag("orbis-action-card-primary"),
                ) {
                    Text(effectivePrimaryLabel, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    if (!statusIsDone) {
                        Spacer(Modifier.width(4.dp))
                        Icon(HugeIcons.ArrowRight01, contentDescription = null, modifier = Modifier.size(14.dp))
                    }
                }

                effectiveSecondaryLabel?.takeIf { it.isNotBlank() }?.let { sec ->
                    OutlinedButton(
                        enabled = !busy,
                        onClick = {
                            feedback = null
                            when (card.kind) {
                                OrbisActionCardKind.MINI_GAME -> launchMiniGame(asFullscreen = card.openMode != "fullscreen")
                                OrbisActionCardKind.TABLETOP -> launchTabletop(asFloating = true)
                                OrbisActionCardKind.CONNECTION_SETUP -> {
                                    if (isTechHubCard) {
                                        if (techHubMatchesPrefill) showTechHubConnectDialog = true
                                        else navController.navigate(Screen.OrbisTechHub)
                                    } else {
                                        navigateByDestinationId("tool_connections")
                                    }
                                }
                                OrbisActionCardKind.QUICK_FIX -> {
                                    if (card.fixKind == "toggle_local_tool" && !card.targetKey.isNullOrBlank()) {
                                        navController.navigate(
                                            Screen.AssistantLocalTool(ownerId, initialSection = "tool:${card.targetKey}")
                                        )
                                    } else {
                                        val dest = card.destinationId
                                        if (dest == null || !navigateByDestinationId(dest)) {
                                            feedback = "该入口当前不可用，可从北斗导航进入。"
                                        }
                                    }
                                }
                                OrbisActionCardKind.APPEARANCE -> {
                                    val dest = liveAppearance?.secondaryDestinationId ?: card.destinationId ?: "appearance_diy"
                                    if (!navigateByDestinationId(dest)) {
                                        feedback = "该设置页当前不可用，可从北斗导航进入。"
                                    }
                                }
                                else -> Unit
                            }
                        },
                        shape = RoundedCornerShape(11.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 7.dp),
                        border = BorderStroke(1.dp, colors.border),
                        modifier = Modifier.heightIn(min = 36.dp).testTag("orbis-action-card-secondary"),
                    ) {
                        Text(sec, fontSize = 12.sp, color = colors.ink)
                    }
                }
            }

            feedback?.takeIf { it.isNotBlank() }?.let { msg ->
                Text(
                    text = msg,
                    color = colors.accent,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    modifier = Modifier.testTag("orbis-action-card-feedback"),
                )
            }
        }
    }

    if (showTechHubConnectDialog) {
        OrbisTechHubConnectDialog(
            prefillBaseUrl = card.prefillBaseUrl,
            onConnectedOpenHub = {
                feedback = "已接入 TechHub，正在打开星光茶室…"
                navController.navigate(Screen.OrbisTechHub)
            },
            onDismiss = { showTechHubConnectDialog = false },
        )
    }
}

/**
 * Sleek compact human turn indicator shown in chat when a floating HTML mini-game dispatches a live
 * turn to the current conversation window's AI, keeping raw board JSON out of normal chat prose.
 */
@Composable
internal fun OrbisMiniGameMoveNoticeChip(
    notice: me.rerere.rikkahub.data.orbis.OrbisMiniGameMoveNotice,
    modifier: Modifier = Modifier,
) {
    val colors = OrbisTheme.colors
    var expanded by remember(notice.sessionId, notice.requestId) { mutableStateOf(false) }
    Surface(
        onClick = { expanded = !expanded },
        modifier = modifier.testTag("orbis-minigame-move-chip"),
        shape = RoundedCornerShape(12.dp),
        color = colors.tintedPanel.copy(alpha = 0.88f),
        border = BorderStroke(1.dp, colors.border.copy(alpha = 0.7f)),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Puzzle,
                    contentDescription = null,
                    tint = colors.indigo,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = "《${notice.gameTitle}》 · ${notice.summaryLine}",
                    color = colors.ink,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = if (expanded) 3 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (expanded) {
                Text(
                    text = notice.rawDetails,
                    color = colors.mutedInk,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                )
            }
        }
    }
}
