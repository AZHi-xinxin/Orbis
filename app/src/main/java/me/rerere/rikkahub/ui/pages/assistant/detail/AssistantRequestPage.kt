package me.rerere.rikkahub.ui.pages.assistant.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.ui.Alignment
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.ai.provider.ModelType
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.HelpCircle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.OrbisBackgroundWakeScope
import me.rerere.rikkahub.ui.components.ai.ModelSelector
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.pages.orbis.OrbisToolFoldingManagerDialog
import me.rerere.rikkahub.ui.pages.orbis.orbisScrollAnchor
import me.rerere.rikkahub.ui.pages.orbis.orbisSectionHighlight
import me.rerere.rikkahub.ui.theme.CustomColors
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf

@Composable
fun AssistantRequestPage(
    id: String,
    initialSection: String? = null,
) {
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
    var showPageQa by remember { mutableStateOf(false) }

    if (showPageQa) {
        RequestQaHelpDialog(
            title = "自定义请求 · 常见问题 Q&A",
            items = listOf(
                RequestQaItem(
                    question = "这一页这么多开关，哪些是所有模型通用、哪些只修 DeepSeek？",
                    answer = buildAnnotatedString {
                        append("整页大部分功能（后台唤醒备用模型、工具折叠精简、自定义请求头/请求体、以及「历史思考链注入后续常规上下文」）")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append("都是所有模型通用")
                        }
                        append("；\n只有下方")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append("「思考链自然优化（持续护航）」这一块仅修 DeepSeek 的思考链")
                        }
                        append("，且")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append("需要先开启思考回传才会生效")
                        }
                        append("。\n\n直接抄作业：\n• ")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append("「历史思考链注入后续常规上下文」")
                        }
                        append("：")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append("用的不是中转站就不用开，保持关闭。")
                        }
                        append("\n• ")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append("「保持思考链优化」")
                        }
                        append("：用 DeepSeek 时建议常开，用来防思考链变机械。")
                    },
                ),
                RequestQaItem(
                    question = "“思考回传”在哪里打开？",
                    answer = buildAnnotatedString {
                        append("到「设置 → 模型连接 → 点开你的 DeepSeek 连接」里，把 ")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append("「回传历史思考」")
                        }
                        append(" 打开就行。")
                    },
                ),
                RequestQaItem(
                    question = "改这里的开关会弄丢我手机里的聊天记录吗？",
                    answer = buildAnnotatedString {
                        append("完全不会。这一页所有开关都只影响“发给模型看的那份请求副本”，")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append("绝不会删改你手机里保存和显示的聊天记录")
                        }
                        append("，随时可以开开关关。")
                    },
                ),
            ),
            onDismiss = { showPageQa = false },
        )
    }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(stringResource(R.string.assistant_page_tab_request))
                        RequestHelpQuestionButton(
                            contentDescription = "查看自定义请求说明",
                            onClick = { showPageQa = true },
                        )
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
        AssistantRequestContent(
            innerPadding = innerPadding,
            assistant = assistant,
            onUpdate = { vm.update(it) },
            manualReasoningExclusionCounts = manualReasoningExclusionCounts,
            onClearAllManualReasoningExclusions = { vm.clearAllManualReasoningScrubExclusions() },
            onPreviewDeepSeekReasoningFilter = { draft -> vm.previewDeepSeekReasoningFilter(draft) },
            initialSection = initialSection,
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
    initialSection: String? = null,
) {
    val settings = LocalSettings.current
    var showFoldingManager by remember { mutableStateOf(false) }
    var showInjectReasoningQa by remember { mutableStateOf(false) }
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
    if (showInjectReasoningQa) {
        RequestQaHelpDialog(
            title = "历史思考链注入上下文 · Q&A",
            items = listOf(
                RequestQaItem(
                    question = "这个开关是干嘛用的？",
                    answer = buildAnnotatedString {
                        append("平时 AI 读自己以前的思考过程，走的是专门的思考通道。但有些")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append("第三方中转站")
                        }
                        append("或特殊模型会直接把那条通道扔掉，只看聊天正文。打开这个开关后，Orbis 发消息时会把以前轮次的思考贴上 [历史思考] 标签，临时写进发给模型的正文里让它看见（")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append("不会修改你手机里看到的聊天记录")
                        }
                        append("）。")
                    },
                ),
                RequestQaItem(
                    question = "我需要打开它吗？",
                    answer = buildAnnotatedString {
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append("如果你用的不是中转站（比如官方直连或正常支持的接口），这项不用开，保持关闭就好！")
                        }
                        append("只有用中转站、且发现 AI 完全读不到历史思考时，才需要试着打开它。")
                    },
                ),
                RequestQaItem(
                    question = "开了之后切换模型会乱串、多花钱吗？",
                    answer = buildAnnotatedString {
                        append("不会乱串。不同模型家族默认自动隔离（切到 Gemini 时不会自动塞进 DeepSeek 的旧思考；需要跨模型查看或改写时 AI 会按需调工具）。")
                        append("如果同时开了下面的「保持思考链优化」，DeepSeek 的工具轮与哨兵/唤醒轮思考也不会漏塞进去，已手动排除的思考同样不会注入。")
                    },
                ),
            ),
            onDismiss = { showInjectReasoningQa = false },
        )
    }
    val scrollState = rememberScrollState()
    var containerWindowTop by remember { mutableFloatStateOf(Float.NaN) }
    val anchors = remember { mutableStateMapOf<String, Int>() }
    var didAutoScroll by remember(initialSection) { mutableStateOf(false) }
    val targetAnchorY = initialSection?.let { anchors[it] }
    LaunchedEffect(initialSection, targetAnchorY) {
        if (!didAutoScroll && targetAnchorY != null) {
            didAutoScroll = true
            scrollState.animateScrollTo((targetAnchorY - 24).coerceAtLeast(0))
        }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned { containerWindowTop = it.positionInWindow().y }
            .verticalScroll(scrollState)
            .padding(horizontal = 16.dp)
            .padding(innerPadding)
            .imePadding(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .orbisScrollAnchor("background_wake_model", scrollState, { containerWindowTop }, anchors)
                .orbisSectionHighlight(initialSection == "background_wake_model", cornerRadius = 12.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            ),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "后台唤醒备用模型（可选省费）",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = "留空则始终跟随当前主聊天模型。选一个轻量省费模型后，用于后台静默判断是否要回复（或自动哨兵唤醒）；正常人类对话、语音通话与桌游始终使用主模型，若备用模型不可用或缺图/缺工具能力会自动安全回退主模型。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ModelSelector(
                    modelId = assistant.orbisBackgroundWakeModelId,
                    type = ModelType.CHAT,
                    providers = settings.providers,
                    onSelect = { selected ->
                        onUpdate(assistant.copy(orbisBackgroundWakeModelId = selected.id))
                    },
                    onlyIcon = false,
                )
                if (assistant.orbisBackgroundWakeModelId != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        androidx.compose.material3.FilterChip(
                            selected = assistant.orbisBackgroundWakeScope == OrbisBackgroundWakeScope.HIDDEN_ONLY,
                            onClick = {
                                onUpdate(assistant.copy(orbisBackgroundWakeScope = OrbisBackgroundWakeScope.HIDDEN_ONLY))
                            },
                            label = { Text("仅后台静默判断") },
                        )
                        androidx.compose.material3.FilterChip(
                            selected = assistant.orbisBackgroundWakeScope == OrbisBackgroundWakeScope.HIDDEN_AND_WAKE,
                            onClick = {
                                onUpdate(assistant.copy(orbisBackgroundWakeScope = OrbisBackgroundWakeScope.HIDDEN_AND_WAKE))
                            },
                            label = { Text("含自动哨兵唤醒") },
                        )
                    }
                    androidx.compose.material3.TextButton(
                        onClick = {
                            onUpdate(assistant.copy(orbisBackgroundWakeModelId = null))
                        },
                    ) {
                        Text("恢复跟随主模型")
                    }
                }
            }
        }

        HorizontalDivider()

        Card(
            modifier = Modifier
                .fillMaxWidth()
                .orbisScrollAnchor("tool_folding", scrollState, { containerWindowTop }, anchors)
                .orbisSectionHighlight(initialSection == "tool_folding", cornerRadius = 12.dp),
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
            modifier = Modifier
                .fillMaxWidth()
                .orbisScrollAnchor("history_reasoning_injection", scrollState, { containerWindowTop }, anchors)
                .orbisSectionHighlight(initialSection == "history_reasoning_injection", cornerRadius = 12.dp),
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
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "历史思考链注入后续常规上下文",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        RequestHelpQuestionButton(
                            contentDescription = "查看历史思考链注入上下文说明",
                            onClick = { showInjectReasoningQa = true },
                        )
                    }
                    Switch(
                        checked = assistant.injectHistoryReasoningIntoContext,
                        onCheckedChange = { enabled ->
                            onUpdate(assistant.copy(injectHistoryReasoningIntoContext = enabled))
                        },
                    )
                }
                Text(
                    text = buildAnnotatedString {
                        append("默认关闭 · ")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append("用的不是中转站不用开")
                        }
                        append("，点上方问号查看详细 Q&A。")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        HorizontalDivider()

        androidx.compose.foundation.layout.Box(
            modifier = Modifier
                .fillMaxWidth()
                .orbisScrollAnchor("ds_reasoning_filter", scrollState, { containerWindowTop }, anchors)
                .orbisSectionHighlight(initialSection == "ds_reasoning_filter", cornerRadius = 12.dp),
        ) {
            DeepSeekReasoningFilterCard(
                config = assistant.deepSeekReasoningFilter,
                manualExclusionCounts = manualReasoningExclusionCounts,
                onUpdate = { updatedConfig ->
                    onUpdate(assistant.copy(deepSeekReasoningFilter = updatedConfig))
                },
                onClearAllManualExclusions = onClearAllManualReasoningExclusions,
                onPreviewRecentConversation = onPreviewDeepSeekReasoningFilter,
            )
        }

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

internal data class RequestQaItem(
    val question: String,
    val answer: AnnotatedString,
)

@Composable
internal fun RequestHelpQuestionButton(
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    IconButton(
        onClick = onClick,
        modifier = modifier.size(32.dp),
    ) {
        Icon(
            imageVector = HugeIcons.HelpCircle,
            contentDescription = contentDescription,
            modifier = Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
    }
}

@Composable
internal fun RequestQaHelpDialog(
    title: String,
    items: List<RequestQaItem>,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items.forEachIndexed { index, item ->
                    if (index > 0) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "Q：${item.question}",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = buildAnnotatedString {
                                append("A：")
                                append(item.answer)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("看懂了")
            }
        },
    )
}
