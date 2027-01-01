package me.rerere.rikkahub.ui.pages.setting

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.net.toUri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkahub.ui.pages.setting.OrbisSettingsTopBar as LargeFlexibleTopAppBar
import me.rerere.rikkahub.ui.pages.setting.OrbisSettingsScaffold as Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import com.lover.connect.ui.components.StarSwitch as Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import me.rerere.common.android.appTempFolder
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Image02
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.orbis.contact.OrbisContactPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import me.rerere.rikkahub.ui.components.ai.useCropLauncher
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkahub.ui.components.ui.permission.PermissionNotification
import me.rerere.rikkahub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkahub.ui.floating.FLOATING_CARD_MAX_OPACITY
import me.rerere.rikkahub.ui.floating.FLOATING_CARD_MIN_OPACITY
import me.rerere.rikkahub.ui.floating.LoadedPopupSkin
import me.rerere.rikkahub.ui.floating.OrbisFloatingCardPreset
import me.rerere.rikkahub.ui.floating.OrbisFloatingTextColorOption
import me.rerere.rikkahub.ui.floating.OrbisPopupSkinPreviewCard
import me.rerere.rikkahub.ui.floating.PopupSkinStore
import me.rerere.rikkahub.ui.floating.resetOrbisFloatingPanelBoundsPrefs
import me.rerere.rikkahub.ui.floating.resolveOrbisFloatingCardStyle
import me.rerere.rikkahub.ui.theme.CustomColors
import kotlinx.coroutines.Dispatchers
import me.rerere.rikkahub.utils.plus
import me.rerere.rikkahub.utils.toLocalDateTime
import org.koin.androidx.compose.koinViewModel
import java.io.File
import java.time.Instant
import kotlin.math.roundToInt

