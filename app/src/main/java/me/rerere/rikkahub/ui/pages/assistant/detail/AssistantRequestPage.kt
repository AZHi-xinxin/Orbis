package me.rerere.rikkahub.ui.pages.assistant.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.ui.Alignment
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.pages.orbis.OrbisToolFoldingManagerDialog
import me.rerere.rikkahub.ui.theme.CustomColors
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf

@Composable
fun AssistantRequestPage(id: String) {
    val vm: AssistantDetailVM = koinViewModel(
        parameters = {
            parametersOf(id)
        }
    )
    val assistant by vm.assistant.collectAsStateWithLifecycle()
    val manualReasoningExclusionCounts by vm.manualReasoningExclusionCounts.collectAsStateWithLifecycle()
    LaunchedEffect(assistant.id) {
        vm.refreshManualReasoningExclusionCount()
    }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = {
                    Text(stringResource(R.string.assistant_page_tab_request))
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
        AssistantRequestContent(
            innerPadding = innerPadding,
            assistant = assistant,
            onUpdate = { vm.update(it) },
            manualReasoningExclusionCounts = manualReasoningExclusionCounts,
            onClearAllManualReasoningExclusions = { vm.clearAllManualReasoningScrubExclusions() },
            onPreviewDeepSeekReasoningFilter = { draft -> vm.previewDeepSeekReasoningFilter(draft) },
        )
    }
}

@Composable
internal fun AssistantRequestContent(
    innerPadding: PaddingValues,
    assistant: Assistant,
    onUpdate: (Assistant) -> Unit,
    manualReasoningExclusionCounts: me.rerere.ai.provider.providers.openai.ManualReasoningExclusionCounts =
        me.rerere.ai.provider.providers.openai.ManualReasoningExclusionCounts(),
    onClearAllManualReasoningExclusions: (suspend () -> Result<Int>)? = null,
    onPreviewDeepSeekReasoningFilter: (suspend (me.rerere.ai.provider.providers.openai.DeepSeekReasoningFilterConfig) -> DeepSeekReasoningFilterPreviewUiState)? = null,
) {
    val settings = LocalSettings.current
    var showFoldingManager by remember { mutableStateOf(false) }
    if (showFoldingManager) {
        OrbisToolFoldingManagerDialog(
            assistant = assistant,
            settings = settings,
            onSave = { nextEnabled, nextConfig ->
                onUpdate(assistant.copy(orbisDeferredToolsEnabled = nextEnabled, orbisToolFolding = nextConfig))
            },
            onDismiss = { showFoldingManager = false },
        )
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(innerPadding)
            .imePadding(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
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
                    Text(
                        text = "低频工具按需折叠（省 Token 模式）",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = assistant.orbisDeferredToolsEnabled,
                        onCheckedChange = { enabled ->
                            onUpdate(assistant.copy(orbisDeferredToolsEnabled = enabled))
                        },
                    )
                }
                Text(
                    text = "可自由勾选要折叠的工具（不勾默认直出）、选用一键默认折叠，或开启「全部精简」（未折叠工具只发工具名与一句话定义，不发长详情）；AI 也可通过 orbis_tool_folding 自主调整，固定目录不破缓存。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                androidx.compose.material3.OutlinedButton(
                    onClick = { showFoldingManager = true },
                ) {
                    val compactTag = if (assistant.orbisToolFolding.compactDirectDescriptions) " · 全部精简已开" else ""
                    Text("自定义折叠与精简列表$compactTag")
                }
            }
        }

        HorizontalDivider()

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
                    Text(
                        text = "历史思考链注入后续常规上下文",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = assistant.injectHistoryReasoningIntoContext,
                        onCheckedChange = { enabled ->
                            onUpdate(assistant.copy(injectHistoryReasoningIntoContext = enabled))
                        },
                    )
                }
                Text(
                    text = "默认关闭。开启后，已完成历史轮次的 AI 思考内容会以 [历史思考]...[/历史思考] 写入发送副本的助手正文（不修改本地聊天记录），供忽略跨轮 reasoning_content 的模型或中转读取；当前轮工具调用保持原生思考字段，已手动排除的思考不会注入。开启会增加上下文 Token 消耗。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        HorizontalDivider()

        DeepSeekReasoningFilterCard(
            config = assistant.deepSeekReasoningFilter,
            manualExclusionCounts = manualReasoningExclusionCounts,
            onUpdate = { updatedConfig ->
                onUpdate(assistant.copy(deepSeekReasoningFilter = updatedConfig))
            },
            onClearAllManualExclusions = onClearAllManualReasoningExclusions,
            onPreviewRecentConversation = onPreviewDeepSeekReasoningFilter,
        )

        HorizontalDivider()

        CustomHeaders(
            headers = assistant.customHeaders,
            onUpdate = {
                onUpdate(
                    assistant.copy(
                        customHeaders = it
                    )
                )
            }
        )

        HorizontalDivider()

        CustomBodies(
            customBodies = assistant.customBodies,
            onUpdate = {
                onUpdate(
                    assistant.copy(
                        customBodies = it
                    )
                )
            }
        )
    }
}
