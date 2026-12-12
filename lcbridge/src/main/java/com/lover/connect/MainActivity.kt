package com.lover.connect

import android.Manifest
import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import com.lover.connect.ui.components.StarSwitch as Switch
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.lover.connect.ui.theme.LoverConnectTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            LoverConnectTheme {
                BridgeDashboard(legacyAutomationReadOnly = isOrbisLegacyAutomationHost(packageName))
            }
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun MainScreen(
    modifier: Modifier = Modifier,
    section: BridgeSection = BridgeSection.CONNECTION,
    legacyAutomationReadOnly: Boolean = false,
) {
    val context = LocalContext.current
    val prefs = context.getSharedPreferences("lc_config", Context.MODE_PRIVATE)
    val scrollState = rememberScrollState()

    var city by remember { mutableStateOf(prefs.getString("city", "") ?: "") }
    var newAnnName by remember { mutableStateOf("") }
    var newAnnDate by remember { mutableStateOf("") }
    var newAnnType by remember { mutableStateOf("countup") }
    var showDatePicker by remember { mutableStateOf(false) }
    var newAnnRepeatYearly by remember { mutableStateOf(false) }
    val anniversaryStore = remember(prefs) { companionAnniversaries(prefs) }
    var anniversaryState by remember { mutableStateOf(anniversaryStore.snapshot()) }
    val anniversaries = anniversaryState.items
    var anniversaryMessage by remember { mutableStateOf("") }
    var anniversarySaving by remember { mutableStateOf(false) }
    var anniversaryToday by remember { mutableStateOf(java.time.LocalDate.now()) }
    val anniversaryScope = rememberCoroutineScope()
    DisposableEffect(prefs, anniversaryStore) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "anniversaries") anniversaryState = anniversaryStore.snapshot()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    LaunchedEffect(Unit) {
        while (true) {
            anniversaryToday = java.time.LocalDate.now()
            delay(60_000)
        }
    }
    fun updateAnniversaries(action: () -> AnniversaryMutation, afterSave: () -> Unit = {}) {
        if (anniversarySaving) return
        anniversarySaving = true
        anniversaryScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { action() }
                anniversaryState = anniversaryStore.snapshot()
                anniversaryMessage = if (result.ok) "已保存" else anniversaryErrorMessage(result.error)
                if (result.ok) afterSave()
            } finally { anniversarySaving = false }
        }
    }
