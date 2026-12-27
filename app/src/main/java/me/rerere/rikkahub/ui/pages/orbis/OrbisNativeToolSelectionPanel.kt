package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lover.connect.ui.components.StarSwitch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.local.withNativeToolSelection
import me.rerere.rikkahub.data.datastore.SettingsStore
import org.koin.compose.koinInject

internal enum class OrbisNativeToolSection { COMPANION, TOY, GARDEN }

/** One selection surface in each existing feature home. Never starts a service or connects a device. */
@Composable
internal fun OrbisNativeToolSelectionPanel(section: OrbisNativeToolSection) {
    val store = koinInject<SettingsStore>()
    val settings by store.settingsFlow.collectAsStateWithLifecycle()
    val assistant = settings.assistants.firstOrNull { it.id == settings.assistantId }
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val options = when (section) {
        OrbisNativeToolSection.COMPANION -> listOf(LocalToolOption.CompanionDevice, LocalToolOption.CompanionMemory)
        OrbisNativeToolSection.TOY -> listOf(LocalToolOption.BluetoothToy)
        OrbisNativeToolSection.GARDEN -> listOf(LocalToolOption.LocalGarden, LocalToolOption.LocalReading, LocalToolOption.LocalSoup)
    }
    OrbisNativeToolSelectionCard(
        assistantName = assistant?.name?.ifBlank { "未命名 AI" } ?: "未选择 AI",
        options = options,
        selected = assistant?.localTools.orEmpty(),
        canEdit = !settings.init && assistant != null && !saving,
        error = error,
    ) { option, enabled ->
        val identity = assistant?.id ?: return@OrbisNativeToolSelectionCard
        saving = true
        error = null
        scope.launch {
            try {
                // Persist the explicit click even if this page is closed while DataStore writes.
                withContext(NonCancellable) {
                    store.update { current -> current.withNativeToolSelection(identity, option, enabled) }
                }
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (_: Exception) { error = "工具选用未确认保存成功，请重试。没有执行任何工具。"
            } finally { saving = false }
        }
    }
}

@Composable
internal fun OrbisNativeToolSelectionCard(
    assistantName: String,
    options: List<LocalToolOption>,
    selected: List<LocalToolOption>,
    canEdit: Boolean,
    error: String? = null,
    onToggle: (LocalToolOption, Boolean) -> Unit,
) {
    val colors = OrbisTheme.colors
    OrbisInterfaceSurface("card", shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("给 $assistantName 的原生工具", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val columns = if (maxWidth >= 300.dp && LocalDensity.current.fontScale <= 1.3f) 2 else 1
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                options.chunked(columns).forEach { row ->
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { option ->
                val (title, hint, tag) = when (option) {
                    LocalToolOption.CompanionDevice -> Triple("手机与陪伴", "锁应用、看屏幕、闹钟等手机原生能力，免配 MCP。", "companion")
                    LocalToolOption.CompanionMemory -> Triple("离线记忆", "只保存在本机的离线记忆，不依赖云端服务。", "memory")
                    LocalToolOption.BluetoothToy -> Triple("蓝牙 Toy", "查看状态并控制你在此页已连接的蓝牙设备。", "toy")
                    LocalToolOption.LocalGarden -> Triple("本地后花园", "查阅本机共用花园，经你确认后可写日记与心愿。", "garden")
                    LocalToolOption.LocalReading -> Triple("本地藏书阁", "默认可读导入书库片段，点亮后可经确认追加批注。", "reading")
                    LocalToolOption.LocalSoup -> Triple("本地海龟汤", "默认可读汤面进度，点亮后可经确认参与提问推理。", "soup")
                    else -> throw IllegalArgumentException("Unsupported native tool selection")
                }
                Surface(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(0.8.dp, colors.border.copy(alpha = 0.55f)),
                ) {
                    Column(
                        Modifier.fillMaxSize().padding(12.dp),
                        verticalArrangement = Arrangement.SpaceBetween,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
                            Text(hint, fontSize = 11.sp, lineHeight = 16.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                        }
                        Spacer(Modifier.height(8.dp))
                        StarSwitch(checked = option in selected, enabled = canEdit,
                        onCheckedChange = { onToggle(option, it) },
                        modifier = Modifier.testTag("native-tool-toggle-$tag").semantics { contentDescription = title })
                    }
                }
                }
                if (row.size < columns) Spacer(Modifier.weight(1f))
                }
                }
                }
            }
            OrbisCollapsibleHint(
                summary = "只读查询无需弹窗，写入操作仍会先经你确认。",
                detail = "工具选用与执行批准分开；只读查询无需逐次确认，写入可选择「此次允许／以后允许」。所有内容仅按需发给当前聊天模型，不自动读远端、私聊或工作区；系统权限仍由你手动授予。",
            )
            if (error != null) Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
    }
}
