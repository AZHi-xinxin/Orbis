package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import me.rerere.rikkahub.data.orbis.market.MarketClient
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage

private val HallGold = Color(0xFFD8BA82)
private val HallInk = Color(0xFFF5E6C8)
private val HallMuted = Color(0xFFC1B9B5)

@Composable
internal fun OrbisBoardgamesPage(assistantId: String, conversation: String?, close: () -> Unit) {
    val workspace = LocalOrbisWorkspace.current
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val scroll = rememberScrollState()
    val context = LocalContext.current
    val account = remember { MarketClient(context) }
    val gameRecords = remember { me.rerere.rikkahub.data.orbis.tabletop.TabletopArchiveStore(context) }
    var autoSummary by remember { mutableStateOf(gameRecords.enabled()) }
    var expiredFallbackDays by remember { mutableStateOf(gameRecords.expiredFallbackDays()) }
    if (selected != null) {
        OrbisTabletopPage(assistantId, conversation, selected!!) { selected = null }
        return
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        TabletopEdgeToEdgeBars()
        OrbisInterfaceTheme {
            OrbisBoardgamesCatalog(
                onChoose = { chosen ->
                    if (workspace != null && chosen in ORBIS_FLOATABLE_TABLETOP_KINDS) {
                        workspace.openFullscreenGame(
                            OrbisActiveGameSession.Tabletop(
                                sessionId = OrbisActiveGameSession.tabletopSessionId(assistantId, chosen),
                                assistantId = assistantId,
                                originConversationId = conversation,
                                gameKind = chosen,
                            )
                        )
                        close()
                    } else {
                        selected = chosen
                    }
                },
                onBack = close,
                scroll = scroll,
                showInvitationGuide = !account.hasSession(),
                autoSummary = autoSummary,
                onAutoSummary = { autoSummary = it; gameRecords.setEnabled(it) },
                expiredFallbackDays = expiredFallbackDays,
                onExpiredFallbackDays = { expiredFallbackDays = it; gameRecords.setExpiredFallbackDays(it) },
            )
        }
        OrbisGlobalDialogFloatingChatOverlay(ownerAssistantId = assistantId)
    }
}

