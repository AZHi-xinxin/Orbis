package me.rerere.rikkahub.ui.pages.orbis

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lover.connect.BridgeSection
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.BookOpen01
import me.rerere.hugeicons.stroke.Brain02
import me.rerere.hugeicons.stroke.Calendar03
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.ChartColumn
import me.rerere.hugeicons.stroke.Code
import me.rerere.hugeicons.stroke.Colors
import me.rerere.hugeicons.stroke.Command
import me.rerere.hugeicons.stroke.Connect
import me.rerere.hugeicons.stroke.DatabaseRestore
import me.rerere.hugeicons.stroke.Download01
import me.rerere.hugeicons.stroke.Favourite
import me.rerere.hugeicons.stroke.FileView
import me.rerere.hugeicons.stroke.Files02
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.GlobalSearch
import me.rerere.hugeicons.stroke.Home01
import me.rerere.hugeicons.stroke.Idea01
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.Internet
import me.rerere.hugeicons.stroke.McpServer
import me.rerere.hugeicons.stroke.Message01
import me.rerere.hugeicons.stroke.Mic01
import me.rerere.hugeicons.stroke.MusicNote03
import me.rerere.hugeicons.stroke.Notification01
import me.rerere.hugeicons.stroke.Package
import me.rerere.hugeicons.stroke.PaintBoard
import me.rerere.hugeicons.stroke.Puzzle
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.SecurityCheck
import me.rerere.hugeicons.stroke.Settings01
import me.rerere.hugeicons.stroke.SmartPhone01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.Time02
import me.rerere.hugeicons.stroke.TransactionHistory
import me.rerere.hugeicons.stroke.Translate
import me.rerere.hugeicons.stroke.UserGroup
import me.rerere.hugeicons.stroke.VolumeHigh
import me.rerere.hugeicons.stroke.Wrench01
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.orbis.cloudtools.CloudToolFamily

internal sealed interface OrbisNavigationDestination {
    data object ReturnToChat : OrbisNavigationDestination
    data object OpenOrbisHome : OrbisNavigationDestination
    data class Route(val screen: Screen) : OrbisNavigationDestination
    data class CharacterActivity(val assistantId: String) : OrbisNavigationDestination
}

internal enum class OrbisNavigationCategory(val label: String) {
    CORE("北斗主入口"),
    APPEARANCE("美化与外观"),
    SETTINGS("系统设置"),
    TOOLS("工具与娱乐"),
    PHONE("后台与权限"),
    ASSISTANT("当前助手"),
}

internal enum class OrbisNavigationIcon {
    CHAT,
    HOME,
    GROUPS,
    SPARKLES,
    COMMAND,
    SECURITY,
    SETTINGS,
    PAINT,
    COLORS,
    CONNECT,
    MCP,
    WRENCH,
    BRAIN,
    CODE,
    BOOK,
    PUZZLE,
    FOLDER,
    FILES,
    IMAGE,
    MUSIC,
    HEART,
    CALENDAR,
    PACKAGE,
    MIC,
    VOLUME,
    BACKUP,
    LOG,
    DOWNLOAD,
    SEARCH,
    INTERNET,
    NOTIFICATION,
    INFO,
    PHONE,
    TIME,
    TRANSLATE,
    STATS,
    HISTORY,
}

internal data class OrbisNavigationSearchItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val category: OrbisNavigationCategory,
    val breadcrumb: String,
    val keywords: List<String>,
    val icon: OrbisNavigationIcon,
    val destination: OrbisNavigationDestination?,
    val unavailableReason: String? = null,
    val quickPick: Boolean = false,
)

internal fun orbisToolTargetRoute(
    toolId: String,
    ownerAssistantId: String?,
    conversationId: String?,
): Screen = if (ownerAssistantId == null && conversationId == null) {
    Screen.OrbisToolTarget(toolId)
} else {
    Screen.OrbisToolTarget(toolId, ownerAssistantId.orEmpty(), conversationId.orEmpty())
}

internal fun orbisSettingTargetRoute(
    target: String,
    ownerAssistantId: String?,
    conversationId: String?,
): Screen = Screen.OrbisSettingTarget(
    target = target,
    ownerAssistantId = ownerAssistantId,
    conversationId = conversationId,
)

/**
 * Complete catalog of navigable Orbis tools, settings, permissions and assistant pages.
 * Respects explicit assistant/conversation ownership without ever falling back to another assistant.
 */
