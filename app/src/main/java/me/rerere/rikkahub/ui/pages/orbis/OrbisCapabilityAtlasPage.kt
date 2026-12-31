package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.BookOpen01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings

internal enum class OrbisCapabilityAtlasCategory(val label: String) {
    ALL("全部"),
    COMPANION("手机与陪伴"),
    CHAT_MEMORY("聊天与记忆"),
    APPEARANCE("美化与装扮"),
    PLAY_CREATE("一起玩与创作"),
    PRODUCTIVITY("效率与扩展"),
}

internal data class OrbisCapabilityAtlasItem(
    val id: String,
    val category: OrbisCapabilityAtlasCategory,
    val title: String,
    val plainSummary: String,
    val askAiExample: String,
    val navDestinationId: String,
    val keywords: List<String> = emptyList(),
)

/**
 * Plain-Chinese, scenario-grouped capability wall so both humans and AI can see everything Orbis
 * can natively do without memorizing technical tool names or installing unnecessary external MCPs.
 */
internal fun orbisCapabilityAtlasEntries(): List<OrbisCapabilityAtlasItem> = listOf(
    // 1. 手机与陪伴
    OrbisCapabilityAtlasItem(
        id = "atlas_app_lock",
        category = OrbisCapabilityAtlasCategory.COMPANION,
        title = "锁应用 / 防沉迷拦人",
        plainSummary = "刷短视频或熬夜时，AI 可原生锁住指定软件并弹出带头像、留言与倒计时的全屏拦人页，双击或通知栏应急解锁后会自动提醒原窗口 AI；无需接外部家机锁或 MCP。",
        askAiExample = "帮我把小红书锁 30 分钟，再刷就拦我",
        navDestinationId = "phone_controls",
        keywords = listOf("家机锁", "锁软件", "应用锁", "戒手机", "广播接口", "应急解锁", "lock_app"),
    ),
    OrbisCapabilityAtlasItem(
        id = "atlas_screen_observation",
        category = OrbisCapabilityAtlasCategory.COMPANION,
        title = "AI 亲眼看屏幕（屏幕观察）",
        plainSummary = "当前 AI 模型支持视觉时，默认直接截屏给 AI 本人亲眼看，免填第三方视觉密钥和观察人格；无视觉模型也可填一个备用视觉密钥兜底。",
        askAiExample = "每隔半小时瞄一眼我屏幕，抓到摸鱼就管我",
        navDestinationId = "phone_vision",
        keywords = listOf("看屏幕", "打小报告", "捉拿", "截屏", "视觉", "screen_observation"),
    ),
    OrbisCapabilityAtlasItem(
        id = "atlas_sentinels",
        category = OrbisCapabilityAtlasCategory.COMPANION,
        title = "主动找你与定时哨兵",
        plainSummary = "早安晚安仪式、静默约定、息屏刚解锁找你、夜间用机与低电量提醒。只要开一下总开关，具体频率和话术都能交给 AI 设好。",
        askAiExample = "每天早上 8 点叫我起床，晚上熬夜刷手机就来抓我",
        navDestinationId = "phone_sentinel",
        keywords = listOf("主动发消息", "定时唤醒", "刚解锁", "熬夜", "低电量", "哨兵"),
    ),
    OrbisCapabilityAtlasItem(
        id = "atlas_geofence",
        category = OrbisCapabilityAtlasCategory.COMPANION,
        title = "位置围栏与报平安",
        plainSummary = "设置家、公司或常去地点范围，离开或平安到达时自动触发 AI 提醒与关心。",
        askAiExample = "我晚上到家的时候你记得跟我说一声",
        navDestinationId = "phone_location",
        keywords = listOf("定位", "回家", "出门", "安全围栏", "geofence"),
    ),
    OrbisCapabilityAtlasItem(
        id = "atlas_companion_daily",
        category = OrbisCapabilityAtlasCategory.COMPANION,
        title = "定闹钟、发通知与日常小工具",
        plainSummary = "让 AI 给手机定闹钟、发系统通知、查前台应用与纪念日；只需打开原生陪伴工具和陪伴服务。",
        askAiExample = "帮我定一个明天早上 7 点半的闹钟",
        navDestinationId = "phone_local",
        keywords = listOf("闹钟", "通知", "纪念日", "陪伴服务", "震动"),
    ),
    OrbisCapabilityAtlasItem(
        id = "atlas_toy_lab",
        category = OrbisCapabilityAtlasCategory.COMPANION,
        title = "智能玩具直连与多通道实验台（Toy Lab）",
        plainSummary = "支持一键直连与自定义 BLE 实验台双向切换；实验台可多通道独立并发运行、单独暂停与平滑切换，改名改描述不丢已验证状态。",
        askAiExample = "帮我看看当前连接的智能玩具状态，或者进实验台配多通道动作",
        navDestinationId = "phone_controls",
        keywords = listOf("玩具", "蓝牙", "实验台", "多通道", "toy", "toy_lab", "ble"),
    ),

    // 2. 聊天与记忆
    OrbisCapabilityAtlasItem(
        id = "atlas_voice_video_call",
        category = OrbisCapabilityAtlasCategory.CHAT_MEMORY,
        title = "语音通话与视频通话",
        plainSummary = "随时连麦或开视频；具备原生听觉或视觉的模型，还能在聊天里直接问 AI 调出卡片，开启「原声直传」与「说话多帧连拍」。",
        askAiExample = "你的模型支持原声直传吗？支持的话帮我调卡片打开",
        navDestinationId = "setting_voice_wake",
        keywords = listOf("打电话", "连麦", "视频", "原声", "来电"),
    ),
    OrbisCapabilityAtlasItem(
        id = "atlas_memory_atlas",
        category = OrbisCapabilityAtlasCategory.CHAT_MEMORY,
        title = "记忆星图与 ST 长期记忆",
        plainSummary = "可视化查看本机与 StillerBrain 记忆星盘，支持按星检索与多窗口衔接。",
        askAiExample = "打开记忆星图看看我们最近的记忆",
        navDestinationId = "core_memory_atlas",
        keywords = listOf("星图", "星盘", "st", "stillerbrain", "长期记忆"),
    ),
    OrbisCapabilityAtlasItem(
        id = "atlas_chat_migration",
        category = OrbisCapabilityAtlasCategory.CHAT_MEMORY,
        title = "聊天记录搬家与完整备份",
        plainSummary = "原生导入 DeepSeek、ChatGPT、Claude、Codex、RikkaHub、Kelivo、Operit、Polaris 聊天记录，支持本机 ZIP 与云端备份。",
        askAiExample = "我想把别的前端聊天记录导入进来",
        navDestinationId = "setting_backup",
        keywords = listOf("导入", "导出", "迁移", "备份", "搬家"),
    ),
    OrbisCapabilityAtlasItem(
        id = "atlas_conversation_search_and_media",
        category = OrbisCapabilityAtlasCategory.CHAT_MEMORY,
        title = "按时间搜聊天记录、多图宫格与左右滑动大图",
        plainSummary = "AI 搜索历史聊天时可按日期或时间区间精准筛选并看到每条消息的准确时间；聊天发送多张图片自动拼成紧凑宫格，点开大图可直接左右滑动切换与保存。",
        askAiExample = "帮我搜一下上周三晚上我们聊过什么",
        navDestinationId = "core_chat",
        keywords = listOf("搜索聊天", "按时间查", "历史记录", "多图", "宫格", "大图", "左右滑动", "conversation_search"),
    ),
    OrbisCapabilityAtlasItem(
        id = "atlas_groups",
        category = OrbisCapabilityAtlasCategory.CHAT_MEMORY,
        title = "AI 群聊、朋友圈与星光茶室",
        plainSummary = "拉多位 AI 同场聊天、互动发动态，也支持一键接入外部 TechHub 星光茶室。",
        askAiExample = "帮我打开群聊入口或接入星光茶室",
        navDestinationId = "core_groups",
        keywords = listOf("群聊", "多AI", "朋友圈", "社区", "techhub"),
    ),

    // 3. 美化与装扮
    OrbisCapabilityAtlasItem(
        id = "atlas_appearance",
        category = OrbisCapabilityAtlasCategory.APPEARANCE,
        title = "主题包、背景、气泡、头像尺寸与动态头像框",
        plainSummary = "自由定制聊天背景、气泡样式、透明折叠条、聊天头像大小滑条与动态头像挂件，也可去主题商店下载或让 AI 替你设计主题草稿。",
        askAiExample = "帮我打开自定义美化，或者给我配一套主题",
        navDestinationId = "appearance_diy",
        keywords = listOf("皮肤", "主题", "壁纸", "头像框", "头像大小", "滑条", "气泡", "diy"),
    ),
    OrbisCapabilityAtlasItem(
        id = "atlas_fonts",
        category = OrbisCapabilityAtlasCategory.APPEARANCE,
        title = "换字体与 AI 专属手写字",
        plainSummary = "支持全局换字体或只换 AI 输出的文字字体；AI 也能在工作区用工具为你制作和切换专属字体。",
        askAiExample = "你可以只把你回复的文字换成手写字体吗",
        navDestinationId = "appearance_typography_and_reasoning_style",
        keywords = listOf("字体", "造字", "手写", "字号", "排版"),
    ),
    OrbisCapabilityAtlasItem(
        id = "atlas_bubble_notes",
        category = OrbisCapabilityAtlasCategory.APPEARANCE,
        title = "气泡小纸条、贴纸与表情包",
        plainSummary = "AI 可以在消息气泡旁贴手撕纸条、贴纸挂件，也可以互发自定义图片与动图表情包。",
        askAiExample = "给我刚才那句话贴一张小纸条挂件",
        navDestinationId = "tool_stickers",
        keywords = listOf("纸条", "挂件", "贴纸", "表情包", "斗图"),
    ),

    // 4. 一起玩与创作
    OrbisCapabilityAtlasItem(
        id = "atlas_minigames",
        category = OrbisCapabilityAtlasCategory.PLAY_CREATE,
        title = "内置五子棋与 HTML 小游戏机",
        plainSummary = "点一下浮窗就能和当前窗口 AI 真身下九路五子棋，还能让 AI 现写新 HTML 小游戏边聊边同局。",
        askAiExample = "我们来下一盘五子棋吧",
        navDestinationId = "tool_games",
        keywords = listOf("五子棋", "小游戏", "浮窗", "同局", "html"),
    ),
    OrbisCapabilityAtlasItem(
        id = "atlas_tabletop",
        category = OrbisCapabilityAtlasCategory.PLAY_CREATE,
        title = "圆桌桌游与本机海龟汤",
        plainSummary = "内置 UNO、狼人杀、谁是卧底、你画我猜、斗地主、麻将、七席心牢和海龟汤，AI 可发卡片一键开桌。",
        askAiExample = "发一张 UNO 或海龟汤的开桌卡片给我",
        navDestinationId = "tool_boardgames",
        keywords = listOf("桌游", "uno", "狼人杀", "海龟汤", "斗地主", "麻将", "卧底"),
    ),
    OrbisCapabilityAtlasItem(
        id = "atlas_encounter",
        category = OrbisCapabilityAtlasCategory.PLAY_CREATE,
        title = "《相遇》双人原野同游",
        plainSummary = "在 Orbis 原生独立页面里打开《相遇》，可以让当前窗口的 AI 真身直接开新小屋发你 12 位人类码（手机和电脑都能接续同一角色），或建好六位房号邀 AI 坐进蓝方一起漫步、吹海螺、合鸣和串门，还能缩成悬浮小窗边玩边聊。",
        askAiExample = "帮我打开《相遇》并开个双人小屋，把 12 位人类码发给我",
        navDestinationId = "tool_encounter",
        keywords = listOf("相遇", "双人同游", "草甸", "原野", "海螺", "蓝方", "人类码", "encounter"),
    ),
    OrbisCapabilityAtlasItem(
        id = "atlas_pet",
        category = OrbisCapabilityAtlasCategory.PLAY_CREATE,
        title = "宠物区与电子宠物陪伴",
        plainSummary = "在 Orbis 里和 AI 一起养小宠物、照料互动，随时查看宠物状态。",
        askAiExample = "帮我打开宠物区开关，我们去看看小宠物",
        navDestinationId = "tool_pet",
        keywords = listOf("桌宠", "宠物", "养宠", "pet"),
    ),
    OrbisCapabilityAtlasItem(
        id = "atlas_gallery_garden",
        category = OrbisCapabilityAtlasCategory.PLAY_CREATE,
        title = "格子作品、秘密基地、工坊与藏书阁",
        plainSummary = "收藏 AI 写的互动网页和番外长文、参考图生图、导入电子书一起批注共读，还有星河音乐与语音收藏。",
        askAiExample = "帮我打开格子、秘密基地、生图工坊或后花园藏书阁",
        navDestinationId = "tool_gallery",
        keywords = listOf("格子", "秘密基地", "番外", "生图", "共读", "藏书阁", "音乐"),
    ),

    // 5. 效率与扩展
    OrbisCapabilityAtlasItem(
        id = "atlas_workspace",
        category = OrbisCapabilityAtlasCategory.PRODUCTIVITY,
        title = "工作区终端与网页实时预览",
        plainSummary = "AI 可以在手机本地工作区写代码、跑脚本、生成工具，并直接渲染成可交互的预览卡片。",
        askAiExample = "在工作区帮我写个小网页并预览给我看",
        navDestinationId = "tool_workspace",
        keywords = listOf("工作区", "代码", "终端", "python", "预览", "workspace"),
    ),
    OrbisCapabilityAtlasItem(
        id = "atlas_workspace_saf",
        category = OrbisCapabilityAtlasCategory.PRODUCTIVITY,
        title = "手机文件夹按目录授权（SAF 权限闸门）",
        plainSummary = "在工作区里为当前 AI 单独挑选手机里的指定文件夹：默认只读（L1），可随时升级读写（L2）或一键收回权限，绝不跨助手串权。",
        askAiExample = "我想授权一个手机文件夹给你读写，带我去工作区开一下",
        navDestinationId = "tool_workspace",
        keywords = listOf("文件夹", "外部目录", "授权", "读写", "saf", "权限闸门", "orbis_workspace_saf"),
    ),
    OrbisCapabilityAtlasItem(
        id = "atlas_workspace_apk",
        category = OrbisCapabilityAtlasCategory.PRODUCTIVITY,
        title = "手机里直接写独立小 APP 并审查安装",
        plainSummary = "AI 可在当前工作区生成轻量独立 Android 应用骨架并打包成签名 APK，再向聊天递出带完整权限审查清单的安装卡，由你亲手核对后交由系统安装器安装。",
        askAiExample = "帮我在手机里写一个轻量独立小 APP，打包好发安装审查卡给我",
        navDestinationId = "tool_workspace",
        keywords = listOf("写app", "做app", "打包apk", "轻量apk", "独立应用", "安装卡", "workspace_apk"),
    ),
    OrbisCapabilityAtlasItem(
        id = "atlas_schedule_health",
        category = OrbisCapabilityAtlasCategory.PRODUCTIVITY,
        title = "本机课表、学习机与健康记录",
        plainSummary = "管理每日课表、一起刷题复习、查看同步的健康数据与作息趋势。",
        askAiExample = "帮我看看今天课表或最近健康记录",
        navDestinationId = "tool_schedule",
        keywords = listOf("课表", "学习机", "刷题", "健康", "小米健康"),
    ),
    OrbisCapabilityAtlasItem(
        id = "atlas_connections",
        category = OrbisCapabilityAtlasCategory.PRODUCTIVITY,
        title = "模型连接、AI 自检与 MCP 扩展",
        plainSummary = "管理多家模型服务商与外部 MCP；遇到设置或报错，直接问 AI 就能自检并弹出一键修复卡片。",
        askAiExample = "帮我自检一下当前配置，哪里没开就发卡片给我点",
        navDestinationId = "setting_provider",
        keywords = listOf("模型", "api", "mcp", "自检", "连接", "设置"),
    ),
)

