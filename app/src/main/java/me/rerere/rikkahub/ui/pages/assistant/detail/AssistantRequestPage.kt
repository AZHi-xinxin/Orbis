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
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.ui.components.nav.BackButton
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
                    text = "开启后，所有已选 MCP、云端与扩展工具全部保持可用，但每轮只直接发送核心高频工具与 StillerBrain，其余工具折叠至统一按需入口（orbis_tool_discover + orbis_tool_call）。固定目录不破坏提示词缓存，工具较多时可大幅节省每轮输入 Token。",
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
