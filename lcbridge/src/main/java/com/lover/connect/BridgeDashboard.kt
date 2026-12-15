package com.lover.connect

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Shared module home for the Orbis destination and notification shortcut. */
@Composable
fun BridgeDashboard(
    modifier: Modifier = Modifier,
    legacyAutomationReadOnly: Boolean = false,
    headerContent: @Composable () -> Unit = {},
    sentinelContent: (@Composable () -> Unit)? = null,
    initialSection: String? = null,
) {
    var selectedName by rememberSaveable(initialSection) {
        mutableStateOf(initialSection?.takeIf { name -> BridgeSection.entries.any { it.name == name } })
    }
    var showCompanionHelp by rememberSaveable { mutableStateOf(false) }
    val selected = BridgeSection.entries.firstOrNull { it.name == selectedName }
    BackHandler(selected != null) { selectedName = null }
    if (selected != null) {
        Column(modifier.fillMaxSize()) {
            Surface(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                TextButton(
                    onClick = { selectedName = null },
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                ) {
                    Text("‹ 返回手机与陪伴")
                }
            }
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                key(selected) {
                    if (selected == BridgeSection.SENTINEL && sentinelContent != null) {
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                            sentinelContent()
                        }
                    } else MainScreen(Modifier.fillMaxSize(), selected, legacyAutomationReadOnly = legacyAutomationReadOnly)
                }
            }
        }
    } else {
        BoxWithConstraints(modifier.fillMaxSize()) {
        val compactTiles = maxWidth >= 360.dp && LocalDensity.current.fontScale <= 1.15f
        LazyVerticalGrid(columns = GridCells.Fixed(if (compactTiles) 3 else 2), modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(bottom = 4.dp)) {
                    headerContent()
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(22.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text("手机与陪伴", fontSize = 23.sp, fontWeight = FontWeight.SemiBold)
                            Surface(
                                onClick = { showCompanionHelp = true },
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                                modifier = Modifier.size(28.dp).testTag("bridge-dashboard-help"),
                            ) {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    Text(
                                        "?",
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            items(BridgeSection.entries, key = { it.name }) { section ->
                Card(onClick = { selectedName = section.name }, modifier = Modifier.fillMaxWidth().heightIn(min = if (compactTiles) 128.dp else 150.dp),
                    shape = RoundedCornerShape(22.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
                    Column(Modifier.padding(if (compactTiles) 12.dp else 16.dp), verticalArrangement = Arrangement.spacedBy(if (compactTiles) 7.dp else 11.dp)) {
                        Text(when (section) {
                            BridgeSection.CONNECTION -> "⌘"; BridgeSection.VISION -> "◉"
                            BridgeSection.REST -> "◷"; BridgeSection.LOCATION -> "⌖"
                            BridgeSection.CONTEXT -> "≋"; BridgeSection.CONTROLS -> "⌁"
                            BridgeSection.SENTINEL -> "✦"; BridgeSection.LOCAL -> "▤"
                        }, fontSize = if (compactTiles) 23.sp else 25.sp, color = MaterialTheme.colorScheme.primary)
                        Text(section.title, fontSize = if (compactTiles) 14.sp else 16.sp, fontWeight = FontWeight.SemiBold)
                        Text(if (compactTiles) section.description.substringBefore(" · ") else section.description,
                            fontSize = if (compactTiles) 11.sp else 12.sp, lineHeight = if (compactTiles) 16.sp else 18.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        if (showCompanionHelp) {
            AlertDialog(
                onDismissRequest = { showCompanionHelp = false },
                title = { Text("手机与陪伴说明") },
                text = {
                    Column(
                        Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text("1. 按需开启，不会偷偷运行", fontWeight = FontWeight.SemiBold)
                        Text("这里的陪伴功能已经按分类收好，每一项都要你单独打开和授权，点进页面本身不会开始观察或采集。如果你手机上以前装过单独的旧陪伴 App，记得先把那边关掉，免得两边重复跑。")
                        HorizontalDivider()
                        Text("2. 权限与提醒规则", fontWeight = FontWeight.SemiBold)
                        Text(
                            if (legacyAutomationReadOnly) {
                                "让 AI 帮忙操作手机仍需要打开陪伴服务和对应的系统权限。现在的定时提醒与主动唤醒统一在「哨兵与自我唤醒」里管理（可以查看 AI 建的规则和你的总开关）；这里保留的旧自动化设置只能查看、不能修改。所有权限、隐私范围和随时停止，都始终由你控制。"
                            } else {
                                "陪伴能力已经内置在 Orbis 里，直接给当前 AI 开启原生工具就行，不用再手动连本机 MCP。操作手机仍需要开启陪伴服务和系统权限；本地资料不依赖后台服务。"
                            }
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showCompanionHelp = false }) { Text("知道了") }
                },
            )
        }
        }
    }
}