internal fun buildOrbisNavigationCatalog(
    settings: Settings,
    ownerAssistantId: String? = null,
    conversationId: String? = null,
    consultationVisible: Boolean = false,
): List<OrbisNavigationSearchItem> {
    val settingsAssistant = orbisSettingsAssistant(settings, ownerAssistantId)
    val settingsAssistantId = settingsAssistant?.id?.toString()
    val toolsScope = orbisToolsScope(settings, ownerAssistantId, conversationId)
    val toolsOwner = toolsScope?.assistant
    val toolsOwnerId = toolsOwner?.id?.toString()
    val assistantUnavailable = when {
        settings.init -> "正在读取助手配置"
        ownerAssistantId != null -> "当前助手配置不可用"
        else -> "请先选择或创建 AI 配置"
    }
    val toolUnavailable = when {
        settings.init -> "正在读取助手配置"
        ownerAssistantId != null || conversationId != null -> "原会话助手入口不可用"
        else -> "请先选择或创建 AI 配置"
    }
    val assistantLabel = settingsAssistant?.name?.ifBlank { "当前助手" } ?: "当前助手"

    fun toolTarget(id: String, requiresAssistant: Boolean = true): OrbisNavigationDestination? =
        if (!requiresAssistant || toolsOwner != null) {
            OrbisNavigationDestination.Route(orbisToolTargetRoute(id, ownerAssistantId, conversationId))
        } else null

    fun settingTarget(target: String): OrbisNavigationDestination =
        OrbisNavigationDestination.Route(orbisSettingTargetRoute(target, ownerAssistantId, conversationId))

    fun assistantRoute(build: (String) -> Screen): OrbisNavigationDestination? =
        settingsAssistantId?.let { OrbisNavigationDestination.Route(build(it)) }

    val items = mutableListOf<OrbisNavigationSearchItem>()

    // 1. 北斗主入口
    items += OrbisNavigationSearchItem(
        id = "core_chat",
        title = "聊天",
        subtitle = "返回当前会话",
        category = OrbisNavigationCategory.CORE,
        breadcrumb = "北斗导航",
        keywords = listOf("返回聊天", "当前会话", "对话", "chat"),
        icon = OrbisNavigationIcon.CHAT,
        destination = OrbisNavigationDestination.ReturnToChat,
    )
    items += OrbisNavigationSearchItem(
        id = "core_orbis_home",
        title = "Orbis 主页",
        subtitle = "本地后花园 / 自建原站",
        category = OrbisNavigationCategory.CORE,
        breadcrumb = "北斗导航",
        keywords = listOf("orbis", "后花园", "日历", "原站", "首页", "主页", "花园"),
        icon = OrbisNavigationIcon.HOME,
        destination = OrbisNavigationDestination.OpenOrbisHome,
    )
    items += OrbisNavigationSearchItem(
        id = "core_groups",
        title = "群聊入口",
        subtitle = "AI 群聊 · 可选 TechHub",
        category = OrbisNavigationCategory.CORE,
        breadcrumb = "北斗导航",
        keywords = listOf("群聊", "讨论组", "多人"),
        icon = OrbisNavigationIcon.GROUPS,
        destination = OrbisNavigationDestination.Route(Screen.OrbisGroups),
    )
    items += OrbisNavigationSearchItem(
        id = "core_ai_groups",
        title = "AI 群聊",
        subtitle = "多位 AI 同场交流",
        category = OrbisNavigationCategory.CORE,
        breadcrumb = "北斗导航 · 群聊",
        keywords = listOf("ai群聊", "多助手群聊", "ai groups"),
        icon = OrbisNavigationIcon.GROUPS,
        destination = OrbisNavigationDestination.Route(Screen.OrbisAiGroups),
    )
    items += OrbisNavigationSearchItem(
        id = "core_techhub",
        title = "TechHub 讨论组",
        subtitle = "外部技术协作群聊通道",
        category = OrbisNavigationCategory.CORE,
        breadcrumb = "北斗导航 · 群聊",
        keywords = listOf("techhub", "th", "门铃", "协作群", "技术群"),
        icon = OrbisNavigationIcon.GROUPS,
        destination = OrbisNavigationDestination.Route(Screen.OrbisTechHub),
    )
    items += OrbisNavigationSearchItem(
        id = "core_memory_atlas",
        title = "记忆星图",
        subtitle = "本机与 ST · 只读元信息",
        category = OrbisNavigationCategory.CORE,
        breadcrumb = "北斗导航",
        keywords = listOf("星图", "星盘", "st", "记忆", "元信息", "atlas"),
        icon = OrbisNavigationIcon.SPARKLES,
        destination = OrbisNavigationDestination.Route(Screen.OrbisMemoryAtlas),
    )
    items += OrbisNavigationSearchItem(
        id = "core_tools",
        title = "工具与娱乐",
        subtitle = "工作区、文件与本地工具总览",
        category = OrbisNavigationCategory.CORE,
        breadcrumb = "北斗导航",
        keywords = listOf("工具娱乐", "工具箱", "全部工具", "桌面", "tools"),
        icon = OrbisNavigationIcon.COMMAND,
        destination = OrbisNavigationDestination.Route(orbisToolsRoute(ownerAssistantId, conversationId)),
    )
    items += OrbisNavigationSearchItem(
        id = "core_permissions",
        title = "后台与权限",
        subtitle = "哨兵、工具主动性与手机设备能力",
        category = OrbisNavigationCategory.CORE,
        breadcrumb = "北斗导航",
        keywords = listOf("手机与陪伴", "权限", "后台", "工具主动性", "原生陪伴工具", "lc"),
        icon = OrbisNavigationIcon.SECURITY,
        destination = OrbisNavigationDestination.Route(Screen.OrbisPhone),
    )
    items += OrbisNavigationSearchItem(
        id = "core_settings",
        title = "系统设置",
        subtitle = "模型、MCP、声音与数据总览",
        category = OrbisNavigationCategory.CORE,
        breadcrumb = "北斗导航",
        keywords = listOf("设置", "全局设置", "settings"),
        icon = OrbisNavigationIcon.SETTINGS,
        destination = OrbisNavigationDestination.Route(Screen.Setting),
    )
    items += OrbisNavigationSearchItem(
        id = "capability_atlas",
        title = "Orbis 能力图鉴",
        subtitle = "按场景一页看懂 Orbis 全部玩法，不用背工具名",
        category = OrbisNavigationCategory.CORE,
        breadcrumb = "北斗导航",
        keywords = listOf(
            "能力图鉴", "功能图鉴", "功能大全", "都有什么功能", "能做什么", "都能干嘛",
            "新手引导", "玩法", "说明书", "图鉴", "capability", "atlas",
        ),
        icon = OrbisNavigationIcon.BOOK,
        destination = OrbisNavigationDestination.Route(
            Screen.OrbisCapabilityAtlas(ownerAssistantId, conversationId)
        ),
        quickPick = true,
    )
    if (consultationVisible) {
        items += OrbisNavigationSearchItem(
            id = "core_consultation",
            title = "咨询室",
            subtitle = "偷听角 · 独立人类授权",
            category = OrbisNavigationCategory.CORE,
            breadcrumb = "北斗导航",
            keywords = listOf("咨询室", "偷听角", "consultation"),
            icon = OrbisNavigationIcon.CHAT,
            destination = OrbisNavigationDestination.Route(Screen.OrbisConsultation),
        )
    }

    // 2. 美化与外观
    items += OrbisNavigationSearchItem(
        id = "appearance_diy",
        title = "自定义美化",
        subtitle = "背景、气泡、字体、头像、昵称与主题包",
        category = OrbisNavigationCategory.APPEARANCE,
        breadcrumb = "美化与外观",
        keywords = listOf(
            "外观", "diy", "美化", "聊天背景", "背景图", "气泡", "气泡款式", "气泡透明度",
            "长按气泡", "将气泡功能改为长按", "气泡长按", "隐藏气泡图标", "气泡菜单",
            "思考收起", "工具收起", "精简思考", "将思考与工具收起为单行", "单行思考",
            "折叠框", "折叠框透明度", "头像框", "动态头像框", "头像挂件",
            "字体", "星光", "动效", "头像", "昵称", "称呼", "系统注入称呼", "主题包",
            "输入框底色", "顶部导航底色", "深色模式", "夜间模式", "ds主题",
        ),
        icon = OrbisNavigationIcon.PAINT,
        destination = OrbisNavigationDestination.Route(Screen.OrbisAppearance(settingsAssistantId ?: ownerAssistantId)),
        quickPick = true,
    )
    items += OrbisNavigationSearchItem(
        id = "appearance_avatar",
        title = "头像与允许 AI 换头像开关",
        subtitle = "更换头像、一键开启「允许 AI 换头像」开关或撤回上一头像",
        category = OrbisNavigationCategory.APPEARANCE,
        breadcrumb = "美化与外观 · 头像",
        keywords = listOf(
            "换头像", "允许ai换头像", "允许 ai 换头像", "换头像开关", "头像开关",
            "ai换头像", "允许更换头像", "ai头像", "我的头像", "专属人类头像", "撤回头像",
            "头像大小", "放大头像", "缩小头像", "头像尺寸", "avatar",
        ),
        icon = OrbisNavigationIcon.PAINT,
        destination = OrbisNavigationDestination.Route(
            Screen.OrbisAppearance(settingsAssistantId ?: ownerAssistantId, initialSection = "avatar")
        ),
        quickPick = true,
    )
    items += OrbisNavigationSearchItem(
        id = "appearance_theme_store",
        title = "主题包与动效装扮",
        subtitle = "切换、导入或逛市场下载主题包（$assistantLabel）",
        category = OrbisNavigationCategory.APPEARANCE,
        breadcrumb = "美化与外观 · 主题包",
        keywords = listOf("主题包", "主题商店", "主题市场", "导入主题", "皮肤", "换皮肤", "动效主题", "theme package"),
        icon = OrbisNavigationIcon.COLORS,
        destination = OrbisNavigationDestination.Route(
            Screen.OrbisAppearance(settingsAssistantId ?: ownerAssistantId, initialSection = "theme")
        ),
    )
    items += OrbisNavigationSearchItem(
        id = "appearance_avatar_frame",
        title = "动态头像框与挂件",
        subtitle = "配置 AI 与我的专属头像框和动态特效",
        category = OrbisNavigationCategory.APPEARANCE,
        breadcrumb = "美化与外观 · 头像框",
        keywords = listOf("头像框", "动态头像框", "头像挂件", "边框", "avatar frame"),
        icon = OrbisNavigationIcon.SPARKLES,
        destination = OrbisNavigationDestination.Route(
            Screen.OrbisAppearance(settingsAssistantId ?: ownerAssistantId, initialSection = "frames")
        ),
    )
    items += OrbisNavigationSearchItem(
        id = "appearance_bubbles",
        title = "气泡款式与思考折叠框样式",
        subtitle = "调整气泡款式、无边框折叠条、长按菜单与语音转文字外观",
        category = OrbisNavigationCategory.APPEARANCE,
        breadcrumb = "美化与外观 · 气泡与折叠条",
        keywords = listOf("气泡款式", "气泡样式", "无边框思考", "折叠框风格", "语音转文字样式", "语音字幕字号", "bubbles"),
        icon = OrbisNavigationIcon.PAINT,
        destination = OrbisNavigationDestination.Route(
            Screen.OrbisAppearance(settingsAssistantId ?: ownerAssistantId, initialSection = "bubbles")
        ),
    )
    items += OrbisNavigationSearchItem(
        id = "appearance_theme_palette",
        title = "经典主题配色",
        subtitle = "预设主题色与导入导出主题配置",
        category = OrbisNavigationCategory.APPEARANCE,
        breadcrumb = "美化与外观 · 高级",
        keywords = listOf("主题配色", "颜色", "色板", "预设主题", "theme"),
        icon = OrbisNavigationIcon.COLORS,
        destination = OrbisNavigationDestination.Route(Screen.SettingTheme),
    )
    items += OrbisNavigationSearchItem(
        id = "appearance_typography_and_reasoning_style",
        title = "字号、字体与思考链配色",
        subtitle = "正文、思考链与语音字幕字号比例、聊天文字颜色与深浅",
        category = OrbisNavigationCategory.APPEARANCE,
        breadcrumb = "美化与外观 · 外观高级",
        keywords = listOf(
            "字号", "字体大小", "文字颜色", "字体亮度", "思考链字号", "思考链字体",
            "思考链颜色", "思考链深浅", "思考链透明度", "语音字幕", "语音条字号", "界面偏好", "显示细节",
        ),
        icon = OrbisNavigationIcon.COLORS,
        destination = OrbisNavigationDestination.Route(Screen.SettingPreferencesUI),
    )

    // 3. 系统设置与所有子页面 / 弹窗
    items += OrbisNavigationSearchItem(
        id = "setting_provider",
        title = "自定义连接与模型",
        subtitle = "管理接口地址、API Key、提供商与模型列表",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置 · 模型与连接",
        keywords = listOf("api", "apikey", "key", "密钥", "接口", "提供商", "供应商", "模型", "添加模型", "中转", "deepseek", "openai", "claude", "gemini", "provider"),
        icon = OrbisNavigationIcon.CONNECT,
        destination = OrbisNavigationDestination.Route(Screen.SettingProvider),
        quickPick = true,
    )
    items += OrbisNavigationSearchItem(
        id = "setting_model_connection",
        title = "模型与连接",
        subtitle = "切换当前 AI 模型、网关模型与主动决策模型",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置",
        keywords = listOf("切换模型", "聊天模型", "网关模型", "主动决策", "chatgpt", "选择模型"),
        icon = OrbisNavigationIcon.SETTINGS,
        destination = settingTarget(OrbisSettingsTarget.CONNECTION),
    )
    items += OrbisNavigationSearchItem(
        id = "setting_connections_hub",
        title = "连接管理",
        subtitle = "ST 星盘 · TechHub · 咨询室连接配置",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置 · 连接管理",
        keywords = listOf("st", "stillerbrain", "星盘", "st连接", "techhub连接", "咨询室连接", "远程服务"),
        icon = OrbisNavigationIcon.CONNECT,
        destination = settingTarget(OrbisSettingsTarget.CONNECTIONS),
    )
    items += OrbisNavigationSearchItem(
        id = "setting_mcp_manage",
        title = "MCP 服务管理",
        subtitle = "添加、导入与管理全局 MCP 服务与授权",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置 · MCP 与工具",
        keywords = listOf("mcp", "添加mcp", "导入mcp", "mcp服务器", "mcp工具"),
        icon = OrbisNavigationIcon.MCP,
        destination = OrbisNavigationDestination.Route(Screen.SettingMcp),
        quickPick = true,
    )
    items += OrbisNavigationSearchItem(
        id = "setting_mcp_overview",
        title = "MCP 与工具总览",
        subtitle = "查看 MCP 服务连接状态与当前 AI 选用",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置",
        keywords = listOf("mcp状态", "mcp总览", "服务状态"),
        icon = OrbisNavigationIcon.MCP,
        destination = settingTarget(OrbisSettingsTarget.MCP),
    )
    items += OrbisNavigationSearchItem(
        id = "setting_cloud_credentials",
        title = "云端工具授权",
        subtitle = "配置远端服务授权凭据（可选）",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置 · MCP 与工具",
        keywords = listOf("云端授权", "云工具", "凭据", "凭证", "cloud tools"),
        icon = OrbisNavigationIcon.CONNECT,
        destination = OrbisNavigationDestination.Route(Screen.OrbisCloudToolCredentials),
    )
    items += OrbisNavigationSearchItem(
        id = "setting_soup_dm",
        title = "独立 DM API",
        subtitle = "海龟汤主持专用接口配置",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置 · MCP 与工具",
        keywords = listOf("dm", "海龟汤主持", "主持人", "soup"),
        icon = OrbisNavigationIcon.WRENCH,
        destination = settingTarget(OrbisSettingsTarget.SOUP_DM),
    )
    items += OrbisNavigationSearchItem(
        id = "setting_chat_preferences",
        title = "聊天偏好",
        subtitle = "回车发送、排队发送、用量摘要、定位条、全局观测、建议回复与滚动",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置 · 聊天偏好",
        keywords = listOf(
            "偏好", "消息用量", "token", "回车发送", "排队", "排队发送", "回复中排队发送", "插话打断", "不打断",
            "消息定位条", "定位条靠左", "跟随新回复", "自动滚动",
            "加载提示", "背景模糊", "生成触感", "振动", "跳过裁剪", "长文转附件", "音量键滚动",
            "建议回复", "工具计时", "全局观测", "时间线", "ai知晓时间线", "启动时新建对话",
        ),
        icon = OrbisNavigationIcon.SETTINGS,
        destination = OrbisNavigationDestination.Route(Screen.SettingPreferencesGeneral),
        quickPick = true,
    )
    items += OrbisNavigationSearchItem(
        id = "pref_queue_send",
        title = "回复中排队发送",
        subtitle = "AI 回复中发新消息先排队等说完再发；关闭则立即插话打断（默认关闭）",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置 · 聊天偏好 · 回复中排队发送",
        keywords = listOf(
            "排队", "排队发送", "回复中排队发送", "队列发送", "等待发送", "不打断", "插话", "插话打断",
            "queue send", "queue while generating",
        ),
        icon = OrbisNavigationIcon.CHAT,
        destination = OrbisNavigationDestination.Route(Screen.SettingChatPreferencesTarget("queue_send")),
    )
    items += OrbisNavigationSearchItem(
        id = "pref_model_timeline",
        title = "AI 知晓时间线（模型时间线）",
        subtitle = "每轮告知本窗口可见上下文的模型使用区间（不含压缩前历史）",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置 · 聊天偏好 · 模型时间线",
        keywords = listOf("模型时间线", "ai知晓时间线", "时间线", "上下文模型区间", "model timeline"),
        icon = OrbisNavigationIcon.TIME,
        destination = OrbisNavigationDestination.Route(Screen.SettingChatPreferencesTarget("model_timeline")),
    )
    items += OrbisNavigationSearchItem(
        id = "pref_global_observation",
        title = "开启 AI 全局观测",
        subtitle = "每轮告知窗口、助手、模型与使用情况（记录重刷、删除数和时长）",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置 · 聊天偏好 · 全局观测",
        keywords = listOf("全局观测", "ai全局观测", "窗口使用时长", "重刷统计", "global observation"),
        icon = OrbisNavigationIcon.INFO,
        destination = OrbisNavigationDestination.Route(Screen.SettingChatPreferencesTarget("observation")),
    )
    items += OrbisNavigationSearchItem(
        id = "pref_tool_timing",
        title = "工具计时提示",
        subtitle = "工具完成后向 AI 提供调用用时、本轮经过时间和回执时间",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置 · 聊天偏好 · 工具计时",
        keywords = listOf("工具计时", "调用用时", "回执时间", "tool timing"),
        icon = OrbisNavigationIcon.TIME,
        destination = OrbisNavigationDestination.Route(Screen.SettingChatPreferencesTarget("tool_timing")),
    )
    items += OrbisNavigationSearchItem(
        id = "pref_ai_suggestions",
        title = "AI 建议回复开关",
        subtitle = "控制聊天底部预制建议回复的显示与自动生成",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置 · 聊天偏好 · 建议回复",
        keywords = listOf("建议回复", "预制回复", "快捷建议", "ai suggestions"),
        icon = OrbisNavigationIcon.CHAT,
        destination = OrbisNavigationDestination.Route(Screen.SettingChatPreferencesTarget("suggestions")),
    )
    items += OrbisNavigationSearchItem(
        id = "setting_thinking_translation",
        title = "思考翻译",
        subtitle = "思考链翻译小图标、目标语言与自动翻译",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置 · 聊天偏好",
        keywords = listOf("翻译思考", "思考链翻译", "自动翻译", "小图标", "reasoning translation"),
        icon = OrbisNavigationIcon.TRANSLATE,
        destination = settingTarget(OrbisSettingsTarget.THINKING_TRANSLATION),
    )
    items += OrbisNavigationSearchItem(
        id = "setting_voice_wake",
        title = "语音唤醒",
        subtitle = "设置唤醒词、绑定会话窗口与后台锁屏唤醒",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置 · 语音与朗读",
        keywords = listOf("唤醒词", "叫醒", "锁屏唤醒", "后台唤醒", "热词唤醒", "voice wake"),
        icon = OrbisNavigationIcon.MIC,
        destination = settingTarget(OrbisSettingsTarget.VOICE_WAKE),
        quickPick = true,
    )
    items += OrbisNavigationSearchItem(
        id = "setting_speech_rules",
        title = "语音与朗读规则",
        subtitle = "播放语速、自动朗读、仅读引号与跳过括号",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置",
        keywords = listOf("朗读", "语速", "自动朗读", "仅朗读引号", "跳过括号", "声音规则", "tts规则"),
        icon = OrbisNavigationIcon.VOLUME,
        destination = settingTarget(OrbisSettingsTarget.SPEECH),
    )
    items += OrbisNavigationSearchItem(
        id = "setting_speech_providers",
        title = "语音服务与音色",
        subtitle = "配置 TTS 朗读服务、音色、ASR 语音识别与热词纠偏",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置 · 语音与朗读",
        keywords = listOf("tts", "asr", "音色", "语音识别", "热词纠偏", "语音合成", "朗读服务", "语音通话"),
        icon = OrbisNavigationIcon.MIC,
        destination = OrbisNavigationDestination.Route(Screen.SettingSpeech),
    )
    items += OrbisNavigationSearchItem(
        id = "setting_backup",
        title = "备份与恢复",
        subtitle = "导出导入本机数据、WebDAV、S3、自动备份与 DeepSeek 导入",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置 · 本地数据与诊断",
        keywords = listOf("备份", "恢复", "导出", "导入", "webdav", "s3", "自动备份", "deepseek导入", "会话救援", "迁移", "zip"),
        icon = OrbisNavigationIcon.BACKUP,
        destination = OrbisNavigationDestination.Route(Screen.Backup),
        quickPick = true,
    )
    items += OrbisNavigationSearchItem(
        id = "setting_favorite",
        title = "收藏夹",
        subtitle = "查看已收藏的正文与思考快照",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置 · 本地数据与诊断",
        keywords = listOf("收藏", "思考快照", "书签", "favorite"),
        icon = OrbisNavigationIcon.HEART,
        destination = OrbisNavigationDestination.Route(Screen.Favorite),
    )
    items += OrbisNavigationSearchItem(
        id = "setting_log",
        title = "请求日志",
        subtitle = "查看 API 请求与响应诊断记录",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置 · 本地数据与诊断",
        keywords = listOf("日志", "报错", "诊断", "抓包", "请求记录", "debug", "log"),
        icon = OrbisNavigationIcon.LOG,
        destination = OrbisNavigationDestination.Route(Screen.Log),
    )
    items += OrbisNavigationSearchItem(
        id = "setting_version_update",
        title = "版本更新与回退",
        subtitle = "检查 Orbis 与 StillerBrain (ST) 最新版本及更新说明",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置",
        keywords = listOf("更新", "检查更新", "升级", "版本", "st版本", "st更新", "回退", "安装包", "update"),
        icon = OrbisNavigationIcon.DOWNLOAD,
        destination = settingTarget(OrbisSettingsTarget.VERSION_UPDATE),
    )
    items += OrbisNavigationSearchItem(
        id = "setting_default_models",
        title = "默认模型与提示词",
        subtitle = "标题生成、翻译、压缩等各项功能的默认模型与提示词",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置 · 高级连接与通知",
        keywords = listOf("默认模型", "标题模型", "翻译模型", "压缩模型", "总结提示词", "模型提示词"),
        icon = OrbisNavigationIcon.SETTINGS,
        destination = OrbisNavigationDestination.Route(Screen.SettingModels),
    )
    items += OrbisNavigationSearchItem(
        id = "setting_web_search",
        title = "网络搜索",
        subtitle = "配置联网搜索提供商与选项",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置 · 高级连接与通知",
        keywords = listOf("联网搜索", "搜索引擎", "tavily", "exa", "bing", "google", "search"),
        icon = OrbisNavigationIcon.SEARCH,
        destination = OrbisNavigationDestination.Route(Screen.SettingSearch),
    )
    items += OrbisNavigationSearchItem(
        id = "setting_web_server",
        title = "网页端连接",
        subtitle = "网页服务、端口与局域网访问配置",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置 · 高级连接与通知",
        keywords = listOf("网页端", "端口", "局域网", "web服务"),
        icon = OrbisNavigationIcon.INTERNET,
        destination = OrbisNavigationDestination.Route(Screen.SettingWeb),
    )
    items += OrbisNavigationSearchItem(
        id = "setting_network",
        title = "网络偏好",
        subtitle = "代理、超时与连接请求网络设置",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置 · 高级连接与通知",
        keywords = listOf("代理", "proxy", "网络", "超时", "http", "socks"),
        icon = OrbisNavigationIcon.INTERNET,
        destination = OrbisNavigationDestination.Route(Screen.SettingPreferencesNetwork),
    )
    items += OrbisNavigationSearchItem(
        id = "setting_notification",
        title = "通知与后台悬浮窗",
        subtitle = "回复生成完成通知、后台 AI 头像悬浮球、快速回复与排队发送",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置 · 高级连接与通知",
        keywords = listOf("通知", "推送", "提醒", "通知栏", "悬浮窗", "浮窗", "悬浮球", "悬浮球头像", "悬浮球图片", "快速回复", "排队发送", "回复中排队发送", "桌面头像", "notification", "floating"),
        icon = OrbisNavigationIcon.NOTIFICATION,
        destination = OrbisNavigationDestination.Route(Screen.SettingPreferencesNotification),
    )
    items += OrbisNavigationSearchItem(
        id = "setting_donate",
        title = "赞助与发电致谢",
        subtitle = "爱发电支持 Orbis 后续开发与查看赞助用户列表",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置 · 高级连接与通知",
        keywords = listOf("赞助", "爱发电", "发电", "发电用户", "赞助列表", "打赏", "支持开发者", "donate", "sponsor", "afdian"),
        icon = OrbisNavigationIcon.HEART,
        destination = OrbisNavigationDestination.Route(Screen.SettingDonate),
    )
    items += OrbisNavigationSearchItem(
        id = "setting_about",
        title = "关于与开源许可",
        subtitle = "版本信息、QQ 交流群与第三方许可证",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "系统设置 · 高级连接与通知",
        keywords = listOf("关于", "qq群", "交流群", "开源", "许可", "版本号", "about"),
        icon = OrbisNavigationIcon.INFO,
        destination = OrbisNavigationDestination.Route(Screen.SettingAbout),
    )
    items += OrbisNavigationSearchItem(
        id = "setting_message_search",
        title = "搜索聊天记录",
        subtitle = "按关键词检索全部会话中的历史消息",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "会话与数据",
        keywords = listOf("查聊天记录", "消息搜索", "搜消息", "全文搜索"),
        icon = OrbisNavigationIcon.SEARCH,
        destination = OrbisNavigationDestination.Route(Screen.MessageSearch),
    )
    items += OrbisNavigationSearchItem(
        id = "setting_history",
        title = "历史会话",
        subtitle = "浏览与管理所有历史对话窗口",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "会话与数据",
        keywords = listOf("会话列表", "全部对话", "历史记录", "history"),
        icon = OrbisNavigationIcon.HISTORY,
        destination = OrbisNavigationDestination.Route(Screen.History),
    )
    items += OrbisNavigationSearchItem(
        id = "setting_stats",
        title = "用量统计",
        subtitle = "查看 Token 消耗与模型使用统计图表",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "会话与数据",
        keywords = listOf("统计", "token统计", "费用", "用量", "stats"),
        icon = OrbisNavigationIcon.STATS,
        destination = OrbisNavigationDestination.Route(Screen.Stats),
    )
    items += OrbisNavigationSearchItem(
        id = "setting_translator",
        title = "翻译工具",
        subtitle = "独立文本翻译页面",
        category = OrbisNavigationCategory.SETTINGS,
        breadcrumb = "实用工具",
        keywords = listOf("翻译", "中英互译", "translator"),
        icon = OrbisNavigationIcon.TRANSLATE,
        destination = OrbisNavigationDestination.Route(Screen.Translator),
    )

    // 4. 当前助手专属设置
    items += OrbisNavigationSearchItem(
        id = "assistant_ds_reasoning_filter",
        title = "DeepSeek 历史思考回传筛选",
        subtitle = "自动/手动置空脏思考、勾选规则、自定义关键词与预览（$assistantLabel）",
        category = OrbisNavigationCategory.ASSISTANT,
        breadcrumb = "当前助手 · 请求设置",
        keywords = listOf(
            "ds", "deepseek", "思考", "思考链", "思考筛选", "历史思考", "历史思考链", "注入历史思考", "思考链上下文", "置空", "过滤", "净化",
            "腹稿", "关键词", "手动排除", "reasoning", "cot",
        ),
        icon = OrbisNavigationIcon.CODE,
        destination = assistantRoute { Screen.AssistantRequest(it) },
        unavailableReason = assistantUnavailable,
        quickPick = true,
    )
    items += OrbisNavigationSearchItem(
        id = "assistant_request",
        title = "请求设置",
        subtitle = "自定义请求体、请求头与 DeepSeek 思考筛选（$assistantLabel）",
        category = OrbisNavigationCategory.ASSISTANT,
        breadcrumb = "当前助手 · 助手详情",
        keywords = listOf("自定义请求体", "custom body", "请求头", "headers", "参数", "request"),
        icon = OrbisNavigationIcon.CODE,
        destination = assistantRoute { Screen.AssistantRequest(it) },
        unavailableReason = assistantUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "assistant_history_reasoning_injection",
        title = "历史思考链注入后续常规上下文",
        subtitle = "中转站丢弃思考通道时的正文注入开关（$assistantLabel）",
        category = OrbisNavigationCategory.ASSISTANT,
        breadcrumb = "当前助手 · 请求设置 · 注入开关",
        keywords = listOf("历史思考链注入", "思考链注入上下文", "注入开关", "中转站思考注入", "history reasoning injection"),
        icon = OrbisNavigationIcon.CODE,
        destination = assistantRoute { Screen.AssistantRequest(it, initialSection = "history_reasoning_injection") },
        unavailableReason = assistantUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "assistant_tool_folding",
        title = "低频工具按需折叠（省 Token）",
        subtitle = "配置工具折叠、精简定义与固定直出列表（$assistantLabel）",
        category = OrbisNavigationCategory.ASSISTANT,
        breadcrumb = "当前助手 · 请求设置 · 工具折叠",
        keywords = listOf("工具折叠", "按需折叠", "省token", "全部精简", "tool folding"),
        icon = OrbisNavigationIcon.WRENCH,
        destination = assistantRoute { Screen.AssistantRequest(it, initialSection = "tool_folding") },
        unavailableReason = assistantUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "assistant_profile",
        title = "身份与角色设定",
        subtitle = "修改名称、系统提示词、人设与角色高级选项（$assistantLabel）",
        category = OrbisNavigationCategory.ASSISTANT,
        breadcrumb = "当前助手 · 助手详情",
        keywords = listOf("人设", "系统提示词", "prompt", "角色", "改名", "身份", "背景设定"),
        icon = OrbisNavigationIcon.BRAIN,
        destination = assistantRoute { Screen.OrbisAssistantProfile(it) },
        unavailableReason = assistantUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "assistant_local_tools",
        title = "本地能力与 AI 撤回",
        subtitle = "当前 AI 工具开关、日历读写与允许 AI 撤回消息（$assistantLabel）",
        category = OrbisNavigationCategory.ASSISTANT,
        breadcrumb = "当前助手 · 本地工具",
        keywords = listOf("本地能力", "本地工具", "撤回", "允许ai撤回", "ai撤回", "日历权限", "工具开关"),
        icon = OrbisNavigationIcon.BOOK,
        destination = assistantRoute { Screen.AssistantLocalTool(it) },
        unavailableReason = assistantUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "assistant_model_continuity",
        title = "模型信息连续性（换模型提示）",
        subtitle = "简短告知本轮选用模型及是否切换（$assistantLabel）",
        category = OrbisNavigationCategory.ASSISTANT,
        breadcrumb = "当前助手 · 本地工具 · 换模型提示",
        keywords = listOf("换模型提示", "模型信息连续性", "切模型提醒", "切换模型提示", "model continuity"),
        icon = OrbisNavigationIcon.SPARKLES,
        destination = assistantRoute { Screen.AssistantLocalTool(it, initialSection = "model_continuity") },
        unavailableReason = assistantUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "assistant_message_time",
        title = "每条消息的发送时间",
        subtitle = "为新的人类消息附带发送日期、时间与时区（$assistantLabel）",
        category = OrbisNavigationCategory.ASSISTANT,
        breadcrumb = "当前助手 · 本地工具 · 消息时间",
        keywords = listOf("消息时间", "发送时间", "每条消息的发送时间", "时间戳", "message time"),
        icon = OrbisNavigationIcon.TIME,
        destination = assistantRoute { Screen.AssistantLocalTool(it, initialSection = "message_time") },
        unavailableReason = assistantUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "assistant_human_thought_permission",
        title = "允许 AI 开启人类思考链",
        subtitle = "授权当前 AI 开启或关闭人类思考链输入栏（$assistantLabel）",
        category = OrbisNavigationCategory.ASSISTANT,
        breadcrumb = "当前助手 · 本地工具 · 人类思考链",
        keywords = listOf("人类思考链", "允许ai开启人类思考链", "思考链权限", "human thought"),
        icon = OrbisNavigationIcon.BRAIN,
        destination = assistantRoute { Screen.AssistantLocalTool(it, initialSection = "human_thought") },
        unavailableReason = assistantUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "assistant_tool_approvals",
        title = "已允许的工具与免确认授权",
        subtitle = "管理免确认执行开关、撤销单个工具记住授权（$assistantLabel）",
        category = OrbisNavigationCategory.ASSISTANT,
        breadcrumb = "当前助手 · 本地工具 · 工具授权",
        keywords = listOf("已允许的工具", "工具授权", "免确认", "始终允许", "撤销授权", "执行确认", "tool approvals"),
        icon = OrbisNavigationIcon.SECURITY,
        destination = assistantRoute { Screen.AssistantLocalTool(it, initialSection = "approvals") },
        unavailableReason = assistantUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "assistant_self_check",
        title = "AI 自检开关",
        subtitle = "开启或关闭当前助手的自检诊断能力（$assistantLabel）",
        category = OrbisNavigationCategory.ASSISTANT,
        breadcrumb = "当前助手 · 本地工具 · 自检",
        keywords = listOf("自检开关", "ai自检", "自我诊断", "self check"),
        icon = OrbisNavigationIcon.WRENCH,
        destination = assistantRoute { Screen.AssistantLocalTool(it, initialSection = "self_check") },
        unavailableReason = assistantUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "assistant_boundary_settings",
        title = "助手边界与暂停保护",
        subtitle = "管理当前助手的暂停边界与安全保护（$assistantLabel）",
        category = OrbisNavigationCategory.ASSISTANT,
        breadcrumb = "当前助手 · 本地工具 · 边界保护",
        keywords = listOf("边界保护", "助手边界", "暂停保护", "boundary"),
        icon = OrbisNavigationIcon.SECURITY,
        destination = assistantRoute { Screen.AssistantLocalTool(it, initialSection = "boundary") },
        unavailableReason = assistantUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "assistant_mcp",
        title = "当前 AI 的 MCP 选用",
        subtitle = "勾选为 $assistantLabel 提供的 MCP 服务",
        category = OrbisNavigationCategory.ASSISTANT,
        breadcrumb = "当前助手 · MCP",
        keywords = listOf("助手mcp", "选用mcp", "绑定mcp"),
        icon = OrbisNavigationIcon.MCP,
        destination = assistantRoute { Screen.AssistantMcp(it) },
        unavailableReason = assistantUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "assistant_memory",
        title = "本机助手记忆",
        subtitle = "资源档位、匿名数量、元信息星图与导出保全（$assistantLabel）",
        category = OrbisNavigationCategory.ASSISTANT,
        breadcrumb = "当前助手 · 助手详情",
        keywords = listOf("助手记忆", "本机记忆", "记忆管理", "memory"),
        icon = OrbisNavigationIcon.BRAIN,
        destination = assistantRoute { Screen.AssistantMemory(it) },
        unavailableReason = assistantUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "assistant_extensions",
        title = "助手扩展与提示词注入",
        subtitle = "配置 $assistantLabel 的扩展规则与注入内容",
        category = OrbisNavigationCategory.ASSISTANT,
        breadcrumb = "当前助手 · 助手详情",
        keywords = listOf("注入", "扩展", "lorebook", "世界书", "extensions"),
        icon = OrbisNavigationIcon.PUZZLE,
        destination = assistantRoute { Screen.AssistantInjections(it) },
        unavailableReason = assistantUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "assistant_extensions_mode_injections",
        title = "模式注入与按会话注入开关",
        subtitle = "直达模式注入页并高亮「按会话分别选择」开关（$assistantLabel）",
        category = OrbisNavigationCategory.ASSISTANT,
        breadcrumb = "当前助手 · 扩展与注入 · 模式注入",
        keywords = listOf("模式注入", "注入开关", "按会话分别选择", "按会话注入", "mode injection"),
        icon = OrbisNavigationIcon.PUZZLE,
        destination = assistantRoute {
            Screen.AssistantInjections(it, initialTab = 1, highlightPerConversationSwitch = true)
        },
        unavailableReason = assistantUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "assistant_extensions_lorebooks",
        title = "世界书与按会话开关",
        subtitle = "直达世界书页并高亮「按会话分别选择」开关（$assistantLabel）",
        category = OrbisNavigationCategory.ASSISTANT,
        breadcrumb = "当前助手 · 扩展与注入 · 世界书",
        keywords = listOf("世界书注入", "世界书开关", "lorebook", "按会话世界书"),
        icon = OrbisNavigationIcon.BOOK,
        destination = assistantRoute {
            Screen.AssistantInjections(it, initialTab = 2, highlightPerConversationSwitch = true)
        },
        unavailableReason = assistantUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "assistant_extensions_skills",
        title = "助手技能绑定（Skills）",
        subtitle = "直达当前助手的技能绑定与工作区 SKILL.md 页（$assistantLabel）",
        category = OrbisNavigationCategory.ASSISTANT,
        breadcrumb = "当前助手 · 扩展与注入 · 技能",
        keywords = listOf("助手技能", "绑定技能", "工作区技能", "skill绑定", "assistant skills"),
        icon = OrbisNavigationIcon.PUZZLE,
        destination = assistantRoute { Screen.AssistantInjections(it, initialTab = 3) },
        unavailableReason = assistantUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "assistant_cloud_reading",
        title = "藏书阁共读工具",
        subtitle = "设置 $assistantLabel 可调用的共读工具开关",
        category = OrbisNavigationCategory.ASSISTANT,
        breadcrumb = "当前助手 · 工具授权",
        keywords = listOf("藏书阁", "共读", "读书", "阅读", "reading"),
        icon = OrbisNavigationIcon.WRENCH,
        destination = assistantRoute { Screen.OrbisAssistantTools(it, CloudToolFamily.READING.wireName) },
        unavailableReason = assistantUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "assistant_cloud_orbis",
        title = "Orbis 工具开关",
        subtitle = "设置 $assistantLabel 可调用的 Orbis 花园等工具",
        category = OrbisNavigationCategory.ASSISTANT,
        breadcrumb = "当前助手 · 工具授权",
        keywords = listOf("orbis工具", "花园工具", "后花园工具"),
        icon = OrbisNavigationIcon.WRENCH,
        destination = assistantRoute { Screen.OrbisAssistantTools(it, CloudToolFamily.ORBIS.wireName) },
        unavailableReason = assistantUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "assistant_cloud_turtlesoup",
        title = "海龟汤工具开关",
        subtitle = "设置 $assistantLabel 可调用的海龟汤工具",
        category = OrbisNavigationCategory.ASSISTANT,
        breadcrumb = "当前助手 · 工具授权",
        keywords = listOf("海龟汤", "推理", "turtlesoup"),
        icon = OrbisNavigationIcon.WRENCH,
        destination = assistantRoute { Screen.OrbisAssistantTools(it, CloudToolFamily.TURTLESOUP.wireName) },
        unavailableReason = assistantUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "assistant_detail",
        title = "当前助手详情",
        subtitle = "查看 $assistantLabel 的全部配置入口",
        category = OrbisNavigationCategory.ASSISTANT,
        breadcrumb = "当前助手",
        keywords = listOf("助手详情", "助手设置", "当前ai配置", "assistant"),
        icon = OrbisNavigationIcon.BRAIN,
        destination = assistantRoute { Screen.AssistantDetail(it) },
        unavailableReason = assistantUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "assistant_background_wake_model",
        title = "后台唤醒备用模型",
        subtitle = "为 $assistantLabel 的后台静默判断或自动哨兵唤醒单独选用省费模型",
        category = OrbisNavigationCategory.ASSISTANT,
        breadcrumb = "当前助手 · 请求设置",
        keywords = listOf("后台唤醒模型", "后台模型", "备用模型", "省费", "省钱", "预判断模型", "哨兵模型", "唤醒省费"),
        icon = OrbisNavigationIcon.SPARKLES,
        destination = assistantRoute { Screen.AssistantRequest(it) },
        unavailableReason = assistantUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "assistant_list",
        title = "全部助手管理",
        subtitle = "新建、切换、导入或管理所有 AI 助手",
        category = OrbisNavigationCategory.ASSISTANT,
        breadcrumb = "助手与扩展",
        keywords = listOf("助手列表", "切换助手", "新建助手", "角色卡", "导入角色"),
        icon = OrbisNavigationIcon.GROUPS,
        destination = OrbisNavigationDestination.Route(Screen.Assistant),
    )
    items += OrbisNavigationSearchItem(
        id = "ext_skills",
        title = "技能库 (Skills)",
        subtitle = "管理可供工作区和助手绑定的技能包",
        category = OrbisNavigationCategory.ASSISTANT,
        breadcrumb = "助手与扩展",
        keywords = listOf("技能", "skills", "skill"),
        icon = OrbisNavigationIcon.PUZZLE,
        destination = OrbisNavigationDestination.Route(Screen.Skills),
    )
    items += OrbisNavigationSearchItem(
        id = "ext_prompts",
        title = "提示词库",
        subtitle = "收藏与复用常用系统提示词模板",
        category = OrbisNavigationCategory.ASSISTANT,
        breadcrumb = "助手与扩展",
        keywords = listOf("提示词", "模板", "prompts"),
        icon = OrbisNavigationIcon.BOOK,
        destination = OrbisNavigationDestination.Route(Screen.Prompts),
    )
    items += OrbisNavigationSearchItem(
        id = "ext_quick_messages",
        title = "快捷消息",
        subtitle = "管理一键发送的常用短语与指令",
        category = OrbisNavigationCategory.ASSISTANT,
        breadcrumb = "助手与扩展",
        keywords = listOf("快捷短语", "常用语", "quick messages"),
        icon = OrbisNavigationIcon.CHAT,
        destination = OrbisNavigationDestination.Route(Screen.QuickMessages),
    )

    // 5. 后台与权限（手机与陪伴：总览 + 全部 8 个 BridgeSection 子页直达）
    items += OrbisNavigationSearchItem(
        id = "phone_tool_initiative",
        title = "工具主动性",
        subtitle = "调整 AI 主动调用工具的倾向（低 / 默认 / 最高）",
        category = OrbisNavigationCategory.PHONE,
        breadcrumb = "后台与权限 · 手机与陪伴",
        keywords = listOf("主动性", "工具倾向", "原生陪伴工具", "陪伴开关"),
        icon = OrbisNavigationIcon.SECURITY,
        destination = OrbisNavigationDestination.Route(Screen.OrbisPhone),
    )
    val bridgeMeta = mapOf(
        BridgeSection.CONNECTION to Triple(
            OrbisNavigationIcon.PHONE,
            listOf("陪伴服务", "无障碍", "shizuku", "root", "系统授权", "悬浮窗", "自启动", "保活", "电池优化", "连接权限"),
            false,
        ),
        BridgeSection.VISION to Triple(
            OrbisNavigationIcon.IMAGE,
            listOf("截屏", "视觉模型", "屏幕识别", "看屏幕", "定时截屏", "观察人格", "vision"),
            false,
        ),
        BridgeSection.REST to Triple(
            OrbisNavigationIcon.TIME,
            listOf("休息", "护眼", "连续使用", "熬夜", "防沉迷", "聊天豁免", "冷却"),
            false,
        ),
        BridgeSection.LOCATION to Triple(
            OrbisNavigationIcon.SECURITY,
            listOf("围栏", "地理围栏", "定位", "gps", "到家", "出门", "学校", "公司", "报备", "追踪", "location"),
            true,
        ),
        BridgeSection.CONTEXT to Triple(
            OrbisNavigationIcon.NOTIFICATION,
            listOf("通知监听", "通知摘要", "设备事实", "电量", "充电", "隐私", "情境", "当前应用"),
            false,
        ),
        BridgeSection.CONTROLS to Triple(
            OrbisNavigationIcon.PHONE,
            listOf("应用限制", "专注回聊", "锁机", "专注模式", "一键解除", "设备控制"),
            false,
        ),
        BridgeSection.SENTINEL to Triple(
            OrbisNavigationIcon.SPARKLES,
            listOf("哨兵", "本地哨兵", "自动事件", "总开关", "自我唤醒", "定时事件", "规则", "sentinel"),
            true,
        ),
        BridgeSection.LOCAL to Triple(
            OrbisNavigationIcon.CALENDAR,
            listOf("天气", "天气城市", "纪念日", "生日", "倒数日", "本地资料"),
            false,
        ),
    )
    BridgeSection.entries.forEach { section ->
        val (icon, kw, quick) = bridgeMeta.getValue(section)
        items += OrbisNavigationSearchItem(
            id = "phone_${section.name.lowercase()}",
            title = section.title,
            subtitle = section.description,
            category = OrbisNavigationCategory.PHONE,
            breadcrumb = "后台与权限 · 手机与陪伴",
            keywords = kw,
            icon = icon,
            destination = OrbisNavigationDestination.Route(Screen.OrbisPhoneSection(section.name)),
            quickPick = quick,
        )
    }

    // 6. 工具与娱乐（覆盖 AI 工具目录 + 全部 orbisToolEntries + 全部扩展入口直达）
    items += OrbisNavigationSearchItem(
        id = "tool_catalog",
        title = "AI 工具目录 · 分组管理",
        subtitle = "按分组开启或暂停向当前 AI 供给工具",
        category = OrbisNavigationCategory.TOOLS,
        breadcrumb = "工具与娱乐",
        keywords = listOf("工具目录", "分组管理", "暂停工具", "停用工具", "工具开关", "catalog"),
        icon = OrbisNavigationIcon.WRENCH,
        destination = toolTarget("TOOL_CATALOG", requiresAssistant = true),
        unavailableReason = toolUnavailable,
    )

    val toolExtras: Map<OrbisToolDestination, Triple<OrbisNavigationIcon, List<String>, Boolean>> = mapOf(
        OrbisToolDestination.WORKSPACE to Triple(OrbisNavigationIcon.FOLDER, listOf("终端", "文件", "shell", "rootfs", "本地st", "st运行时", "ombre", "workspace"), true),
        OrbisToolDestination.ATTACHMENTS to Triple(OrbisNavigationIcon.FILES, listOf("附件", "临时文件", "聊天文件", "清理缓存", "files"), false),
        OrbisToolDestination.LOCAL_CAPABILITIES to Triple(OrbisNavigationIcon.BRAIN, listOf("本地能力", "ai工具开关", "日历", "撤回"), false),
        OrbisToolDestination.IMAGE_WORKSHOP to Triple(OrbisNavigationIcon.IMAGE, listOf("生图", "画画", "绘画", "novelai", "nai", "小部件素材", "文生图", "图生图"), false),
        OrbisToolDestination.GAMES to Triple(OrbisNavigationIcon.SPARKLES, listOf("五子棋", "小游戏", "棋盘", "games"), false),
        OrbisToolDestination.STICKERS to Triple(OrbisNavigationIcon.SPARKLES, listOf("表情", "表情包", "贴纸", "stickers"), false),
        OrbisToolDestination.BLUETOOTH_TOY to Triple(OrbisNavigationIcon.CONNECT, listOf("玩具", "蓝牙", "toy", "震动", "外设"), false),
        OrbisToolDestination.GALLERY to Triple(OrbisNavigationIcon.PACKAGE, listOf("格子", "问卷", "礼物", "作品", "手账", "gallery"), false),
        OrbisToolDestination.SCHEDULE to Triple(OrbisNavigationIcon.CALENDAR, listOf("日程", "课表", "课程表", "日历", "计划", "schedule"), false),
        OrbisToolDestination.PRIVATE_ROOM to Triple(OrbisNavigationIcon.SECURITY, listOf("隐私室", "小黑屋", "上锁", "私密", "访问申请"), false),
        OrbisToolDestination.SECRET_BASE to Triple(OrbisNavigationIcon.HEART, listOf("秘密基地", "序章", "番外", "合写", "信件"), false),
        OrbisToolDestination.SHARED_SPACE to Triple(OrbisNavigationIcon.HEART, listOf("共同空间", "日常分享", "点赞", "动态"), false),
        OrbisToolDestination.PHOTO_WALL to Triple(OrbisNavigationIcon.IMAGE, listOf("照片墙", "相册", "照片", "回忆"), false),
        OrbisToolDestination.CHARACTER to Triple(OrbisNavigationIcon.SPARKLES, listOf("小部件", "桌面小部件", "桌面卡片", "人物素材", "立绘", "widget"), false),
        OrbisToolDestination.STUDY to Triple(OrbisNavigationIcon.BOOK, listOf("学习", "学习机", "错题本", "背单词", "刷题", "学习计划"), false),
        OrbisToolDestination.HUMAN_HEALTH to Triple(OrbisNavigationIcon.HEART, listOf("人类记录", "健康", "小米健康", "步数", "睡眠", "心率", "经期", "血氧", "血压", "日记录", "mifitness"), true),
        OrbisToolDestination.PET to Triple(OrbisNavigationIcon.HEART, listOf("宠物", "养宠", "小猫", "领养", "照料", "pet"), false),
        OrbisToolDestination.BODY to Triple(OrbisNavigationIcon.HEART, listOf("身体", "身体表达", "状态", "情绪", "生理", "body"), false),
        OrbisToolDestination.MUSIC to Triple(OrbisNavigationIcon.MUSIC, listOf("音乐", "听歌", "曲库", "一起听", "星河音乐", "music"), false),
        OrbisToolDestination.PLUGINS to Triple(OrbisNavigationIcon.PUZZLE, listOf("插件", "插件区", "个人工具", "自制工具", "plugins"), false),
        OrbisToolDestination.MARKET to Triple(OrbisNavigationIcon.PACKAGE, listOf("市场", "orbis市场", "插件市场", "美化市场", "话题市场", "下载", "market"), false),
        OrbisToolDestination.COMMUNITY to Triple(OrbisNavigationIcon.GROUPS, listOf("社区", "朋友圈", "联系人", "账号", "找回账号", "邀请码", "退出登录", "登录", "community"), false),
    )

    orbisToolEntries.forEach { entry ->
        val (icon, kw, quick) = toolExtras.getValue(entry.destination)
        val destination: OrbisNavigationDestination? = when (entry.destination) {
            OrbisToolDestination.WORKSPACE -> OrbisNavigationDestination.Route(Screen.Workspaces)
            OrbisToolDestination.ATTACHMENTS -> OrbisNavigationDestination.Route(Screen.SettingFiles)
            OrbisToolDestination.LOCAL_CAPABILITIES -> toolsOwnerId?.let { OrbisNavigationDestination.Route(Screen.AssistantLocalTool(it)) }
            OrbisToolDestination.IMAGE_WORKSHOP -> toolsScope?.let { OrbisNavigationDestination.Route(it.imageWorkshopRoute()) }
            OrbisToolDestination.BLUETOOTH_TOY -> OrbisNavigationDestination.Route(Screen.OrbisToy)
            OrbisToolDestination.SCHEDULE -> OrbisNavigationDestination.Route(Screen.OrbisSchedule)
            OrbisToolDestination.CHARACTER -> toolsOwnerId?.let { OrbisNavigationDestination.CharacterActivity(it) }
            OrbisToolDestination.MUSIC,
            OrbisToolDestination.GAMES,
            OrbisToolDestination.STICKERS -> toolTarget(entry.destination.name, requiresAssistant = false)
            OrbisToolDestination.PLUGINS,
            OrbisToolDestination.GALLERY,
            OrbisToolDestination.MARKET,
            OrbisToolDestination.COMMUNITY,
            OrbisToolDestination.PRIVATE_ROOM,
            OrbisToolDestination.SECRET_BASE,
            OrbisToolDestination.SHARED_SPACE,
            OrbisToolDestination.PHOTO_WALL,
            OrbisToolDestination.PET,
            OrbisToolDestination.STUDY,
            OrbisToolDestination.BODY,
            OrbisToolDestination.HUMAN_HEALTH -> toolTarget(entry.destination.name, requiresAssistant = true)
        }
        items += OrbisNavigationSearchItem(
            id = "tool_${entry.destination.name.lowercase()}",
            title = entry.title,
            subtitle = entry.subtitle,
            category = OrbisNavigationCategory.TOOLS,
            breadcrumb = "工具与娱乐",
            keywords = kw,
            icon = icon,
            destination = destination,
            unavailableReason = if (destination == null) toolUnavailable else null,
            quickPick = quick,
        )
    }

    // Extra launcher cards in OrbisToolsPage (TABLETOP, BOARDGAMES, TOPIC_REMINDER, AGENT_WORK, CONNECTIONS, CALLS)
    items += OrbisNavigationSearchItem(
        id = "tool_tabletop",
        title = "剧本杀",
        subtitle = "星夜圆桌 · 人机搭档推理",
        category = OrbisNavigationCategory.TOOLS,
        breadcrumb = "工具与娱乐",
        keywords = listOf("星夜圆桌", "剧本", "跑团", "桌游", "tabletop"),
        icon = OrbisNavigationIcon.FILES,
        destination = toolTarget("TABLETOP", requiresAssistant = true),
        unavailableReason = toolUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "tool_boardgames",
        title = "星夜桌游",
        subtitle = "狼人杀 · 你画我猜",
        category = OrbisNavigationCategory.TOOLS,
        breadcrumb = "工具与娱乐",
        keywords = listOf("狼人杀", "你画我猜", "桌游", "boardgames"),
        icon = OrbisNavigationIcon.SPARKLES,
        destination = toolTarget("BOARDGAMES", requiresAssistant = true),
        unavailableReason = toolUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "tool_encounter",
        title = "相遇",
        subtitle = "双人原野 · 与当前助手同游",
        category = OrbisNavigationCategory.TOOLS,
        breadcrumb = "工具与娱乐",
        keywords = listOf("相遇", "灯火草甸", "双人同游", "原野", "encounter"),
        icon = OrbisNavigationIcon.HEART,
        destination = toolTarget("ENCOUNTER", requiresAssistant = true),
        unavailableReason = toolUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "tool_topic_reminder",
        title = "AI 话题提醒",
        subtitle = "订阅市场话题并接收更新提醒",
        category = OrbisNavigationCategory.TOOLS,
        breadcrumb = "工具与娱乐",
        keywords = listOf("话题提醒", "订阅话题", "topic reminder"),
        icon = OrbisNavigationIcon.NOTIFICATION,
        destination = toolTarget("TOPIC_REMINDER", requiresAssistant = true),
        unavailableReason = toolUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "tool_agent_work",
        title = "任务与能力",
        subtitle = "工具诊断、运行队列与手机操作工作台",
        category = OrbisNavigationCategory.TOOLS,
        breadcrumb = "工具与娱乐",
        keywords = listOf("工具诊断", "手机操作", "工作台", "agent", "任务"),
        icon = OrbisNavigationIcon.WRENCH,
        destination = toolTarget("AGENT_WORK", requiresAssistant = true),
        unavailableReason = toolUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "tool_connections",
        title = "AI 连接建议",
        subtitle = "查看待处理或已关闭的 AI 连接建议与原生配置",
        category = OrbisNavigationCategory.TOOLS,
        breadcrumb = "工具与娱乐",
        keywords = listOf("连接建议", "连接设置", "已关闭建议", "原生配置", "proposals"),
        icon = OrbisNavigationIcon.CONNECT,
        destination = toolTarget("CONNECTIONS", requiresAssistant = true),
        unavailableReason = toolUnavailable,
    )
    items += OrbisNavigationSearchItem(
        id = "tool_calls",
        title = "通话记录",
        subtitle = "语音通话摘要与完整文字记录",
        category = OrbisNavigationCategory.TOOLS,
        breadcrumb = "工具与娱乐",
        keywords = listOf("语音通话", "电话", "来电", "通话摘要", "calls"),
        icon = OrbisNavigationIcon.MIC,
        destination = toolTarget("CALLS", requiresAssistant = true),
        unavailableReason = toolUnavailable,
    )

    return items
}