/** This catalog never creates a room. Available cards retain the existing game routes. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OrbisBoardgamesCatalog(
    onChoose: (String) -> Unit,
    onBack: () -> Unit,
    scroll: ScrollState = rememberScrollState(),
    showInvitationGuide: Boolean = false,
    autoSummary: Boolean = true,
    onAutoSummary: (Boolean) -> Unit = {},
    expiredFallbackDays: Int = me.rerere.rikkahub.data.orbis.tabletop.DEFAULT_TABLETOP_EXPIRED_ARCHIVE_DAYS,
    onExpiredFallbackDays: (Int) -> Unit = {},
) {
    Box(Modifier.fillMaxSize().background(Color(0xFF171824))) {
        HallStars(Modifier.matchParentSize())
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    Modifier.size(48.dp).clip(CircleShape).border(1.dp, HallGold.copy(alpha = .45f), CircleShape)
                        .clickable(role = Role.Button, onClick = onBack).semantics { contentDescription = "返回" },
                    contentAlignment = Alignment.Center,
                ) { Text("‹", color = HallGold, fontSize = 32.sp) }
                Text("星夜桌游", color = HallInk, style = MaterialTheme.typography.headlineSmall, fontFamily = FontFamily.Serif)
            }
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll).testTag("boardgames-scroll"),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Column(
                    Modifier.widthIn(max = 560.dp).fillMaxWidth().padding(horizontal = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    Box(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 6.dp)) {
                        Column(Modifier.padding(end = 22.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("—  今夜 · 圆桌已备好", color = HallGold, style = MaterialTheme.typography.labelMedium, letterSpacing = 2.sp)
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("今晚，坐到一起。", Modifier.weight(1f), color = HallInk, style = MaterialTheme.typography.headlineMedium, fontFamily = FontFamily.Serif)
                                TextButton(onClick = { onChoose("leaderboard") }, modifier = Modifier.testTag("boardgames-leaderboard"), colors = ButtonDefaults.textButtonColors(contentColor = HallGold)) { Text("总积分榜 ↗") }
                            }
                            Text("和熟悉的助手，一起开启新的故事。", color = HallMuted, style = MaterialTheme.typography.bodySmall)
                        }
                        Text("✦", Modifier.align(Alignment.TopEnd), color = HallGold.copy(alpha = .65f), fontSize = 26.sp)
                    }
                    Surface(color = Color(0x332C4447), shape = RoundedCornerShape(16.dp)) {
                        Column(Modifier.padding(12.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("游戏结束自动总结", color = HallInk)
                                    Text("原助手总结归档后详细轮次移出后续请求，超时未总结自动兜底归档；聊天原文保留，助手可补写。", color = HallMuted, style = MaterialTheme.typography.bodySmall)
                                }
                                Switch(checked = autoSummary, onCheckedChange = onAutoSummary)
                            }
                            FlowRow(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                itemVerticalAlignment = Alignment.CenterVertically,
                            ) {
                                TextButton(onClick = { onChoose("game-records") }) { Text("查看当前助手的对局记录", color = HallGold) }
                                if (autoSummary) {
                                    var fallbackMenuExpanded by remember { mutableStateOf(false) }
                                    Box {
                                        val pillShape = RoundedCornerShape(999.dp)
                                        val label = if (expiredFallbackDays == 0) "兜底：关闭 ▾" else "兜底：${expiredFallbackDays}天 ▾"
                                        Box(
                                            Modifier
                                                .clip(pillShape)
                                                .background(HallGold.copy(alpha = .16f))
                                                .border(1.dp, HallGold.copy(alpha = .55f), pillShape)
                                                .clickable(role = Role.DropdownList) { fallbackMenuExpanded = true }
                                                .padding(horizontal = 10.dp, vertical = 5.dp)
                                                .testTag("boardgames-fallback-days-trigger"),
                                        ) {
                                            Text(label, color = HallGold, style = MaterialTheme.typography.labelMedium)
                                        }
                                        DropdownMenu(
                                            expanded = fallbackMenuExpanded,
                                            onDismissRequest = { fallbackMenuExpanded = false },
                                        ) {
                                            me.rerere.rikkahub.data.orbis.tabletop.TABLETOP_EXPIRED_ARCHIVE_DAY_OPTIONS.forEach { days ->
                                                val itemText = when (days) {
                                                    0 -> "关闭（不自动无总结归档）"
                                                    me.rerere.rikkahub.data.orbis.tabletop.DEFAULT_TABLETOP_EXPIRED_ARCHIVE_DAYS -> "${days} 天无总结自动归档（默认）"
                                                    else -> "${days} 天无总结自动归档"
                                                }
                                                DropdownMenuItem(
                                                    text = { Text(if (expiredFallbackDays == days) "✓ $itemText" else itemText) },
                                                    modifier = Modifier.testTag("boardgames-fallback-days-$days"),
                                                    onClick = {
                                                        fallbackMenuExpanded = false
                                                        onExpiredFallbackDays(days)
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (showInvitationGuide) Surface(color = OrbisTheme.colors.panel,
                        contentColor = OrbisTheme.colors.ink, shape = RoundedCornerShape(16.dp)) {
                        Column(Modifier.padding(16.dp)) { OrbisInvitationGuide() }
                    }
                    BoardgameRoomCard(
                        id = "undercover", title = "谁是卧底", hint = "相似的词 · 不同的秘密", seats = "6 / 8 / 10 席",
                        description = "听懂每一句，也藏好自己的那一个词。", modes = listOf("人机共玩", "纯 AI"),
                        action = "进入词局", art = "moonlit_whispers.png", tint = Color(0xFF312B40),
                        onClick = { onChoose("undercover") },
                    )
                    BoardgameRoomCard(
                        id = "werewolf", title = "狼人杀", hint = "推理 · 隐藏身份", seats = "10 席",
                        description = "灯火将熄，看看谁藏起了秘密。", modes = listOf("人机共玩", "纯 AI"),
                        action = "进入大厅", art = "green_cellar.png", tint = Color(0xFF1B302C),
                        onClick = { onChoose("werewolf") },
                    )
                    BoardgameRoomCard(
                        id = "drawguess", title = "你画我猜", hint = "传统接龙 · 快猜", seats = "10 席",
                        description = "一笔脑洞，一桌笑声。", modes = listOf("人机共玩", "纯 AI"),
                        action = "进入画室", art = "star_party.png", tint = Color(0xFF382A3D),
                        onClick = { onChoose("drawguess") },
                    )
                    BoardgameRoomCard(
                        id = "heartprison", title = "七席心牢", hint = "七席之间 · 人心如谜", seats = "7 席",
                        description = "七位原助手入席，人类全知观战。", modes = listOf("纯 AI"),
                        action = "进入心牢", art = "mist_manor.png", tint = Color(0xFF202D3D),
                        onClick = { onChoose("heartprison") },
                    )
                    BoardgameRoomCard(
                        id = "uno", title = "UNO", hint = "缤纷手牌 · 轻松对战", seats = "2 / 4 / 6 / 8 席",
                        description = "四种颜色，把快乐一张张传下去。", modes = listOf("人机共玩", "纯 AI"),
                        action = "进入牌桌", art = "star_party.png", tint = Color(0xFF27394B),
                        onClick = { onChoose("uno") },
                    )
                    BoardgameRoomCard(
                        id = "mahjong", title = "月下麻将", hint = "简化国标 · 无八番门槛", seats = "4 席",
                        description = "吃碰之间，等一张恰好的相逢。", modes = listOf("人机共玩", "纯 AI"),
                        action = "进入牌桌", art = "green_cellar.png", tint = Color(0xFF193D36),
                        onClick = { onChoose("mahjong") },
                    )
                    BoardgameRoomCard(
                        id = "doudizhu", title = "AI 斗地主", hint = "三席博弈 · 原助手对战", seats = "3 席",
                        description = "一手好牌，看看谁能笑到最后。", modes = listOf("纯 AI", "全知观战"),
                        action = "进入牌桌", art = "mist_manor.png", tint = Color(0xFF382C3D),
                        onClick = { onChoose("doudizhu") },
                    )
                    Text("✦  熟悉的伙伴 · 新的故事  ✦", Modifier.align(Alignment.CenterHorizontally).padding(top = 4.dp, bottom = 28.dp),
                        color = HallMuted.copy(alpha = .75f), style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BoardgameRoomCard(
    id: String, title: String, hint: String, seats: String, description: String,
    modes: List<String>, action: String, art: String, tint: Color, onClick: (() -> Unit)?,
) {
    val shape = RoundedCornerShape(24.dp)
    val interaction = if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick)
        else Modifier.semantics(mergeDescendants = true) { disabled() }
    Box(Modifier.fillMaxWidth().clip(shape).background(tint)
        .border(BorderStroke(1.dp, HallGold.copy(alpha = .6f)), shape)
        .then(interaction).testTag("boardgame-$id")) {
        Column {
            Box(Modifier.fillMaxWidth().heightIn(min = 165.dp)) {
                AsyncImage(
                    model = "file:///android_asset/tabletop/assets/rooms/$art", contentDescription = null,
                    modifier = Modifier.matchParentSize(), contentScale = ContentScale.Crop,
                    alignment = BiasAlignment(0f, -.25f),
                )
                Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(Color.Transparent, tint.copy(alpha = .15f), tint))))
                Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(60.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
                        Text(hint, Modifier.weight(1f, fill = false).clip(RoundedCornerShape(8.dp)).background(tint.copy(alpha = .9f)).padding(horizontal = 9.dp, vertical = 6.dp),
                            color = HallInk, style = MaterialTheme.typography.labelMedium)
                        Text(seats, Modifier.padding(start = 12.dp, top = 6.dp), color = HallInk, style = MaterialTheme.typography.labelMedium)
                    }
                    Text(title, color = HallInk, style = MaterialTheme.typography.headlineMedium, fontFamily = FontFamily.Serif, letterSpacing = 2.sp)
                }
            }
            Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(description, color = HallMuted, style = MaterialTheme.typography.bodyMedium)
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    modes.forEach { mode ->
                        Text(mode, Modifier.border(1.dp, HallGold.copy(alpha = .25f), RoundedCornerShape(7.dp)).padding(horizontal = 9.dp, vertical = 7.dp),
                            color = HallInk.copy(alpha = .85f), style = MaterialTheme.typography.labelMedium)
                    }
                    Spacer(Modifier.weight(1f))
                    Text(if (onClick == null) "◌  $action" else "$action  ↗", Modifier.padding(vertical = 7.dp),
                        color = HallGold, style = MaterialTheme.typography.titleSmall)
                }
            }
        }
        Box(Modifier.matchParentSize().padding(5.dp).border(1.dp, HallGold.copy(alpha = .18f), RoundedCornerShape(19.dp)))
    }
}

@Composable
private fun HallStars(modifier: Modifier) {
    Canvas(modifier) {
        drawRect(Brush.verticalGradient(listOf(Color(0xFF242031), Color(0xFF14232A), Color(0xFF211D2C))))
        repeat(38) { index ->
            val point = Offset(size.width * ((index * 37 + 11) % 101) / 101f, size.height * ((index * 59 + 7) % 103) / 103f)
            drawCircle(HallGold.copy(alpha = if (index % 3 == 0) .4f else .18f), (if (index % 3 == 0) 1.2f else .7f).dp.toPx(), point)
        }
        val center = Offset(size.width * .88f, size.height * .11f)
        drawCircle(HallGold.copy(alpha = .1f), 34.dp.toPx(), center, style = Stroke(1.dp.toPx()))
    }
}
