package me.rerere.rikkahub.ui.pages.assistant.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.ui.Alignment
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.R
import com.dokar.sonner.ToastType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.ui.components.ai.McpPicker
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.pages.orbis.OrbisToolFoldingManagerDialog
import me.rerere.rikkahub.ui.pages.orbis.orbisSettingsAssistant
import me.rerere.rikkahub.ui.pages.orbis.orbisSettingsLabel
import me.rerere.rikkahub.ui.pages.orbis.orbisSettingsWithDeferredToolsEnabled
import me.rerere.rikkahub.ui.pages.orbis.orbisSettingsWithMcpSelection
import me.rerere.rikkahub.ui.pages.orbis.orbisSettingsWithToolFolding
import me.rerere.rikkahub.ui.theme.CustomColors
import org.koin.compose.koinInject

@Composable
fun AssistantMcpPage(id: String) {
    val store = koinInject<SettingsStore>()
    val settings by store.settingsFlow.collectAsStateWithLifecycle()
    val assistant = orbisSettingsAssistant(settings, id)
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    var saving by remember(id) { mutableStateOf(false) }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = {
                    Column {
                        Text(stringResource(R.string.assistant_page_tab_mcp))
                        Text(assistant?.let { "AI 配置：${orbisSettingsLabel(it.name, "默认 AI")}" }
                            ?: if (settings.init) "正在读取配置" else "原 AI 配置已不可用",
                            style = MaterialTheme.typography.bodyMedium)
                    }
                },
                navigationIcon = {
                    BackButton()
                },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        val layoutDirection = LocalLayoutDirection.current
        if (assistant == null) {
            Text("不会修改其他 AI 的工具选用，请返回原对话核对配置。", Modifier.padding(innerPadding).padding(16.dp))
        } else {
            val boundEnabledServers = settings.mcpServers.filter {
                it.commonOptions.enable && it.id in assistant.mcpServers
            }
            val boundEnabledTools = boundEnabledServers.sumOf { srv ->
                srv.commonOptions.tools.count { it.enable }
            }
            var showFoldingManager by remember { mutableStateOf(false) }
            if (showFoldingManager) {
                OrbisToolFoldingManagerDialog(
                    assistant = assistant,
                    settings = settings,
                    busy = saving,
                    onSave = { nextEnabled, nextConfig ->
                        if (!saving) {
                            saving = true
                            scope.launch {
                                try {
                                    store.update { current ->
                                        orbisSettingsWithToolFolding(current, id, nextEnabled, nextConfig)
                                    }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    toaster.show("工具折叠配置未能保存，请重试。", type = ToastType.Error)
                                } finally {
                                    saving = false
                                }
                            }
                        }
                    },
                    onDismiss = { showFoldingManager = false },
                )
            }
            McpPicker(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = innerPadding.calculateStartPadding(layoutDirection) + 16.dp,
                    top = innerPadding.calculateTopPadding(),
                    end = innerPadding.calculateEndPadding(layoutDirection) + 16.dp,
                    bottom = innerPadding.calculateBottomPadding() + 16.dp,
                ),
                assistant = assistant,
                servers = settings.mcpServers,
                headerContent = {
                    Column(modifier = Modifier.padding(bottom = 8.dp)) {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            ),
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "低频工具按需折叠（省 Token 模式）",
                                            style = MaterialTheme.typography.titleMedium,
                                        )
                                        Text(
                                            text = "已启用 ${boundEnabledServers.size} 个 MCP · $boundEnabledTools 项工具",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                    Switch(
                                        checked = assistant.orbisDeferredToolsEnabled,
                                        enabled = !saving,
                                        onCheckedChange = { enabled ->
                                            if (!saving) {
                                                saving = true
                                                scope.launch {
                                                    try {
                                                        store.update { current ->
                                                            orbisSettingsWithDeferredToolsEnabled(current, id, enabled)
                                                        }
                                                    } catch (cancelled: CancellationException) {
                                                        throw cancelled
                                                    } catch (_: Exception) {
                                                        toaster.show("省 Token 模式未能保存，请重试。", type = ToastType.Error)
                                                    } finally {
                                                        saving = false
                                                    }
                                                }
                                            }
                                        },
                                    )
                                }
                                Text(
                                    text = "开启后无需关闭任何 MCP 或云端工具：可按需勾选单个工具折叠/直出，或开启「全部精简」（未折叠工具仅发名称与一句话定义）；AI 也可用 orbis_tool_folding 做相同调整，固定目录不破缓存。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                androidx.compose.material3.OutlinedButton(
                                    enabled = !saving,
                                    onClick = { showFoldingManager = true },
                                ) {
                                    val compactTag = if (assistant.orbisToolFolding.compactDirectDescriptions) " · 全部精简已开" else ""
                                    Text("自定义折叠与精简列表$compactTag")
                                }
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        me.rerere.rikkahub.ui.components.ai.StSelfModelSettingsCard(
                            servers = settings.mcpServers,
                            assistants = settings.assistants,
                            lockedAssistant = assistant,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                },
                onUpdateAssistant = { proposed ->
                    if (!saving && proposed.id == assistant.id) {
                        saving = true
                        scope.launch {
                            try {
                                store.update { current -> orbisSettingsWithMcpSelection(current, id, proposed) }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                toaster.show("MCP 选用未能保存，请重新进入核对。", type = ToastType.Error)
                            } finally {
                                saving = false
                            }
                        }
                    }
                }
            )
        }
    }
}
