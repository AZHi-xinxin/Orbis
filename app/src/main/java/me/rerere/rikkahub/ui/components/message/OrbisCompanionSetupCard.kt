package me.rerere.rikkahub.ui.components.message

import android.content.Context
import android.content.Intent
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lover.connect.LCAccessibilityService
import com.lover.connect.McpServiceController
import com.lover.connect.VisionApiEndpointPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.SecurityCheck
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinels
import me.rerere.rikkahub.ui.pages.orbis.OrbisTheme
import org.json.JSONObject
import kotlin.uuid.Uuid

private fun isCompanionAccessibilityEnabled(context: Context): Boolean {
    if (LCAccessibilityService.instance != null) return true
    return runCatching {
        val enabled = AndroidSettings.Secure.getString(
            context.contentResolver,
            AndroidSettings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ).orEmpty()
        enabled.contains("${context.packageName}/com.lover.connect.LCAccessibilityService", ignoreCase = true) ||
            enabled.contains("com.lover.connect.LCAccessibilityService", ignoreCase = true)
    }.getOrDefault(false)
}

private data class CompanionSetupStepRow(
    val id: String,
    val title: String,
    val subtitle: String,
    val done: Boolean,
    val actionLabel: String,
    val onAction: () -> Unit,
)

@Composable
internal fun OrbisCompanionSetupActionCard(
    card: OrbisActionCardData,
    settings: Settings,
    settingsStore: SettingsStore,
    activeAssistant: Assistant,
    ownerId: String,
    ownerUuid: Uuid,
    onOpenFallbackDestination: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = OrbisTheme.colors
    val context = LocalContext.current
    val appContext = context.applicationContext
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    val sentinels = remember(appContext) { runCatching { OrbisSentinels.open(appContext) }.getOrNull() }
    val sentinelState = sentinels?.rules?.state?.collectAsStateWithLifecycle()?.value

    var refreshTick by remember(card.id) { mutableIntStateOf(0) }
    var busy by remember(card.id) { mutableStateOf(false) }
    var feedback by remember(card.id) { mutableStateOf<String?>(null) }
    var showBackupVisionDialog by remember(card.id) { mutableStateOf(false) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val ownerMatches = card.ownerAssistantId != null && card.ownerAssistantId == ownerId
    val setupTarget = card.setupTarget.orEmpty()
    val hasNativeVision = remember(settings, activeAssistant) {
        assistantHasDirectScreenVision(settings, activeAssistant)
    }

    val companionToolsOn = LocalToolOption.CompanionDevice in activeAssistant.localTools
    val serviceOn = remember(refreshTick) {
        runCatching { McpServiceController.isEnabled(appContext) }.getOrDefault(false)
    }
    val accessibilityOn = remember(refreshTick) { isCompanionAccessibilityEnabled(appContext) }
    val overlayOn = remember(refreshTick) {
        runCatching { AndroidSettings.canDrawOverlays(appContext) }.getOrDefault(false)
    }
    val sentinelMasterOn = sentinelState?.enabled == true
    val backupVisionConfigured = remember(refreshTick) {
        runCatching {
            val prefs = appContext.getSharedPreferences("lc_config", Context.MODE_PRIVATE)
            !prefs.getString("vision_api_url", "").isNullOrBlank() &&
                !prefs.getString("vision_api_key", "").isNullOrBlank() &&
                !prefs.getString("vision_model", "").isNullOrBlank()
        }.getOrDefault(false)
    }
    val isVivoPassive = remember(refreshTick) {
        runCatching {
            JSONObject(McpServiceController.runtimeStatusJson(appContext)).optBoolean("vivo_passive_mode", false)
        }.getOrDefault(false)
    }

    fun enableCompanionTool() {
        if (!ownerMatches || busy) return
        busy = true
        feedback = null
        scope.launch {
            try {
                var note = ""
                settingsStore.update { current ->
                    val (next, msg) = applyOrbisEnableCompanionDevice(
                        settings = current,
                        assistantId = ownerUuid,
                        expectedOwnerAssistantId = card.ownerAssistantId,
                    )
                    note = msg
                    next
                }
                feedback = note
                refreshTick++
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                feedback = "开启原生陪伴工具失败，请稍后重试。"
            } finally {
                busy = false
            }
        }
    }

    fun enableCompanionService() {
        if (!ownerMatches || busy) return
        busy = true
        feedback = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { McpServiceController.enableAndStart(appContext) }
                feedback = "陪伴后台服务已启动。"
                refreshTick++
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                feedback = "启动陪伴服务失败，可点下方进入「手机与陪伴页」查看。"
            } finally {
                busy = false
            }
        }
    }

    fun enableSentinelMaster() {
        val controller = sentinels ?: run {
            feedback = "哨兵服务暂未就绪，请打开「手机与陪伴页」查看。"
            return
        }
        if (!ownerMatches || busy) return
        busy = true
        feedback = null
        scope.launch {
            try {
                withContext(NonCancellable + Dispatchers.IO) { controller.setHumanEnabled(true) }
                feedback = "主动唤醒总开关已开启。"
                refreshTick++
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                feedback = "总开关保存未确认，请进入「手机与陪伴页」核对。"
            } finally {
                busy = false
            }
        }
    }

    fun openAccessibilitySettings() {
        runCatching {
            context.startActivity(
                Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            feedback = "请在系统无障碍列表中找到 Orbis 并打开，返回后本卡片会自动刷新。"
        }.onFailure {
            feedback = "无法直接跳转系统无障碍页，请在系统设置中搜索「无障碍」。"
        }
    }

    fun openOverlaySettings() {
        runCatching {
            context.startActivity(
                Intent(
                    AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}"),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            feedback = "请允许 Orbis 显示悬浮窗，返回后本卡片会自动刷新。"
        }.onFailure {
            feedback = "无法直接跳转悬浮窗权限页，请在系统应用权限中开启。"
        }
    }

    val steps: List<CompanionSetupStepRow> = when (setupTarget) {
        "enable_companion_tools" -> listOf(
            CompanionSetupStepRow(
                id = "tools",
                title = "为「${activeAssistant.name}」开启原生陪伴工具",
                subtitle = "允许当前 AI 调用锁应用、闹钟、通知与前台查询工具",
                done = companionToolsOn,
                actionLabel = "开启",
                onAction = ::enableCompanionTool,
            ),
            CompanionSetupStepRow(
                id = "service",
                title = "启动陪伴后台服务",
                subtitle = "让本机陪伴能力在后台就绪",
                done = serviceOn,
                actionLabel = "启动",
                onAction = ::enableCompanionService,
            ),
        )

        "app_lock" -> listOf(
            CompanionSetupStepRow(
                id = "tools",
                title = "为「${activeAssistant.name}」开启原生陪伴工具",
                subtitle = "解锁 companion_lock_app 等原生锁应用工具",
                done = companionToolsOn,
                actionLabel = "开启",
                onAction = ::enableCompanionTool,
            ),
            CompanionSetupStepRow(
                id = "service",
                title = "启动陪伴后台服务",
                subtitle = "负责守护应用锁定状态",
                done = serviceOn,
                actionLabel = "启动",
                onAction = ::enableCompanionService,
            ),
            CompanionSetupStepRow(
                id = "accessibility",
                title = "开启系统无障碍服务",
                subtitle = "检测到打开被锁应用时立刻拦截",
                done = accessibilityOn,
                actionLabel = "去打开",
                onAction = ::openAccessibilitySettings,
            ),
            CompanionSetupStepRow(
                id = "overlay",
                title = "开启悬浮窗权限",
                subtitle = "用于弹出带 AI 头像、留言与倒计时的全屏拦人页",
                done = overlayOn,
                actionLabel = "去打开",
                onAction = ::openOverlaySettings,
            ),
        )

        "screen_observation" -> buildList {
            add(
                CompanionSetupStepRow(
                    id = "service",
                    title = "启动陪伴后台服务",
                    subtitle = "允许后台定时截屏观察",
                    done = serviceOn,
                    actionLabel = "启动",
                    onAction = ::enableCompanionService,
                )
            )
            add(
                CompanionSetupStepRow(
                    id = "accessibility",
                    title = "开启系统无障碍服务",
                    subtitle = "后台静默截屏与识别前台应用所必需",
                    done = accessibilityOn,
                    actionLabel = "去打开",
                    onAction = ::openAccessibilitySettings,
                )
            )
            add(
                CompanionSetupStepRow(
                    id = "sentinel_master",
                    title = "开启主动唤醒总开关（哨兵）",
                    subtitle = "打开后 AI 设好的屏幕观察间隔才会按时触发",
                    done = sentinelMasterOn,
                    actionLabel = "开启",
                    onAction = ::enableSentinelMaster,
                )
            )
            if (!hasNativeVision) {
                add(
                    CompanionSetupStepRow(
                        id = "backup_vision",
                        title = "填写备用视觉模型密钥",
                        subtitle = "当前模型不支持直接看图，填一个支持识图的接口即可兜底（密钥仅存本机）",
                        done = backupVisionConfigured,
                        actionLabel = if (backupVisionConfigured) "修改" else "填密钥",
                        onAction = { showBackupVisionDialog = true },
                    )
                )
            }
        }

        "sentinel_wakeup" -> listOf(
            CompanionSetupStepRow(
                id = "sentinel_master",
                title = "开启主动唤醒总开关（哨兵）",
                subtitle = "控制所有定时、约定、刚解锁、围栏与屏幕观察规则是否生效",
                done = sentinelMasterOn,
                actionLabel = "开启",
                onAction = ::enableSentinelMaster,
            ),
            CompanionSetupStepRow(
                id = "service",
                title = "启动陪伴后台服务",
                subtitle = "屏幕观察与夜间用机提醒需要该服务常驻",
                done = serviceOn,
                actionLabel = "启动",
                onAction = ::enableCompanionService,
            ),
        )

        else -> emptyList()
    }

    val allDone = steps.isNotEmpty() && steps.all { it.done }
    val hasPendingInAppSwitches = ownerMatches && when (setupTarget) {
        "enable_companion_tools", "app_lock" -> !companionToolsOn || !serviceOn
        "screen_observation" -> !serviceOn || !sentinelMasterOn
        "sentinel_wakeup" -> !sentinelMasterOn || !serviceOn
        else -> false
    }

    fun enableAllInAppSwitches() {
        if (!ownerMatches || busy) return
        busy = true
        feedback = null
        scope.launch {
            try {
                if ((setupTarget == "enable_companion_tools" || setupTarget == "app_lock") && !companionToolsOn) {
                    settingsStore.update { current ->
                        applyOrbisEnableCompanionDevice(current, ownerUuid, card.ownerAssistantId).first
                    }
                }
                if (!serviceOn) {
                    withContext(Dispatchers.IO) { McpServiceController.enableAndStart(appContext) }
                }
                if ((setupTarget == "screen_observation" || setupTarget == "sentinel_wakeup") && !sentinelMasterOn) {
                    sentinels?.let { ctrl ->
                        withContext(NonCancellable + Dispatchers.IO) { ctrl.setHumanEnabled(true) }
                    }
                }
                feedback = "已为你一键开启本应用内所需开关。"
                refreshTick++
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                feedback = "部分开关开启未确认，请逐项核对。"
            } finally {
                busy = false
            }
        }
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("orbis-action-card-companion_setup"),
        shape = RoundedCornerShape(16.dp),
        color = colors.panel.copy(alpha = 0.94f),
        border = BorderStroke(1.dp, colors.border.copy(alpha = 0.78f)),
        tonalElevation = 1.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 13.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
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
                        imageVector = HugeIcons.SecurityCheck,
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
                        Text(
                            text = card.badge,
                            color = colors.indigo,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (allDone) colors.accent.copy(alpha = 0.16f) else colors.star.copy(alpha = 0.20f),
                        ) {
                            Text(
                                text = if (allDone) "全部就绪 ✓" else "还差 ${steps.count { !it.done }} 步",
                                color = if (allDone) colors.accent else colors.indigo,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                            )
                        }
                    }
                    Text(
                        text = card.title,
                        color = colors.ink,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            if (setupTarget == "screen_observation") {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (hasNativeVision) colors.accent.copy(alpha = 0.12f) else colors.tintedPanel,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = if (hasNativeVision) {
                            "✓ 当前模型自带视觉：将由 AI 亲眼看截屏，免填第三方视觉密钥与观察人格；频率交给 AI 设好就行。"
                        } else {
                            "当前模型暂不支持直接看图：点下方「填密钥」配一个支持视觉的模型，观察频率由 AI 帮你设好。"
                        },
                        color = if (hasNativeVision) colors.accent else colors.ink,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    )
                }
            } else if (card.subtitle.isNotBlank()) {
                Text(
                    text = card.subtitle,
                    color = colors.mutedInk,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                )
            }

            if (!ownerMatches) {
                Text(
                    text = "该准备卡来自其他助手，为安全起见不可在此窗口直接修改开关；请回到原助手窗口或点下方进入「手机与陪伴页」。",
                    color = colors.mutedInk,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    steps.forEach { step ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = colors.tintedPanel.copy(alpha = 0.7f),
                            border = BorderStroke(1.dp, colors.border.copy(alpha = 0.55f)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = (if (step.done) "✓ " else "○ ") + step.title,
                                        color = if (step.done) colors.accent else colors.ink,
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(
                                        text = step.subtitle,
                                        color = colors.mutedInk,
                                        fontSize = 11.sp,
                                        lineHeight = 15.sp,
                                    )
                                }
                                if (!step.done || step.id == "backup_vision") {
                                    OutlinedButton(
                                        enabled = !busy,
                                        onClick = step.onAction,
                                        shape = RoundedCornerShape(9.dp),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        border = BorderStroke(1.dp, colors.indigo.copy(alpha = 0.65f)),
                                        modifier = Modifier.heightIn(min = 32.dp),
                                    ) {
                                        Text(step.actionLabel, fontSize = 11.5.sp, color = colors.indigo)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (setupTarget == "app_lock" && isVivoPassive) {
                Text(
                    text = "提示：检测到当前设备处于 vivo/iQOO 被动兼容模式，后台主动弹窗可能受系统限制，以实际拦截效果为准。",
                    color = colors.mutedInk,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (hasPendingInAppSwitches) {
                    Button(
                        enabled = !busy,
                        onClick = ::enableAllInAppSwitches,
                        shape = RoundedCornerShape(11.dp),
                        contentPadding = PaddingValues(horizontal = 13.dp, vertical = 7.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.indigo,
                            contentColor = colors.onIndigo,
                        ),
                        modifier = Modifier.heightIn(min = 36.dp).testTag("orbis-action-card-primary"),
                    ) {
                        Text("一键开启应用内开关", fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    }
                }
                OutlinedButton(
                    enabled = !busy,
                    onClick = { onOpenFallbackDestination(card.destinationId ?: "core_permissions") },
                    shape = RoundedCornerShape(11.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 7.dp),
                    border = BorderStroke(1.dp, colors.border),
                    modifier = Modifier.heightIn(min = 36.dp).testTag("orbis-action-card-secondary"),
                ) {
                    Text(card.secondaryLabel ?: "手机与陪伴页", fontSize = 12.sp, color = colors.ink)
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

    if (showBackupVisionDialog) {
        OrbisBackupVisionConfigDialog(
            appContext = appContext,
            onSaved = {
                showBackupVisionDialog = false
                refreshTick++
                feedback = "备用视觉模型已安全保存到本机，未写入聊天记录。"
            },
            onDismiss = { showBackupVisionDialog = false },
        )
    }
}

@Composable
private fun OrbisBackupVisionConfigDialog(
    appContext: Context,
    onSaved: () -> Unit,
    onDismiss: () -> Unit,
) {
    val prefs = remember(appContext) { appContext.getSharedPreferences("lc_config", Context.MODE_PRIVATE) }
    var apiUrl by remember { mutableStateOf(prefs.getString("vision_api_url", "").orEmpty()) }
    var apiKey by remember { mutableStateOf(prefs.getString("vision_api_key", "").orEmpty()) }
    var modelName by remember { mutableStateOf(prefs.getString("vision_model", "").orEmpty()) }
    var showKey by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("填写备用视觉模型", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "仅在当前主模型不支持看图时兜底使用。密钥只保存在本机，绝不发进聊天记录。",
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                )
                OutlinedTextField(
                    value = apiUrl,
                    onValueChange = { apiUrl = it; errorText = null },
                    label = { Text("接口地址（HTTPS）") },
                    placeholder = { Text("https://api.example.com/v1/chat/completions") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it; errorText = null },
                    label = { Text("API Key") },
                    singleLine = true,
                    visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        TextButton(onClick = { showKey = !showKey }) {
                            Text(if (showKey) "隐藏" else "显示", fontSize = 11.sp)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = modelName,
                    onValueChange = { modelName = it; errorText = null },
                    label = { Text("视觉模型名称") },
                    placeholder = { Text("例如 gemini-2.5-flash / gpt-4o-mini") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                errorText?.let { err ->
                    Text(
                        text = err,
                        color = androidx.compose.material3.MaterialTheme.colorScheme.error,
                        fontSize = 11.5.sp,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val normalizedUrl = apiUrl.trim()
                    val normalizedKey = apiKey.trim()
                    val normalizedModel = modelName.trim()
                    when {
                        normalizedUrl.isEmpty() || normalizedKey.isEmpty() || normalizedModel.isEmpty() -> {
                            errorText = "请把接口地址、API Key 和视觉模型名称都填完整。"
                        }
                        !VisionApiEndpointPolicy.isAllowed(normalizedUrl) -> {
                            errorText = "公网地址必须使用 https:// 开头且包含完整路径（仅本机回环允许 http://）。"
                        }
                        else -> {
                            prefs.edit()
                                .putString("vision_api_url", normalizedUrl)
                                .putString("vision_api_key", normalizedKey)
                                .putString("vision_model", normalizedModel)
                                .apply()
                            onSaved()
                        }
                    }
                }
            ) {
                Text("保存到本机")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        },
    )
}