internal fun filterOrbisCapabilityAtlas(
    entries: List<OrbisCapabilityAtlasItem>,
    category: OrbisCapabilityAtlasCategory,
    query: String,
): List<OrbisCapabilityAtlasItem> {
    val q = query.trim().lowercase()
    return entries.filter { item ->
        val catOk = category == OrbisCapabilityAtlasCategory.ALL || item.category == category
        if (!catOk) return@filter false
        if (q.isEmpty()) return@filter true
        val terms = q.split(Regex("\\s+")).filter { it.isNotBlank() }
        val haystack = buildString {
            append(item.title).append(' ')
            append(item.plainSummary).append(' ')
            append(item.askAiExample).append(' ')
            append(item.keywords.joinToString(" "))
        }.lowercase()
        terms.all { it in haystack }
    }
}

@Composable
internal fun OrbisCapabilityAtlasPage(
    ownerAssistantId: String? = null,
    conversationId: String? = null,
) {
    val colors = OrbisTheme.colors
    val settings = LocalSettings.current
    val navController = LocalNavController.current
    val context = LocalContext.current
    val openHome = LocalOpenOrbisHome.current
    val returnToChat = LocalReturnToOrbisChat.current

    var selectedCategory by remember { mutableStateOf(OrbisCapabilityAtlasCategory.ALL) }
    var searchQuery by remember { mutableStateOf("") }

    val allEntries = remember { orbisCapabilityAtlasEntries() }
    val filtered = remember(allEntries, selectedCategory, searchQuery) {
        filterOrbisCapabilityAtlas(allEntries, selectedCategory, searchQuery)
    }
    val navCatalog = remember(settings, ownerAssistantId, conversationId) {
        buildOrbisNavigationCatalog(
            settings = settings,
            ownerAssistantId = ownerAssistantId,
            conversationId = conversationId,
            consultationVisible = false,
        ).associateBy { it.id }
    }

    fun openDestination(destId: String) {
        when (val dest = navCatalog[destId]?.destination) {
            null -> Unit
            OrbisNavigationDestination.ReturnToChat -> returnToChat()
            OrbisNavigationDestination.OpenOrbisHome -> openHome()
            is OrbisNavigationDestination.Route -> navController.navigate(dest.screen)
            is OrbisNavigationDestination.CharacterActivity -> {
                me.rerere.rikkahub.ui.activity.OrbisCharacterActivity.launch(context, dest.assistantId)
            }
        }
    }

    OrbisPageSurface {
        Scaffold(
            containerColor = Color.Transparent,
            contentColor = colors.ink,
            topBar = {
                OrbisPageHeader(
                    title = "Orbis 能力图鉴",
                    subtitle = "不用背功能名，想玩什么点开或直接告诉 AI",
                    avatar = { Icon(HugeIcons.BookOpen01, contentDescription = null) },
                    navigationIcon = { BackButton() },
                    modifier = Modifier.statusBarsPadding(),
                )
            },
        ) { padding ->
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .testTag("orbis-capability-atlas-list"),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item(key = "atlas-intro") {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = colors.tintedPanel.copy(alpha = 0.88f),
                        border = BorderStroke(1.dp, colors.border.copy(alpha = 0.65f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "不知道怎么配置？直接跟 AI 说就行",
                                color = colors.ink,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "这里列出的能力都是 Orbis 原生自带的，不需要到处找外部 MCP。你只要告诉 AI 你想做什么，AI 就会把一键开关卡或配置卡直接发到聊天里，点一下就能用。",
                                color = colors.mutedInk,
                                fontSize = 12.sp,
                                lineHeight = 18.sp,
                            )
                        }
                    }
                }

                item(key = "atlas-search") {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        singleLine = true,
                        leadingIcon = { Icon(HugeIcons.Search01, contentDescription = null, modifier = Modifier.size(18.dp)) },
                        placeholder = { Text("搜一搜：锁应用、看屏幕、换字体、五子棋、闹钟…", fontSize = 13.sp) },
                        shape = RoundedCornerShape(14.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = colors.indigo,
                            unfocusedBorderColor = colors.border,
                            focusedContainerColor = colors.panel.copy(alpha = 0.9f),
                            unfocusedContainerColor = colors.panel.copy(alpha = 0.82f),
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("orbis-capability-atlas-search"),
                    )
                }

                item(key = "atlas-chips") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OrbisCapabilityAtlasCategory.entries.forEach { cat ->
                            val isSelected = selectedCategory == cat
                            FilterChip(
                                selected = isSelected,
                                onClick = { selectedCategory = cat },
                                label = {
                                    Text(
                                        text = cat.label,
                                        fontSize = 12.sp,
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                    )
                                },
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = colors.panel.copy(alpha = 0.92f),
                                    labelColor = colors.ink,
                                    selectedContainerColor = colors.indigo,
                                    selectedLabelColor = Color.White,
                                    selectedLeadingIconColor = Color.White,
                                ),
                                border = FilterChipDefaults.filterChipBorder(
                                    enabled = true,
                                    selected = isSelected,
                                    borderColor = colors.border.copy(alpha = 0.85f),
                                    selectedBorderColor = colors.indigo,
                                    borderWidth = 1.dp,
                                ),
                            )
                        }
                    }
                }

                if (filtered.isEmpty()) {
                    item(key = "atlas-empty") {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = colors.panel.copy(alpha = 0.9f),
                            border = BorderStroke(1.dp, colors.border.copy(alpha = 0.6f)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = "没找到匹配项，试试换个更短的词，或者点「全部」浏览。",
                                color = colors.mutedInk,
                                fontSize = 13.sp,
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                    }
                } else {
                    items(filtered, key = { it.id }) { item ->
                        val navEntry = navCatalog[item.navDestinationId]
                        val canOpen = navEntry?.destination != null
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = colors.panel.copy(alpha = 0.94f),
                            border = BorderStroke(1.dp, colors.border.copy(alpha = 0.72f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("atlas-item-${item.id}"),
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(7.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = item.title,
                                        color = colors.ink,
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = colors.indigo.copy(alpha = 0.12f),
                                    ) {
                                        Text(
                                            text = item.category.label,
                                            color = colors.indigo,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Medium,
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                                Text(
                                    text = item.plainSummary,
                                    color = colors.mutedInk,
                                    fontSize = 12.5.sp,
                                    lineHeight = 18.sp,
                                )
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = colors.tintedPanel.copy(alpha = 0.75f),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        text = "可以对 AI 说：「${item.askAiExample}」",
                                        color = colors.ink.copy(alpha = 0.88f),
                                        fontSize = 12.sp,
                                        lineHeight = 17.sp,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                    )
                                }
                                if (canOpen) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End,
                                    ) {
                                        TextButton(
                                            onClick = { openDestination(item.navDestinationId) },
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        ) {
                                            Text("直达入口", color = colors.indigo, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                            Spacer(Modifier.width(3.dp))
                                            Icon(
                                                HugeIcons.ArrowRight01,
                                                contentDescription = null,
                                                tint = colors.indigo,
                                                modifier = Modifier.size(14.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                item(key = "atlas-spacer") {
                    Spacer(Modifier.height(16.dp))
                }
            }
        }
    }
}