internal fun searchOrbisNavigationTargets(
    entries: List<OrbisNavigationSearchItem>,
    rawQuery: String,
): List<OrbisNavigationSearchItem> {
    val query = normalizeSearchQuery(rawQuery)
    if (query.isEmpty()) return entries
    val tokens = query.split(' ').filter { it.isNotEmpty() }
    val compactQuery = query.replace(" ", "")

    return entries.mapIndexedNotNull { index, item ->
        val score = scoreSearchItem(item, query, compactQuery, tokens)
        if (score > 0) Triple(score, index, item) else null
    }.sortedWith(compareByDescending<Triple<Int, Int, OrbisNavigationSearchItem>> { it.first }.thenBy { it.second })
        .map { it.third }
}

private fun normalizeSearchQuery(raw: String): String =
    raw.trim()
        .lowercase()
        .replace(Regex("[\\s·・/\\\\,，、。\\-_()（）]+"), " ")
        .trim()

private fun scoreSearchItem(
    item: OrbisNavigationSearchItem,
    query: String,
    compactQuery: String,
    tokens: List<String>,
): Int {
    val title = normalizeSearchQuery(item.title)
    val titleCompact = title.replace(" ", "")
    val subtitle = normalizeSearchQuery(item.subtitle)
    val breadcrumb = normalizeSearchQuery(item.breadcrumb)
    val keywords = item.keywords.map(::normalizeSearchQuery)
    val keywordsCompact = keywords.map { it.replace(" ", "") }
    val combined = buildString {
        append(title).append(' ')
        append(subtitle).append(' ')
        append(breadcrumb).append(' ')
        keywords.forEach { append(it).append(' ') }
    }
    val combinedCompact = combined.replace(" ", "")

    var score = when {
        title == query || titleCompact == compactQuery -> 1000
        title.startsWith(query) || titleCompact.startsWith(compactQuery) -> 820
        title.contains(query) || titleCompact.contains(compactQuery) -> 680
        keywords.any { it == query } || keywordsCompact.any { it == compactQuery } -> 620
        keywords.any { it.startsWith(query) } || keywordsCompact.any { it.startsWith(compactQuery) } -> 540
        keywords.any { it.contains(query) } || keywordsCompact.any { it.contains(compactQuery) } -> 460
        subtitle.contains(query) || subtitle.replace(" ", "").contains(compactQuery) -> 390
        breadcrumb.contains(query) || breadcrumb.replace(" ", "").contains(compactQuery) -> 350
        tokens.size > 1 && tokens.all { token -> combined.contains(token) || combinedCompact.contains(token) } -> {
            val titleHits = tokens.count { token -> title.contains(token) || titleCompact.contains(token) }
            320 + titleHits * 40
        }
        compactQuery.length >= 2 && (
            isOrderedSubsequence(compactQuery, titleCompact) ||
                keywordsCompact.any { isOrderedSubsequence(compactQuery, it) }
            ) -> 180
        else -> 0
    }
    if (score > 0 && item.destination != null) {
        score += 10
    }
    return score
}