// 小L配置
    var aiName by remember { mutableStateOf(prefs.getString("ai_name", "") ?: "") }
    var userName by remember { mutableStateOf(prefs.getString("user_name", "") ?: "") }
    var relationship by remember { mutableStateOf(prefs.getString("relationship", "") ?: "") }
    var eyesPersonality by remember { mutableStateOf(prefs.getString("eyes_personality", "") ?: "") }
    var eyesInterval by remember { mutableStateOf(prefs.getInt("eyes_interval", 30).toString()) }
    var restThreshold by remember { mutableStateOf(prefs.getInt("rest_threshold_minutes", 60).toString()) }
    var eyesEnabled by remember { mutableStateOf(prefs.getBoolean("eyes_enabled", false)) }
    var screenCaptureMessage by remember { mutableStateOf("") }

    // 视觉API配置
    var visionApiUrl by remember { mutableStateOf(prefs.getString("vision_api_url", "") ?: "") }
    var visionApiKey by remember { mutableStateOf(prefs.getString("vision_api_key", "") ?: "") }
    var visionModel by remember { mutableStateOf(prefs.getString("vision_model", "") ?: "") }
    var visionConfigMessage by remember { mutableStateOf("") }

    // 截屏授权
    val screenCaptureLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val resultData = result.data
        if (result.resultCode == Activity.RESULT_OK && resultData != null) {
            try {
                ScreenCaptureService.start(context, result.resultCode, resultData)
                screenCaptureMessage = "屏幕捕获已授权；授权仅在本次服务会话内有效"
            } catch (error: Exception) {
                screenCaptureMessage = "屏幕捕获服务启动失败：${error.javaClass.simpleName}"
            }
        } else {
            screenCaptureMessage = "未授权屏幕捕获，内置观察模块不会读取屏幕像素"
        }
    }

    var memoryMessage by remember { mutableStateOf("") }
    var mcpEnabled by remember { mutableStateOf(McpServiceController.isEnabled(context)) }
    var mcpReady by remember { mutableStateOf(McpService.instance?.nativeRuntimeReady() == true) }
    var mcpNotice by remember { mutableStateOf("") }
    LaunchedEffect(context) {
        while (true) {
            mcpEnabled = McpServiceController.isEnabled(context)
            mcpReady = McpService.instance?.nativeRuntimeReady() == true
            delay(1_000)
        }
    }
    val localMcpEndpoint = remember { McpLocalSecurity.endpoint(context) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            try {
                val bytes = CompanionMemoryStore(context.filesDir).exportJson()
                if (bytes != null) {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(bytes)
                    }
                    memoryMessage = "导出成功！"
                } else {
                    memoryMessage = "记忆库为空，无需导出"
                }
            } catch (e: Exception) {
                memoryMessage = "导出失败：${e.message}"
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                val input = context.contentResolver.openInputStream(uri) ?: error("memory_input_unavailable")
                CompanionMemoryStore(context.filesDir).importJson(input)
                memoryMessage = "导入成功！"
            } catch (e: Exception) {
                memoryMessage = "导入失败：文件格式不对"
            }
        }
    }


    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = section.title,
            fontSize = 28.sp,
            color = MaterialTheme.colorScheme.primary
        )
        Text(
            text = "内嵌陪伴功能 · Orbis 独立配置与授权。默认关闭，不读取旧独立应用配置。",
            fontSize = 14.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (section == BridgeSection.CONNECTION) {
        HorizontalDivider()
        BridgeRuntimeSection()
// ===== MCP服务 =====
        Text("陪伴服务（兼容 MCP）", fontSize = 18.sp)

        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = {
                val requested = if (McpServiceController.isEnabled(context)) {
                    McpServiceController.requestRecoveryIfEnabled(context, "user_recovery")
                } else {
                    McpServiceController.enableAndStart(context)
                }
                mcpEnabled = McpServiceController.isEnabled(context)
                mcpReady = McpService.instance?.nativeRuntimeReady() == true
                mcpNotice = if (requested) "已请求运行，以下方实时状态为准。"
                    else "暂未发起新请求：可能正在恢复、短暂冷却或被系统拒绝，请查看运行状态。"
            }, enabled = !mcpReady) {
                Text(if (mcpEnabled) "恢复运行" else "启动服务")
            }
            Spacer(modifier = Modifier.width(12.dp))
            Button(onClick = {
                mcpEnabled = false
                McpServiceController.disableAndStop(context)
                mcpReady = false
                mcpNotice = "已关闭运行意图；不会因打开页面或调用工具自动开启。"
            }, enabled = mcpEnabled) {
                Text("停止服务")
            }
        }
        Text(
            text = when {
                mcpReady -> "原生陪伴已就绪"
                mcpEnabled -> "已启用，但尚未就绪；打开 Orbis 会尝试恢复，也可点“恢复运行”。"
                else -> "运行意图：已停止"
            },
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (mcpNotice.isNotBlank()) Text(mcpNotice, fontSize = 12.sp)

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text("兼容 MCP 地址（仅供外部客户端；Orbis 原生无需填写）：", fontSize = 12.sp)
                Text(
                    text = localMcpEndpoint,
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(4.dp))
                OutlinedButton(onClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Orbis 陪伴功能 MCP", localMcpEndpoint))
                }) {
                    Text("复制本机私密 MCP 地址")
                }
                Text(
                    text = "当前 AI 启用原生陪伴工具后直接进程内调用，不需复制此地址。设备操作需启动陪伴服务及系统权限；离线记忆无需启动。这里仅保留外部 MCP 兼容：旧独立应用使用 5000，本模块使用 5001。兼容地址含私密凭证，勿分享。",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        HorizontalDivider()

        // ===== 权限管理 =====
        Text("权限管理", fontSize = 18.sp)
        Text("点击按钮直接跳转到对应设置页面", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        BridgePermissionRequests()

        OutlinedButton(onClick = {
            context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        }, modifier = Modifier.fillMaxWidth()) {
            Text("使用情况访问（屏幕时间必需）")
        }

        OutlinedButton(onClick = {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(context.packageName)) {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:${context.packageName}")
                }
                context.startActivity(intent)
            } else {
                context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }, modifier = Modifier.fillMaxWidth()) {
            Text("电池优化白名单（保活必需）")
        }

        OutlinedButton(onClick = {
            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            }
            context.startActivity(intent)
        }, modifier = Modifier.fillMaxWidth()) {
            Text("通知权限")
        }

        OutlinedButton(onClick = {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
            }
            context.startActivity(intent)
        }, modifier = Modifier.fillMaxWidth()) {
            Text("体力活动权限（步数）")
        }

        OutlinedButton(onClick = {
            val componentName = ComponentName(context, LockScreenReceiver::class.java)
            val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, componentName)
                putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, "允许 Orbis 在明确授权的工具操作中锁定屏幕")
            }
            context.startActivity(intent)
        }, modifier = Modifier.fillMaxWidth()) {
            Text("激活设备管理员（锁屏功能必需）")
        }

        OutlinedButton(onClick = {
            try {
                val intent = Intent().apply {
                    setClassName("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity")
                }
                context.startActivity(intent)
            } catch (_: Exception) {
                try {
                    val intent = Intent().apply {
                        setClassName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")
                    }
                    context.startActivity(intent)
                } catch (_: Exception) {
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:${context.packageName}")
                    }
                    context.startActivity(intent)
                }
            }
        }, modifier = Modifier.fillMaxWidth()) {
            Text("自启动管理（OPPO/小米等国产系统）")
        }
        OutlinedButton(onClick = {
            val intent = Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
            context.startActivity(intent)
        }, modifier = Modifier.fillMaxWidth()) {
            Text("通知使用权（音乐感知必需）")
        }

        HorizontalDivider()

        }

        if (section == BridgeSection.CONTEXT) DeviceContextSection()
        if (section == BridgeSection.LOCATION) LocationSafetySection(legacyAutomationReadOnly = legacyAutomationReadOnly)
        if (section == BridgeSection.SENTINEL) BridgeSentinelSection(legacyAutomationReadOnly = legacyAutomationReadOnly)
        if (section == BridgeSection.CONTROLS) BridgeInterventionSection()

