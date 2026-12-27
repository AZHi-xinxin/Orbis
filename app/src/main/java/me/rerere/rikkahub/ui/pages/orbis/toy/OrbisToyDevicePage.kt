package me.rerere.rikkahub.ui.pages.orbis.toy

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.HelpCircle
import me.rerere.rikkahub.data.orbis.toy.OrbisToyController
import me.rerere.rikkahub.data.orbis.toy.ToyNearbyDevice
import me.rerere.rikkahub.data.orbis.toy.ToyProfile
import me.rerere.rikkahub.data.orbis.toy.YutuControlContract
import me.rerere.rikkahub.data.orbis.toy.lab.ToyLabController
import me.rerere.rikkahub.ui.pages.orbis.OrbisPageHeader
import me.rerere.rikkahub.ui.pages.orbis.OrbisPageSurface
import me.rerere.rikkahub.ui.pages.orbis.OrbisTheme

/** Single device-management entry. Opening the page never requests a permission or scans. */
@Composable
fun OrbisToyDevicePage(onBack: () -> Unit, toolSettings: @Composable () -> Unit = {}) {
    var showLab by remember { mutableStateOf(false) }
    if (showLab) { OrbisToyLabPage(onBack = { showLab = false }); return }
    val context = LocalContext.current
    val controller = remember(context) { OrbisToyController.get(context) }
    val state by controller.state.collectAsState()
    val discovery by controller.discovery.collectAsState()
    val labController = remember(context) { ToyLabController.get(context) }
    val labState by labController.state.collectAsState()
    val scope = rememberCoroutineScope()
    var permissionMessage by remember { mutableStateOf<String?>(null) }
    var selection by remember { mutableStateOf<ToyNearbyDevice?>(null) }
    var showHelpDialog by remember { mutableStateOf(false) }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (controller.hasScanPermissions()) { permissionMessage = null; controller.startScan() }
        else permissionMessage = "还没拿到附近蓝牙权限，暂时没法扫描新设备；已经连上的设备不受影响。"
    }
    DisposableEffect(controller) { onDispose { controller.stopScan() } }
    OrbisPageSurface {
        val colors = OrbisTheme.colors
        Scaffold(containerColor = Color.Transparent, contentColor = colors.ink, topBar = {
            OrbisPageHeader(
                title = "蓝牙 Toy",
                subtitle = "手机蓝牙直连 · 手动选设备",
                navigationIcon = { TextButton(onClick = onBack) { Text("返回") } },
                actions = {
                    Surface(
                        shape = CircleShape,
                        color = colors.raisedPanel,
                        border = BorderStroke(1.dp, colors.border.copy(alpha = 0.65f)),
                    ) {
                        IconButton(
                            onClick = { showHelpDialog = true },
                            modifier = Modifier.size(38.dp).testTag("toy-device-help"),
                        ) {
                            Icon(HugeIcons.HelpCircle, contentDescription = "使用说明", modifier = Modifier.size(20.dp), tint = colors.accent)
                        }
                    }
                },
                modifier = Modifier.statusBarsPadding(),
            )
        }) { insets ->
            LazyColumn(
                Modifier.fillMaxSize().padding(insets),
                contentPadding = PaddingValues(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                item("connection") {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(22.dp),
                        color = colors.panel,
                        border = BorderStroke(1.dp, colors.border.copy(alpha = 0.65f)),
                    ) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text(state.deviceName ?: "尚未连接设备", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = colors.ink)
                                if (state.connected) {
                                    Surface(shape = RoundedCornerShape(999.dp), color = colors.accent.copy(alpha = 0.14f)) {
                                        Text("已连 ${state.deviceNames.size} 台", Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                            style = MaterialTheme.typography.labelSmall, color = colors.accent)
                                    }
                                }
                            }
                            if (state.message.isNotBlank()) {
                                Text(state.message, style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
                            }
                            if (state.requestedIntensity != null) {
                                Text("当前运行中：${state.level} 档（持续到停止）", style = MaterialTheme.typography.bodySmall, color = colors.accent)
                            }
                            state.requestedYutuStrength?.let { strength ->
                                state.durationSeconds?.let { seconds ->
                                    Text("YUTU 运行中：强度 $strength · 本次 ${YutuControlContract.durationLabel(seconds)}（到时间自动断开）",
                                        style = MaterialTheme.typography.bodySmall, color = colors.accent)
                                }
                            }
                            if (state.physicalStopUncertain) {
                                Text("无法确认实物是否已经停下，请顺手检查实体开关。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Button(
                                    modifier = Modifier.weight(1f),
                                    enabled = !discovery.connecting && !discovery.scanning,
                                    onClick = {
                                        if (controller.hasScanPermissions()) controller.startScan()
                                        else permissions.launch(OrbisToyController.requiredScanPermissions())
                                    },
                                ) {
                                    Text(if (discovery.connecting) "正在连接…" else if (discovery.scanning) "扫描中…" else "扫描并连接设备")
                                }
                                if (discovery.scanning) {
                                    OutlinedButton(onClick = controller::stopScan) { Text("停止扫描") }
                                }
                            }
                            if (state.connected || state.requestedIntensity != null || state.requestedYutuStrength != null) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    OutlinedButton(modifier = Modifier.weight(1f), onClick = { scope.launch { controller.stop() } }) { Text("停止") }
                                    OutlinedButton(modifier = Modifier.weight(1f), onClick = { controller.stopAndDisconnect() }) { Text("停止并断开") }
                                }
                            }
                            permissionMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                            if (discovery.message.isNotBlank()) Text(discovery.message, style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
                        }
                    }
                }
                items(discovery.devices, key = { it.selectionId }) { device ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp),
                        color = colors.panel,
                        border = BorderStroke(1.dp, colors.border.copy(alpha = 0.65f)),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(device.name, style = MaterialTheme.typography.titleSmall, color = colors.ink)
                                Text("设备尾号 ${device.suffix}", style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
                                if (device.yutuV2) Text("YUTU V2 · 停止会自动断开", style = MaterialTheme.typography.labelSmall, color = colors.accent)
                            }
                            Button(enabled = !discovery.connecting, onClick = { selection = device }) {
                                Text("连接")
                            }
                        }
                    }
                }
                item("custom-lab") {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(22.dp),
                        color = colors.panel,
                        border = BorderStroke(1.dp, colors.border.copy(alpha = 0.65f)),
                    ) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("自定义设备调试台", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = colors.ink)
                            Text("不是默认内置型号，或想用自定义多档位 / 精细控制时，点这里连接测试；本机试过能正常停机后，就能开启「持续控制模式」交给 AI 连续操作。",
                                style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
                            if (labState.connected) {
                                Text(
                                    "调试台当前已连接：${labState.archive?.report?.name ?: "自定义设备"}。若改用上方原直连，可先点下方停止并断开调试台。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.accent,
                                )
                                OutlinedButton(
                                    onClick = { scope.launch { labController.stop() } },
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text("停止并断开调试台") }
                            }
                            OutlinedButton(onClick = { showLab = true }, modifier = Modifier.fillMaxWidth()) { Text("进入自定义设备调试台") }
                        }
                    }
                }
                item("tool-settings") {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(22.dp),
                        color = colors.panel,
                        border = BorderStroke(1.dp, colors.border.copy(alpha = 0.65f)),
                    ) {
                        Column(Modifier.padding(14.dp)) {
                            toolSettings()
                        }
                    }
                }
            }
        }
    }
    if (showHelpDialog) {
        AlertDialog(
            onDismissRequest = { showHelpDialog = false },
            title = { Text("蓝牙 Toy 使用说明") },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("1. 怎么连接", fontWeight = FontWeight.SemiBold)
                    Text("点「扫描并连接设备」，在列表里选你自己的玩具。连上后不会自己乱动，等聊天里你同意授权后 AI 才能控制；如果换了连接的设备，需要重新授权。")
                    HorizontalDivider()
                    Text("2. 司沃康直连（0–5 档）", fontWeight = FontWeight.SemiBold)
                    Text("0 档是停止，1–5 档是 5 个固定档位。支持同时连多台同协议设备；启动后会一直运行直到你或 AI 停止，切到后台不会主动断线。")
                    HorizontalDivider()
                    Text("3. YUTU V2 直连（扶潮 TO-G9）", fontWeight = FontWeight.SemiBold)
                    Text("目前一次只能连一台，支持强度档位（1/2/3/5/10/20/50/100）和定时（5 分钟到 1 小时）。\n注意：YUTU 发 0 不是停止！点停止、AI 停止或倒计时结束时，会自动断开蓝牙，下次要用需要重新点连接。")
                    HorizontalDivider()
                    Text("4. 自定义设备调试台", fontWeight = FontWeight.SemiBold)
                    Text("如果手里的设备不在内置列表，或想导入/测试更丰富的档位，请进「自定义设备调试台」。先短试一次并确认实物能停住，就能在「档案」页打开「正式使用 · 持续控制模式」，之后 AI 可以连续切档、不断连、也不用每次弹确认。")
                    HorizontalDivider()
                    Text("5. 安全与说明", fontWeight = FontWeight.SemiBold)
                    Text("手机锁屏休眠、蓝牙断线或后台被系统清理时，软件没法保证一定及时停机，请始终保持设备实体开关在手边。\n（注：旧版 ADB 方式仍在 MCP 里单独管理，不走这里。）")
                }
            },
            confirmButton = { TextButton(onClick = { showHelpDialog = false }) { Text("知道了") } },
        )
    }
    selection?.let { selected ->
        AlertDialog(
            onDismissRequest = { selection = null },
            title = { Text("连接这台设备？") },
            text = {
                Text(
                    if (selected.yutuV2) {
                        "${selected.name}（尾号 ${selected.suffix}）\n请确认是你自己的设备。连上后不会自动运行，停止或到时间会自动断开蓝牙，下次需要手动重连。"
                    } else {
                        "${selected.name}（尾号 ${selected.suffix}）\n请确认这是你自己的设备。" +
                            if (state.profile == ToyProfile.SVAKOM && state.requestedIntensity != null) {
                                "当前正在 ${state.level} 档运行，新连入的同类型设备也会同步当前档位。"
                            } else {
                                "连上后不会自动启动，等收到控制指令才会开始。"
                            }
                    }
                )
            },
            confirmButton = { TextButton(onClick = { selection = null; controller.connectSelected(selected.selectionId) }) { Text("确认连接") } },
            dismissButton = { TextButton(onClick = { selection = null }) { Text("取消") } },
        )
    }
}