private fun isOrderedSubsequence(needle: String, haystack: String): Boolean {
    if (needle.isEmpty() || needle.length > haystack.length) return false
    var i = 0
    for (ch in haystack) {
        if (ch == needle[i]) {
            i++
            if (i == needle.length) return true
        }
    }
    return false
}

internal fun orbisNavigationIconVector(icon: OrbisNavigationIcon): ImageVector = when (icon) {
    OrbisNavigationIcon.CHAT -> HugeIcons.Message01
    OrbisNavigationIcon.HOME -> HugeIcons.Home01
    OrbisNavigationIcon.GROUPS -> HugeIcons.UserGroup
    OrbisNavigationIcon.SPARKLES -> HugeIcons.Sparkles
    OrbisNavigationIcon.COMMAND -> HugeIcons.Command
    OrbisNavigationIcon.SECURITY -> HugeIcons.SecurityCheck
    OrbisNavigationIcon.SETTINGS -> HugeIcons.Settings01
    OrbisNavigationIcon.PAINT -> HugeIcons.PaintBoard
    OrbisNavigationIcon.COLORS -> HugeIcons.Colors
    OrbisNavigationIcon.CONNECT -> HugeIcons.Connect
    OrbisNavigationIcon.MCP -> HugeIcons.McpServer
    OrbisNavigationIcon.WRENCH -> HugeIcons.Wrench01
    OrbisNavigationIcon.BRAIN -> HugeIcons.Brain02
    OrbisNavigationIcon.CODE -> HugeIcons.Code
    OrbisNavigationIcon.BOOK -> HugeIcons.BookOpen01
    OrbisNavigationIcon.PUZZLE -> HugeIcons.Puzzle
    OrbisNavigationIcon.FOLDER -> HugeIcons.Folder01
    OrbisNavigationIcon.FILES -> HugeIcons.Files02
    OrbisNavigationIcon.IMAGE -> HugeIcons.Image02
    OrbisNavigationIcon.MUSIC -> HugeIcons.MusicNote03
    OrbisNavigationIcon.HEART -> HugeIcons.Favourite
    OrbisNavigationIcon.CALENDAR -> HugeIcons.Calendar03
    OrbisNavigationIcon.PACKAGE -> HugeIcons.Package
    OrbisNavigationIcon.MIC -> HugeIcons.Mic01
    OrbisNavigationIcon.VOLUME -> HugeIcons.VolumeHigh
    OrbisNavigationIcon.BACKUP -> HugeIcons.DatabaseRestore
    OrbisNavigationIcon.LOG -> HugeIcons.FileView
    OrbisNavigationIcon.DOWNLOAD -> HugeIcons.Download01
    OrbisNavigationIcon.SEARCH -> HugeIcons.GlobalSearch
    OrbisNavigationIcon.INTERNET -> HugeIcons.Internet
    OrbisNavigationIcon.NOTIFICATION -> HugeIcons.Notification01
    OrbisNavigationIcon.INFO -> HugeIcons.Idea01
    OrbisNavigationIcon.PHONE -> HugeIcons.SmartPhone01
    OrbisNavigationIcon.TIME -> HugeIcons.Time02
    OrbisNavigationIcon.TRANSLATE -> HugeIcons.Translate
    OrbisNavigationIcon.STATS -> HugeIcons.ChartColumn
    OrbisNavigationIcon.HISTORY -> HugeIcons.TransactionHistory
}