private val UPDATE_PAUSE_DAY_OPTIONS = listOf(7, 14, 21)
private const val MILLIS_PER_DAY = 24 * 60 * 60 * 1_000L

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingPreferencesNotificationPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    var displaySetting by remember(settings) { mutableStateOf(settings.displaySetting) }
    var showUpdatePauseDialog by remember { mutableStateOf(false) }
    var selectedUpdatePauseDays by remember { mutableStateOf(UPDATE_PAUSE_DAY_OPTIONS.first()) }
    val settingsStore = koinInject<SettingsStore>()
    val filesManager = koinInject<FilesManager>()
    val context = LocalContext.current
    var bubbleAvatarTempFile by remember { mutableStateOf<File?>(null) }
    var floatingBoundsResetNotice by remember { mutableStateOf(false) }
    var canDrawOverlays by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        canDrawOverlays = Settings.canDrawOverlays(context)
    }
    fun openOverlayPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            "package:${context.packageName}".toUri(),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }
    val contactScope = rememberCoroutineScope()
    var contactSaving by remember { mutableStateOf(false) }
    var contactError by remember { mutableStateOf<String?>(null) }

    fun updateContact(transform: (OrbisContactPreferences) -> OrbisContactPreferences) {
        contactScope.launch {
            contactSaving = true
            contactError = null
            try { withContext(NonCancellable) { settingsStore.updateOrbisContact(transform) } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { contactError = "联系设置未保存，请重试。" }
            finally { contactSaving = false }
        }
    }

    fun updateDisplaySetting(setting: DisplaySetting) {
        displaySetting = setting
        vm.updateSettings(settings.copy(displaySetting = setting))
    }

    fun updateFloatingBubbleAvatar(newUri: String?) {
        val previous = displaySetting.floatingChatBubbleAvatarUri?.trim().orEmpty()
        val normalized = newUri?.trim()?.takeIf { it.isNotEmpty() }
        updateDisplaySetting(displaySetting.copy(floatingChatBubbleAvatarUri = normalized))
        if (previous.isNotEmpty() && previous != normalized) {
            runCatching { filesManager.deleteChatFiles(listOf(previous.toUri())) }
        }
    }

    val (_, launchBubbleAvatarCrop) = useCropLauncher(
        onCroppedImageReady = { croppedUri ->
            val saved = filesManager.createChatFilesByContents(listOf(croppedUri)).firstOrNull()
            if (saved != null) {
                updateFloatingBubbleAvatar(saved.toString())
            }
        },
        onCleanup = {
            bubbleAvatarTempFile?.delete()
            bubbleAvatarTempFile = null
        },
        aspectRatio = 1f to 1f,
        freeStyleCropEnabled = false,
    )

    val bubbleAvatarPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent(),
    ) { uri: Uri? ->
        uri?.let { selectedUri ->
            val tempFile = File(context.appTempFolder, "floating_bubble_pick_${System.currentTimeMillis()}.jpg")
            runCatching {
                context.contentResolver.openInputStream(selectedUri)?.use { input ->
                    tempFile.outputStream().use { output -> input.copyTo(output) }
                } ?: error("Failed to open input stream for $selectedUri")
                bubbleAvatarTempFile?.delete()
                bubbleAvatarTempFile = tempFile
                launchBubbleAvatarCrop(tempFile.toUri())
            }.onFailure {
                tempFile.delete()
                launchBubbleAvatarCrop(selectedUri)
            }
        }
    }

    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val updateChecksEnabled =
        displaySetting.updateCheckDisabledUntilEpochMillis <= System.currentTimeMillis()

    val permissionState = rememberPermissionState(
        permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) setOf(
            PermissionNotification
        ) else emptySet(),
    )
    PermissionManager(permissionState = permissionState)

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = {
                    Text(stringResource(R.string.setting_page_preferences_notification))
                },
                navigationIcon = {
                    BackButton()
                },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor
    ) { contentPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = contentPadding + PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                CardGroup(
                    modifier = Modifier.padding(horizontal = 8.dp),
                ) {
                    item(
                        onClick = {
                            selectedUpdatePauseDays = UPDATE_PAUSE_DAY_OPTIONS.first()
                            showUpdatePauseDialog = true
                        },
                        headlineContent = { Text(stringResource(R.string.setting_display_page_show_updates_title)) },
                        supportingContent = {
                            Text(
                                if (updateChecksEnabled) {
                                    stringResource(R.string.setting_update_reminder_enabled)
                                } else {
                                    stringResource(
                                        R.string.setting_update_reminder_paused_until,
                                        Instant.ofEpochMilli(displaySetting.updateCheckDisabledUntilEpochMillis)
                                            .toLocalDateTime(),
                                    )
                                }
                            )
                        },
                        trailingContent = {
                            Icon(HugeIcons.ArrowRight01, contentDescription = null)
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_notification_message_generated)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_notification_message_generated_desc)) },
                        trailingContent = {
                            Switch(
                                checked = displaySetting.enableNotificationOnMessageGeneration,
                                onCheckedChange = {
                                    if (it && !permissionState.allPermissionsGranted) {
                                        permissionState.requestPermissions()
                                    }
                                    updateDisplaySetting(displaySetting.copy(enableNotificationOnMessageGeneration = it))
                                }
                            )
                        },
                    )
                    if (displaySetting.enableNotificationOnMessageGeneration) {
                        item(
                            headlineContent = { Text(stringResource(R.string.setting_display_page_live_update_notification)) },
                            supportingContent = { Text(stringResource(R.string.setting_display_page_live_update_notification_desc)) },
                            trailingContent = {
                                Switch(
                                    checked = displaySetting.enableLiveUpdateNotification,
                                    onCheckedChange = {
                                        updateDisplaySetting(displaySetting.copy(enableLiveUpdateNotification = it))
                                    }
                                )
                            },
                        )
                    }
                    item(
                        headlineContent = { Text("应用内全局聊天悬浮窗") },
                        supportingContent = { Text("在设置、番外、市场、照片墙、社区、游戏等非主聊天界面右侧显示拉起小箭头，随时悬浮打开完整聊天窗；小箭头可沿右侧边上下拖动避开按钮。") },
                        trailingContent = {
                            Switch(
                                checked = displaySetting.enableInAppGlobalFloatingChat,
                                onCheckedChange = { enabled ->
                                    updateDisplaySetting(displaySetting.copy(enableInAppGlobalFloatingChat = enabled))
                                }
                            )
                        },
                    )
                    item(
                        headlineContent = { Text("Orbis 后台悬浮窗") },
                        supportingContent = { Text("切到后台时 AI 还在回复，在侧边显示当前窗口 AI 头像悬浮球；点开可查看进度、确认工具调用和快速回复。") },
                        trailingContent = {
                            Switch(
                                checked = displaySetting.enableFloatingChatWindow,
                                onCheckedChange = { enabled ->
                                    updateDisplaySetting(displaySetting.copy(enableFloatingChatWindow = enabled))
                                    if (enabled && !Settings.canDrawOverlays(context)) {
                                        openOverlayPermissionSettings()
                                    }
                                }
                            )
                        },
                    )
                    item(
                        headlineContent = { Text("回复中排队发送（不打断当前回复）") },
                        supportingContent = { Text("开启后，在聊天页或悬浮窗中趁 AI 回复时发新消息会先排入队列，等当前回复说完再自动发出；关闭时（默认）会立即插话并打断当前回复。") },
                        trailingContent = {
                            Switch(
                                checked = displaySetting.queueSendWhileGenerating,
                                onCheckedChange = { enabled ->
                                    updateDisplaySetting(displaySetting.copy(queueSendWhileGenerating = enabled))
                                },
                            )
                        },
                    )
                    if (displaySetting.enableFloatingChatWindow && !canDrawOverlays) {
                        item(
                            onClick = { openOverlayPermissionSettings() },
                            headlineContent = { Text("授予悬浮窗权限") },
                            supportingContent = { Text("尚未开启“显示在其他应用上层”权限，点此前往系统设置授予后即可弹出悬浮窗。") },
                            trailingContent = {
                                Icon(HugeIcons.ArrowRight01, contentDescription = null)
                            },
                        )
                    }
                    val customBubbleAvatar = displaySetting.floatingChatBubbleAvatarUri?.trim()?.takeIf { it.isNotEmpty() }
                    item(
                        onClick = { bubbleAvatarPickerLauncher.launch("image/*") },
                        headlineContent = { Text("后台悬浮球头像") },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    if (customBubbleAvatar != null) {
                                        "已设置单独悬浮球图片；切到后台时悬浮球固定显示此图，展开面板仍显示当前助手头像。"
                                    } else {
                                        "默认跟随当前窗口 AI 助手头像；点此可单独挑选一张图片作为后台悬浮球头像。"
                                    }
                                )
                                if (customBubbleAvatar != null) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TextButton(
                                            onClick = { bubbleAvatarPickerLauncher.launch("image/*") },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        ) {
                                            Text("更换图片")
                                        }
                                        TextButton(
                                            onClick = { updateFloatingBubbleAvatar(null) },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        ) {
                                            Text("恢复使用 AI 头像")
                                        }
                                    }
                                }
                            }
                        },
                        trailingContent = {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (customBubbleAvatar != null) {
                                    AsyncImage(
                                        model = customBubbleAvatar,
                                        contentDescription = "后台悬浮球自定义头像预览",
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                } else {
                                    Icon(
                                        imageVector = HugeIcons.Image02,
                                        contentDescription = "选择悬浮球头像",
                                        modifier = Modifier.size(20.dp),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        },
                    )
                    item(
                        headlineContent = { Text("后台悬浮回复窗外观与手势") },
                        supportingContent = {
                            val popupSkinStore = remember(context) { PopupSkinStore(context) }
                            val skinRevision by popupSkinStore.changes.collectAsState()
                            val installedSkins by produceState(initialValue = emptyList<LoadedPopupSkin>(), skinRevision) {
                                value = withContext(Dispatchers.IO) { runCatching { popupSkinStore.list() }.getOrDefault(emptyList()) }
                            }
                            val activeSkin = remember(displaySetting.floatingChatSkinId, installedSkins) {
                                val wantedId = displaySetting.floatingChatSkinId
                                if (wantedId.isNullOrBlank()) null else installedSkins.firstOrNull { it.id == wantedId }
                            }
                            val selectedPreset = OrbisFloatingCardPreset.fromKey(displaySetting.floatingChatStyle)
                            var previewBrightBackdrop by remember { mutableStateOf(false) }
                            val blurAvailable by produceState(false, context) {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                    val wm = context.getSystemService(android.view.WindowManager::class.java)
                                        ?: return@produceState
                                    val listener = java.util.function.Consumer<Boolean> { value = it }
                                    value = runCatching { wm.isCrossWindowBlurEnabled }.getOrDefault(false)
                                    if (runCatching { wm.addCrossWindowBlurEnabledListener(context.mainExecutor, listener) }.isSuccess) {
                                        awaitDispose { runCatching { wm.removeCrossWindowBlurEnabledListener(listener) } }
                                    }
                                }
                            }
                            val previewStyle = resolveOrbisFloatingCardStyle(
                                presetKey = selectedPreset.key,
                                userOpacityOverride = displaySetting.floatingChatOpacity,
                                userTextColorOverride = displaySetting.floatingChatTextColor,
                                hardwareBlurAvailable = blurAvailable,
                                activeSkin = activeSkin,
                            )
                            val opacityPercent = (previewStyle.effectiveOpacity * 100f).roundToInt()
                            val activeTextKey = OrbisFloatingTextColorOption.fromKey(displaySetting.floatingChatTextColor).key
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    "仅美化展开后的后台回复窗。拖动顶部移动，双击切换尺寸，拖动右下角缩放。",
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = if (activeSkin != null) "当前：${activeSkin.definition.name}（市场皮肤）" else "当前：${selectedPreset.label}",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    TextButton(
                                        onClick = { previewBrightBackdrop = !previewBrightBackdrop },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                    ) {
                                        Text(
                                            text = if (previewBrightBackdrop) "切夜色底预览" else "切白底图预览",
                                            style = MaterialTheme.typography.labelSmall,
                                        )
                                    }
                                }
                                OrbisPopupSkinPreviewCard(
                                    style = previewStyle,
                                    brightBackdrop = previewBrightBackdrop,
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    OrbisFloatingCardPreset.entries.forEach { preset ->
                                        val selected = activeSkin == null && preset == selectedPreset
                                        Surface(
                                            shape = RoundedCornerShape(999.dp),
                                            color = if (selected) {
                                                MaterialTheme.colorScheme.primaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.7f)
                                            },
                                            border = BorderStroke(
                                                width = if (selected) 1.2.dp else 0.8.dp,
                                                color = if (selected) {
                                                    MaterialTheme.colorScheme.primary
                                                } else {
                                                    MaterialTheme.colorScheme.outlineVariant
                                                },
                                            ),
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(999.dp))
                                                .clickable {
                                                    updateDisplaySetting(
                                                        displaySetting.copy(
                                                            floatingChatStyle = preset.key,
                                                            floatingChatSkinId = null,
                                                            floatingChatOpacity = null,
                                                            floatingChatTextColor = null,
                                                        )
                                                    )
                                                },
                                        ) {
                                            Text(
                                                text = preset.label,
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                                color = if (selected) {
                                                    MaterialTheme.colorScheme.onPrimaryContainer
                                                } else {
                                                    MaterialTheme.colorScheme.onSurfaceVariant
                                                },
                                                modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                                            )
                                        }
                                    }
                                    installedSkins.forEach { skin ->
                                        val selected = activeSkin?.id == skin.id
                                        Surface(
                                            shape = RoundedCornerShape(999.dp),
                                            color = if (selected) {
                                                MaterialTheme.colorScheme.primaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.7f)
                                            },
                                            border = BorderStroke(
                                                width = if (selected) 1.2.dp else 0.8.dp,
                                                color = if (selected) {
                                                    MaterialTheme.colorScheme.primary
                                                } else {
                                                    MaterialTheme.colorScheme.outlineVariant
                                                },
                                            ),
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(999.dp))
                                                .clickable {
                                                    updateDisplaySetting(
                                                        displaySetting.copy(
                                                            floatingChatSkinId = skin.id,
                                                            floatingChatOpacity = null,
                                                            floatingChatTextColor = null,
                                                        )
                                                    )
                                                },
                                        ) {
                                            Text(
                                                text = skin.definition.name,
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                                color = if (selected) {
                                                    MaterialTheme.colorScheme.onPrimaryContainer
                                                } else {
                                                    MaterialTheme.colorScheme.onSurfaceVariant
                                                },
                                                modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = activeSkin?.let { "官方配色 · 底色不透明度 ${(it.definition.opacity * 100).roundToInt()}%" }
                                        ?: if (previewStyle.finish != null) {
                                            val optical = if (blurAvailable) "实景柔焦" else "透色模式"
                                            "${selectedPreset.subtitle} · $optical · 底色不透明度 $opacityPercent%"
                                        } else selectedPreset.subtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (previewStyle.adjustable) {
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(
                                            text = "文字颜色（自动保底清晰可读）",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            OrbisFloatingTextColorOption.entries.forEach { option ->
                                                val selected = activeTextKey == option.key
                                                Surface(
                                                    shape = RoundedCornerShape(999.dp),
                                                    color = if (selected) {
                                                        MaterialTheme.colorScheme.primaryContainer
                                                    } else {
                                                        MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.7f)
                                                    },
                                                    border = BorderStroke(
                                                        width = if (selected) 1.2.dp else 0.8.dp,
                                                        color = if (selected) {
                                                            MaterialTheme.colorScheme.primary
                                                        } else {
                                                            MaterialTheme.colorScheme.outlineVariant
                                                        },
                                                    ),
                                                    modifier = Modifier
                                                        .clip(RoundedCornerShape(999.dp))
                                                        .semantics { contentDescription = "悬浮窗文字颜色 ${option.label}" }
                                                        .clickable {
                                                            updateDisplaySetting(
                                                                displaySetting.copy(
                                                                    floatingChatTextColor = if (option == OrbisFloatingTextColorOption.AUTO) null else option.key,
                                                                )
                                                            )
                                                        },
                                                ) {
                                                    Row(
                                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                                    ) {
                                                        if (option != OrbisFloatingTextColorOption.AUTO) {
                                                            Box(
                                                                modifier = Modifier
                                                                    .size(12.dp)
                                                                    .clip(CircleShape)
                                                                    .background(option.swatchColor)
                                                                    .border(0.8.dp, MaterialTheme.colorScheme.outline, CircleShape),
                                                            )
                                                        }
                                                        Text(
                                                            text = option.label,
                                                            style = MaterialTheme.typography.labelSmall,
                                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                                            color = if (selected) {
                                                                MaterialTheme.colorScheme.onPrimaryContainer
                                                            } else {
                                                                MaterialTheme.colorScheme.onSurfaceVariant
                                                            },
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            Text(
                                                text = "底材不透明度 $opacityPercent%",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurface,
                                            )
                                            if (displaySetting.floatingChatOpacity != null) {
                                                TextButton(
                                                    onClick = {
                                                        updateDisplaySetting(displaySetting.copy(floatingChatOpacity = null))
                                                    },
                                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                                ) {
                                                    Text("恢复默认", style = MaterialTheme.typography.labelSmall)
                                                }
                                            }
                                        }
                                        Slider(
                                            value = previewStyle.effectiveOpacity,
                                            onValueChange = { next ->
                                                val snapped = (next * 20f).roundToInt() / 20f
                                                updateDisplaySetting(
                                                    displaySetting.copy(
                                                        floatingChatOpacity = snapped.coerceIn(
                                                            FLOATING_CARD_MIN_OPACITY,
                                                            FLOATING_CARD_MAX_OPACITY,
                                                        )
                                                    )
                                                )
                                            },
                                            valueRange = FLOATING_CARD_MIN_OPACITY..FLOATING_CARD_MAX_OPACITY,
                                        )
                                    }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    TextButton(
                                        onClick = {
                                            resetOrbisFloatingPanelBoundsPrefs(context)
                                            floatingBoundsResetNotice = true
                                        },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    ) {
                                        Text("重置浮窗位置与大小")
                                    }
                                    if (floatingBoundsResetNotice) {
                                        Text(
                                            text = "已恢复默认位置与中窗尺寸",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                }
                            }
                        },
                    )
                }
            }
            item {
                CardGroup(modifier = Modifier.padding(horizontal = 8.dp)) {
                    item(
                        headlineContent = { Text("AI 通知自动朗读") },
                        supportingContent = { Text("默认关闭。只朗读 AI 本轮成功推送的陪伴通知，不读取其他应用、闹钟或旧通知。使用当前全局 TTS 声音和语速；网络 TTS 会将通知文字交给你选定的语音服务。") },
                        trailingContent = {
                            Switch(checked = settings.orbisContact.notificationAutoRead,
                                enabled = !contactSaving && !settings.init,
                                onCheckedChange = { value -> updateContact { it.copy(notificationAutoRead = value) } })
                        },
                    )
                    item(
                        headlineContent = { Text("锁屏也朗读（可能被旁人听见）") },
                        supportingContent = { Text("默认关闭；不开启时只在已解锁状态朗读。通话、闹钟、其他播放、静音或勿扰期间跳过，不积压补播。") },
                        trailingContent = {
                            Switch(checked = settings.orbisContact.notificationReadWhenLocked,
                                enabled = settings.orbisContact.notificationAutoRead && !contactSaving && !settings.init,
                                onCheckedChange = { value -> updateContact { it.copy(notificationReadWhenLocked = value) } })
                        },
                    )
                    item(
                        headlineContent = { Text("允许 AI 主动来电") },
                        supportingContent = { Text("仍需你接听后才开始通话。拒接后冷却 ${settings.orbisContact.rejectCooldownMinutes} 分钟，期间不重复打扰。") },
                        trailingContent = {
                            Switch(checked = settings.orbisContact.allowIncomingCalls,
                                enabled = !contactSaving && !settings.init,
                                onCheckedChange = { value -> updateContact { it.copy(allowIncomingCalls = value) } })
                        },
                    )
                }
            }
            contactError?.let { message ->
                item {
                    Surface(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                        shape = RoundedCornerShape(16.dp),
                        color = me.rerere.rikkahub.ui.pages.orbis.OrbisTheme.colors.panel,
                        border = BorderStroke(1.dp, me.rerere.rikkahub.ui.pages.orbis.OrbisTheme.colors.border.copy(alpha = 0.65f)),
                    ) {
                        Text(message, modifier = Modifier.padding(14.dp))
                    }
                }
            }
            item { OrbisIncomingCallHistoryButton() }
            item { OrbisRingtoneSettings() }
        }
    }

    if (showUpdatePauseDialog) {
        AlertDialog(
            onDismissRequest = { showUpdatePauseDialog = false },
            title = { Text(stringResource(R.string.setting_update_reminder_pause_title)) },
            text = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Text(stringResource(R.string.setting_update_reminder_pause_description))
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        UPDATE_PAUSE_DAY_OPTIONS.forEachIndexed { index, days ->
                            SegmentedButton(
                                selected = selectedUpdatePauseDays == days,
                                onClick = { selectedUpdatePauseDays = days },
                                shape = SegmentedButtonDefaults.itemShape(
                                    index = index,
                                    count = UPDATE_PAUSE_DAY_OPTIONS.size,
                                ),
                            ) {
                                Text(stringResource(R.string.setting_update_reminder_pause_days, days))
                            }
                        }
                    }
                    if (!updateChecksEnabled) {
                        TextButton(
                            onClick = {
                                updateDisplaySetting(
                                    displaySetting.copy(updateCheckDisabledUntilEpochMillis = 0L)
                                )
                                showUpdatePauseDialog = false
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.setting_update_reminder_resume_now))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        updateDisplaySetting(
                            displaySetting.copy(
                                updateCheckDisabledUntilEpochMillis =
                                    System.currentTimeMillis() + selectedUpdatePauseDays * MILLIS_PER_DAY,
                            )
                        )
                        showUpdatePauseDialog = false
                    }
                ) {
                    Text(stringResource(R.string.confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showUpdatePauseDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}