// ===== 小L配置 =====
        if (section == BridgeSection.VISION || section == BridgeSection.REST) {
        if (legacyAutomationReadOnly) {
            BridgeLegacyAutomationReadOnlyCard(
                showVision = section == BridgeSection.VISION,
                collectionEnabled = eyesEnabled,
                aiName = aiName,
                userName = userName,
                relationship = relationship,
                personality = eyesPersonality,
                intervalMinutes = eyesInterval,
                restThresholdMinutes = restThreshold,
                onStopCollection = {
                    // Privacy stop only: never enable a legacy rule or change its authored content.
                    eyesEnabled = false
                    prefs.edit().putBoolean("eyes_enabled", false).apply()
                    McpService.refreshEyesTimer()
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                        ScreenCaptureService.stop(context)
                        screenCaptureMessage = "旧版自动采集已停止，屏幕捕获会话已结束"
                    }
                },
            )
        } else {
        Text("Orbis 内置视觉与休息提醒", fontSize = 18.sp)
        Text("视觉和连续使用提醒共用内置观察模块启用状态，实际运行还需启动本机服务；停止服务不会自动关闭所保存的开关。无需另装配套应用。", fontSize = 12.sp)

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("启用内置观察模块", fontSize = 14.sp)
            Spacer(modifier = Modifier.width(8.dp))
            Switch(
                checked = eyesEnabled,
                onCheckedChange = {
                    eyesEnabled = it
                    prefs.edit().putBoolean("eyes_enabled", it).apply()
                    McpService.refreshEyesTimer()
                    if (!it && Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                        ScreenCaptureService.stop(context)
                        screenCaptureMessage = "内置观察模块已关闭，屏幕捕获会话已停止"
                    }
                }
            )
        }

        if (section == BridgeSection.VISION) {
        OutlinedTextField(
            value = aiName,
            onValueChange = { aiName = it },
            label = { Text("AI名字（如：L、小黑）") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )

        OutlinedTextField(
            value = userName,
            onValueChange = { userName = it },
            label = { Text("你的昵称（如：宝宝）") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )

        OutlinedTextField(
            value = relationship,
            onValueChange = { relationship = it },
            label = { Text("你们的关系（如：老公、男朋友、闺蜜）") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )

        OutlinedTextField(
            value = eyesPersonality,
            onValueChange = { eyesPersonality = it },
            label = { Text("观察模块角色描述（自由填写）") },
            modifier = Modifier.fillMaxWidth(),
            minLines = 3,
            maxLines = 5
        )

        OutlinedTextField(
            value = eyesInterval,
            onValueChange = { eyesInterval = it },
            label = { Text("截屏间隔（分钟）") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )

        }
        if (section == BridgeSection.REST) {
        OutlinedTextField(
            value = restThreshold,
            onValueChange = { restThreshold = it },
            label = { Text("同一非聊天应用连续使用门槛（60–1440 分钟）") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            isError = restThreshold.toIntOrNull() !in 60..1440,
        )
        Text(
            "默认 60 分钟；Orbis 和 RikkaHub 整个应用豁免（不读取聊天内容区分会话）。" +
                "切换其他应用、锁屏后重新计时；系统面板不算应用时长。" +
                "需要已有的使用情况访问权限，未知时不提醒。门槛与截屏间隔独立；通知冷却当前固定为 30 分钟。",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        }
        Button(onClick = {
            prefs.edit()
                .putString("ai_name", aiName.trim())
                .putString("user_name", userName.trim())
                .putString("relationship", relationship.trim())
                .putString("eyes_personality", eyesPersonality.trim())
                .putInt("eyes_interval", (eyesInterval.toIntOrNull() ?: 30).coerceIn(1, 1440))
                .putInt("rest_threshold_minutes", (restThreshold.toIntOrNull() ?: 60).coerceIn(60, 1440))
                .apply()
            McpService.refreshEyesTimer()
        }, enabled = restThreshold.toIntOrNull() in 60..1440) {
            Text("保存观察配置")
        }
        }
        }

// 截屏授权
        if (section == BridgeSection.VISION) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            Text(
                "Android 10 及以下需要额外的系统屏幕捕获授权；系统会持续显示通知，停止服务或重启后需重新授权。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(onClick = {
                val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                screenCaptureLauncher.launch(manager.createScreenCaptureIntent())
            }, modifier = Modifier.fillMaxWidth()) {
                Text("授权旧版 Android 屏幕捕获")
            }
            if (screenCaptureMessage.isNotBlank()) {
                Text(
                    screenCaptureMessage,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        OutlinedButton(onClick = {
            val intent = Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
            context.startActivity(intent)
        }, modifier = Modifier.fillMaxWidth()) {
            Text("开启无障碍服务（内置截屏所需）")
        }


        HorizontalDivider()

// ===== 视觉API配置 =====
        Text("视觉API配置", fontSize = 18.sp)
        Text("旧版自动观察使用单独配置的视觉模型分析截图；不是额外应用。", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

        OutlinedTextField(
            value = visionApiUrl,
            onValueChange = { visionApiUrl = it },
            label = { Text("API地址（如：https://api.xxx.com/v1/chat/completions）") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )

        OutlinedTextField(
            value = visionApiKey,
            onValueChange = { visionApiKey = it },
            label = { Text("API Key") },
            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )

        OutlinedTextField(
            value = visionModel,
            onValueChange = { visionModel = it },
            label = { Text("模型名（如：gemini-2.5-flash）") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )

        Button(onClick = {
            val normalizedUrl = visionApiUrl.trim()
            if (!VisionApiEndpointPolicy.isAllowed(normalizedUrl)) {
                visionConfigMessage = "API 地址必须使用 HTTPS；只有本机 127.0.0.1/localhost 可使用 HTTP。"
            } else {
                prefs.edit()
                    .putString("vision_api_url", normalizedUrl)
                    .putString("vision_api_key", visionApiKey.trim())
                    .putString("vision_model", visionModel.trim())
                    .apply()
                visionConfigMessage = "API 配置已保存在 Orbis 本机沙箱（未验证连通性）"
            }
        }) {
            Text("保存API配置")
        }
        if (visionConfigMessage.isNotEmpty()) {
            Text(
                visionConfigMessage,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        HorizontalDivider()
        }

        // ===== 城市设置 =====
        if (section == BridgeSection.LOCAL) {
        Text("天气城市", fontSize = 18.sp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = city,
                onValueChange = { city = it },
                label = { Text("城市名或纬度,经度") },
                modifier = Modifier.weight(1f),
                singleLine = true
            )
            Spacer(modifier = Modifier.width(8.dp))
            Button(onClick = {
                prefs.edit().putString("city", city.trim()).apply()
            }) {
                Text("保存")
            }
        }
        Text(
            text = "使用 wttr.in；连接异常时尝试 Open-Meteo。重名城市请加省份或国家，也可填纬度,经度。不会自动使用手机定位。",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        HorizontalDivider()

        // ===== 纪念日管理 =====
        Text("纪念日", fontSize = 18.sp)

        if (anniversaryState.error != null) {
            Text(anniversaryErrorMessage(anniversaryState.error), color = MaterialTheme.colorScheme.error)
        } else if (anniversaries.isEmpty()) {
            Text("暂无纪念日", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            val sorted = anniversaries.withIndex().sortedByDescending { it.value.pinned }
            LazyColumn(modifier = Modifier.heightIn(max = 340.dp)) {
                itemsIndexed(sorted) { _, indexed ->
                    val ann = indexed.value
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text((if (ann.pinned) "📌 " else "") + ann.name, fontSize = 14.sp)
                            Text(anniversaryDisplay(ann, anniversaryToday), fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (ann.type == "countdown") {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Switch(checked = ann.repeatYearly, enabled = !anniversarySaving,
                                        onCheckedChange = { yearly -> updateAnniversaries({
                                            anniversaryStore.edit(indexed.index, ann, repeatYearly = yearly)
                                        }) })
                                    Text("每年重复", fontSize = 14.sp)
                                }
                            } else if (ann.repeatYearly) {
                                Text("正计时累计天数；已选的年度偏好仅倒计时生效", fontSize = 12.sp)
                            }
                            Row {
                                TextButton(enabled = !anniversarySaving, onClick = { updateAnniversaries({
                                    anniversaryStore.edit(indexed.index, ann, pinned = !ann.pinned)
                                }) }) { Text(if (ann.pinned) "取消置顶" else "置顶") }
                                TextButton(enabled = !anniversarySaving, onClick = { updateAnniversaries({
                                    anniversaryStore.edit(indexed.index, ann, delete = true)
                                }) }) { Text("删除") }
                            }
                        }
                    }
                }
            }
        }
        Text("每年重复仅用于倒计时：当天为0天；2月29日在非闰年按2月28日。不自动设提醒。",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (anniversaryMessage.isNotEmpty()) Text(anniversaryMessage, fontSize = 12.sp)

        Text("添加纪念日：", fontSize = 14.sp)
        OutlinedTextField(
            value = newAnnName,
            onValueChange = { newAnnName = it },
            label = { Text("名称（如：在一起）") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = newAnnDate,
                onValueChange = { newAnnDate = it },
                label = { Text("日期（2026-7-10 或 2026-07-10 均可）") },
                modifier = Modifier.weight(1f),
                singleLine = true
            )
            OutlinedButton(onClick = { showDatePicker = true }) {
                Text("选日期")
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            RadioButton(
                selected = newAnnType == "countup",
                onClick = { newAnnType = "countup" }
            )
            Text("正计时（第X天）", fontSize = 14.sp)
            Spacer(modifier = Modifier.width(16.dp))
            RadioButton(
                selected = newAnnType == "countdown",
                onClick = { newAnnType = "countdown" }
            )
            Text("倒计时（还有X天）", fontSize = 14.sp)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = newAnnRepeatYearly, enabled = newAnnType == "countdown" && !anniversarySaving,
                onCheckedChange = { newAnnRepeatYearly = it })
            Text("每年重复（仅倒计时生效）", fontSize = 14.sp)
        }
        if (newAnnType == "countup") Text("正计时从起始日第1天持续累计；年度偏好保留，切到倒计时才生效。", fontSize = 12.sp)
        Button(enabled = !anniversarySaving && anniversaryState.error == null, onClick = {
            val name = newAnnName
            val date = newAnnDate
            val type = newAnnType
            val yearly = newAnnRepeatYearly
            updateAnniversaries({ anniversaryStore.set(name, date, type, yearly) }) {
                // Do not clear text the human edited while an asynchronous save completed.
                if (newAnnName == name && newAnnDate == date) {
                    newAnnName = ""
                    newAnnDate = ""
                }
            }
        }) { Text("保存（同名同日期更新）") }
        if (showDatePicker) {
            val datePickerState = rememberDatePickerState()
            DatePickerDialog(
                onDismissRequest = { showDatePicker = false },
                confirmButton = {
                    TextButton(onClick = {
                        datePickerState.selectedDateMillis?.let { millis ->
                            newAnnDate = java.time.Instant.ofEpochMilli(millis)
                                .atZone(java.time.ZoneOffset.UTC)
                                .toLocalDate()
                                .toString()
                        }
                        showDatePicker = false
                    }) { Text("确定") }
                },
                dismissButton = {
                    TextButton(onClick = { showDatePicker = false }) { Text("取消") }
                }
            ) {
                DatePicker(state = datePickerState, showModeToggle = false)
            }
        }
        HorizontalDivider()

// ===== 记忆库管理 =====
        Text("记忆库", fontSize = 18.sp)
        Text("这里只包含陪伴功能的本地记忆，不含 ST 记忆。导出文件可能包含私人内容；导入会覆盖当前陪伴功能的本地记忆。", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = {
                exportLauncher.launch("Orbis-memory.json")
            }) {
                Text("导出记忆库")
            }
            OutlinedButton(onClick = {
                importLauncher.launch(arrayOf("application/json"))
            }) {
                Text("导入记忆库")
            }
        }

        if (memoryMessage.isNotEmpty()) {
            Text(memoryMessage, fontSize = 14.sp, color = MaterialTheme.colorScheme.primary)
        }
        }

        Spacer(modifier = Modifier.height(32.dp))
    }
}