/** Compact icon trigger positioned beside the "北斗导航" title. */
@Composable
internal fun OrbisNavigationSearchTrigger(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = OrbisTheme.colors
    val compact = LocalDensity.current.fontScale > 1.3f
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = colors.tintedPanel.copy(alpha = 0.85f),
        border = BorderStroke(1.dp, colors.border.copy(alpha = 0.8f)),
        modifier = modifier
            .heightIn(min = 36.dp)
            .testTag("beidou-search-trigger")
            .semantics { contentDescription = "搜索工具或设置" },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = if (compact) 10.dp else 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(
                imageVector = HugeIcons.Search01,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = colors.indigo,
            )
            if (!compact) {
                Text(
                    text = "搜索",
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.ink,
                    maxLines = 1,
                )
            }
        }
    }
}

/** Compact pill trigger positioned beside the "搜索" pill in the Beidou header. */
@Composable
internal fun OrbisNavigationAtlasTrigger(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = OrbisTheme.colors
    val compact = LocalDensity.current.fontScale > 1.3f
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = colors.tintedPanel.copy(alpha = 0.85f),
        border = BorderStroke(1.dp, colors.border.copy(alpha = 0.8f)),
        modifier = modifier
            .heightIn(min = 36.dp)
            .testTag("beidou-atlas-trigger")
            .semantics { contentDescription = "打开能力图鉴" },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = HugeIcons.BookOpen01,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = colors.indigo,
            )
            if (!compact) {
                Text(
                    text = "能力图鉴",
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.ink,
                    maxLines = 1,
                )
            }
        }
    }
}

/** Inline search mode inside the Beidou navigation bottom sheet. */
@Composable
internal fun OrbisNavigationSearchPanel(
    query: String,
    onQueryChange: (String) -> Unit,
    entries: List<OrbisNavigationSearchItem>,
    onSelect: (OrbisNavigationSearchItem) -> Unit,
    onExitSearch: () -> Unit,
    onCloseSheet: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = OrbisTheme.colors
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val results = remember(entries, query) { searchOrbisNavigationTargets(entries, query) }
    val quickPicks = remember(entries) { entries.filter { it.quickPick && it.destination != null } }

    BackHandler(enabled = true) { onExitSearch() }
    LaunchedEffect(Unit) { runCatching { focusRequester.requestFocus() } }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .imePadding()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(
                onClick = onExitSearch,
                modifier = Modifier.testTag("beidou-search-back"),
            ) {
                Icon(HugeIcons.ArrowLeft01, "返回北斗导航", tint = colors.ink)
            }
            Column(Modifier.weight(1f)) {
                Text("搜索工具与设置", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = colors.ink)
                Text("点击条目直接跳转到对应设置界面", style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
            }
            IconButton(onClick = onCloseSheet) {
                Icon(HugeIcons.Cancel01, "关闭北斗导航", tint = colors.ink)
            }
        }

        OutlinedTextField(
            value = query,
            onValueChange = { onQueryChange(it.take(80)) },
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(focusRequester)
                .testTag("beidou-search-input"),
            singleLine = true,
            placeholder = {
                Text(
                    "输入名称或关键词，如 美化 / 围栏 / DS思考 / 唤醒",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = colors.mutedInk,
                    fontSize = 13.sp,
                )
            },
            leadingIcon = {
                Icon(HugeIcons.Search01, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.indigo)
            },
            trailingIcon = if (query.isNotEmpty()) {
                {
                    IconButton(onClick = { onQueryChange("") }) {
                        Icon(HugeIcons.Cancel01, "清空搜索关键词", modifier = Modifier.size(16.dp), tint = colors.mutedInk)
                    }
                }
            } else null,
            shape = RoundedCornerShape(14.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = colors.ink,
                unfocusedTextColor = colors.ink,
                focusedContainerColor = colors.raisedPanel.copy(alpha = 0.9f),
                unfocusedContainerColor = colors.raisedPanel.copy(alpha = 0.72f),
                focusedBorderColor = colors.accent,
                unfocusedBorderColor = colors.border,
                cursorColor = colors.accent,
            ),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(
                onSearch = {
                    val top = results.firstOrNull { it.destination != null }
                    if (query.isNotBlank() && top != null && results.size == 1) {
                        keyboard?.hide()
                        onSelect(top)
                    } else {
                        keyboard?.hide()
                    }
                }
            ),
        )

        if (query.isBlank() && quickPicks.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                quickPicks.forEach { pick ->
                    Surface(
                        onClick = {
                            keyboard?.hide()
                            onSelect(pick)
                        },
                        shape = RoundedCornerShape(12.dp),
                        color = colors.sand.copy(alpha = 0.45f),
                        border = BorderStroke(1.dp, colors.border.copy(alpha = 0.7f)),
                    ) {
                        Text(
                            text = pick.title,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.ink,
                            maxLines = 1,
                        )
                    }
                }
            }
        }

        if (results.isEmpty()) {
            OrbisInterfaceSurface(
                role = "card",
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                radius = 16,
                color = colors.raisedPanel.copy(alpha = 0.7f),
                contentColor = colors.ink,
                border = BorderStroke(1.dp, colors.border.copy(alpha = 0.6f)),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("没有找到“${query.trim()}”对应的工具或设置", color = colors.ink, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                    Text("可以换一个更短的词，如：美化、模型、MCP、围栏、哨兵、唤醒、健康、备份", color = colors.mutedInk, fontSize = 12.sp)
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 380.dp)
                    .testTag("beidou-search-results"),
                contentPadding = PaddingValues(bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(results, key = { it.id }) { item ->
                    OrbisNavigationSearchResultRow(
                        item = item,
                        onClick = {
                            keyboard?.hide()
                            onSelect(item)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun OrbisNavigationSearchResultRow(
    item: OrbisNavigationSearchItem,
    onClick: () -> Unit,
) {
    val colors = OrbisTheme.colors
    val enabled = item.destination != null
    OrbisInterfaceSurface(
        role = "card",
        shape = RoundedCornerShape(16.dp),
        radius = 16,
        color = colors.raisedPanel.copy(alpha = if (enabled) 0.88f else 0.55f),
        contentColor = colors.ink,
        border = BorderStroke(1.dp, colors.border.copy(alpha = 0.75f)),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .then(
                if (enabled) Modifier.clickable(role = Role.Button, onClickLabel = "前往${item.title}", onClick = onClick)
                else Modifier
            )
            .alpha(if (enabled) 1f else 0.65f)
            .testTag("beidou-search-item-${item.id}")
            .semantics(mergeDescendants = true) {},
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            Surface(
                modifier = Modifier.size(36.dp),
                shape = RoundedCornerShape(11.dp),
                color = colors.tintedPanel,
                contentColor = colors.indigo,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = orbisNavigationIconVector(item.icon),
                        contentDescription = null,
                        modifier = Modifier.size(19.dp),
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = item.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = colors.sand.copy(alpha = 0.42f),
                    ) {
                        Text(
                            text = item.breadcrumb,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            fontSize = 10.sp,
                            lineHeight = 13.sp,
                            color = colors.onSand,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Text(
                    text = if (enabled) item.subtitle else (item.unavailableReason ?: "当前不可用"),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.mutedInk,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (enabled) {
                Spacer(Modifier.size(2.dp))
                Icon(
                    imageVector = HugeIcons.ArrowRight01,
                    contentDescription = null,
                    modifier = Modifier.size(17.dp),
                    tint = colors.mutedInk,
                )
            }
        }
    }
}
