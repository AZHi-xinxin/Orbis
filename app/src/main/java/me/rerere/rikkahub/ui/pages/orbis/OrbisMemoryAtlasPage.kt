package me.rerere.rikkahub.ui.pages.orbis

import me.rerere.rikkahub.data.model.appearanceForStyle
import me.rerere.rikkahub.ui.pages.orbis.LocalOrbisDeepSeekStyle

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.orbis.OrbisLocalMemoryAtlas
import me.rerere.rikkahub.data.orbis.localMemoryAtlas
import me.rerere.rikkahub.data.orbis.localMemoryAtlasStates
import me.rerere.rikkahub.data.orbis.localMemoryStateLabel
import me.rerere.rikkahub.data.orbis.memory.OrbisMemoryRepository
import me.rerere.rikkahub.data.orbis.memory.OrbisMemoryMetadata
import me.rerere.rikkahub.data.orbis.memoryRefAt
import me.rerere.rikkahub.data.orbis.integration.*
import org.koin.compose.koinInject
import me.rerere.rikkahub.data.orbis.OrbisMemoryAtlas as Atlas
import me.rerere.rikkahub.data.orbis.OrbisAtlasGalaxy as Galaxy
import me.rerere.rikkahub.data.orbis.OrbisAtlasDisplayMode
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.context.LocalSettings
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal val AtlasInk = Color(0xFFEDDFC8)
internal val AtlasGold = Color(0xFFD4B77C)

/** The atlas is a dark visualization; only the surrounding navigation wears the AI theme. */
@Composable
internal fun OrbisAtlasContentTheme(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalChatTheme provides null, LocalInterfaceTheme provides null,
        LocalOrbisDeepSeekStyle provides false, LocalContentColor provides AtlasInk) {
        OrbisVisualTheme(darkTheme = true, colors = OrbisPalette.Dark, content = content)
    }
}

@Composable internal fun atlasInk() = if (LocalInterfaceTheme.current != null) OrbisTheme.colors.ink else AtlasInk
@Composable internal fun atlasSecondary(legacy: Color) = if (LocalInterfaceTheme.current != null) OrbisTheme.colors.mutedInk else legacy
internal fun atlasVisibleStateColor(base: Color, background: Color?, ink: Color): Color =
    if (background != null && background.luminance() > .45f) lerp(base, ink, .65f) else base
@Composable internal fun atlasStateColor(base: Color) = atlasVisibleStateColor(base,
    OrbisTheme.colors.page.takeIf { LocalInterfaceTheme.current != null }, OrbisTheme.colors.ink)

internal enum class OrbisAtlasSource(val label: String) { LOCAL("本机"), ST("ST"), DEMO("演示") }

internal fun localMemoryAtlasColor(state: String): Color = when (state) {
    "pinned" -> Color(0xFFFFBF69)
    "conditional" -> Color(0xFF52D6C7)
    "static" -> Color(0xFFB6D4EF)
    "paused" -> Color(0xFF9296A5)
    else -> Color(0xFF9296A5)
}

/** Independent local/ST/demo metadata sources; no prose or content controls enter this page. */
@Composable
fun OrbisMemoryAtlasPage(hostVisible: Boolean = true, assistantIdOverride: String? = null,
    onNavigateBack: (() -> Unit)? = null) {
    val context = LocalContext.current.applicationContext
    BackHandler(enabled = onNavigateBack != null) { onNavigateBack?.invoke() }
    val settings = LocalSettings.current
    val owner = assistantIdOverride ?: settings.assistantId.toString()
    val knownOwner = settings.assistants.any { it.id.toString() == owner }
    val database = koinInject<AppDatabase>()
    val memories = remember(database) { OrbisMemoryRepository(database) }
    val displayPreferences = remember(context) { context.getSharedPreferences("orbis-atlas-presentation", android.content.Context.MODE_PRIVATE) }
    var displayMode by remember { mutableStateOf(OrbisAtlasDisplayMode.fromStored(displayPreferences.getString("display-mode", null))) }
    val connections = koinInject<OrbisIntegrationConnections>()
    val store = connections[OrbisIntegration.ST_ATLAS]
    val bootstrap by connections.atlasBootstrap.state.collectAsStateWithLifecycle()
    val connection by store.state.collectAsStateWithLifecycle()
    val summaryState by connections.atlasSummary.state.collectAsStateWithLifecycle()
    val canRead = connection.available && bootstrap.readAllowed
    val client = remember { OrbisAtlasClient() }
    var source by rememberSaveable { mutableStateOf(OrbisAtlasSource.LOCAL) }
    val showDemo = source == OrbisAtlasSource.DEMO
    var configure by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var snapshot by remember(connection.revision, bootstrap.phase) { mutableStateOf<Atlas.Snapshot?>(null) }
    var error by remember(connection.revision) { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var localSnapshot by remember(owner) { mutableStateOf<OrbisLocalMemoryAtlas?>(null) }
    var localError by remember(owner) { mutableStateOf<String?>(null) }
    var localLoading by remember(owner) { mutableStateOf(false) }
    var pendingDesireCount by remember(owner) { mutableIntStateOf(0) }
    val example = remember { Atlas.demo() }
    val graph: Atlas.Graph? = when (source) {
        OrbisAtlasSource.LOCAL -> localSnapshot.takeIf { knownOwner }
        OrbisAtlasSource.ST -> snapshot.takeIf { canRead }
        OrbisAtlasSource.DEMO -> example
    }
    val composition = remember(graph) { graph?.let(Galaxy::profile) }
    var yaw by rememberSaveable { mutableDoubleStateOf(-.3) }
    var pitch by rememberSaveable { mutableDoubleStateOf(-.62) }
    var zoom by rememberSaveable { mutableDoubleStateOf(1.0) }
    var paused by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf<Int?>(null) }
    var dragging by remember { mutableStateOf(false) }
    var clock by remember { mutableDoubleStateOf(0.0) }
    val systemReducedMotion = atlasSystemReducedMotion()
    val reducedMotion = LocalSettings.current.displaySetting.appearanceForStyle(LocalOrbisDeepSeekStyle.current).reduceMotion || systemReducedMotion
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var resumed by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, _ -> resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(connection.revision, canRead, source, refresh, resumed, hostVisible) {
        selected = null
        if (!resumed || !hostVisible || source != OrbisAtlasSource.ST || !canRead) { loading = false; return@LaunchedEffect }
        loading = true; error = null
        try {
            val credential = store.readCredential() ?: return@LaunchedEffect
            val loaded = client.load(credential)
            if (credential.revision == store.state.value.revision && store.state.value.available &&
                connections.atlasBootstrap.state.value.readAllowed) snapshot = loaded
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (failure: Exception) {
            error = when ((failure as? OrbisAtlasException)?.reason) {
                "unauthorized" -> "授权无效，请检查星盘专用 Token。"
                "endpoint_missing" -> "此地址没有星盘只读接口，请配置 ST 星盘服务。"
                "invalid_metadata" -> "服务返回的不是合规元信息，已拒绝显示。"
                else -> "暂时无法连接 ST，可稍后刷新；不会改用演示数据。"
            }
        } finally { loading = false }
    }
    LaunchedEffect(owner, knownOwner, source, refresh, resumed, hostVisible) {
        selected = null
        if (!resumed || !hostVisible || source != OrbisAtlasSource.LOCAL || !knownOwner) {
            localLoading = false
            return@LaunchedEffect
        }
        localLoading = true; localError = null
        try {
            localSnapshot = withContext(Dispatchers.IO) {
                val wishes = runCatching { me.rerere.rikkahub.data.orbis.desire.openDesires(context,owner).snapshot().entries }.getOrDefault(emptyList())
                pendingDesireCount = me.rerere.rikkahub.data.orbis.desire.pendingDesires(wishes,
                    memories.availableDesireParents(owner,wishes.map { it.memoryId }))
                val rows = memories.metadataSnapshot(owner, limit = 500)
                val counts = memories.stats(owner)
                localMemoryAtlas(rows, (counts.total - counts.deleted).coerceAtLeast(0))
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { localError = "本机元信息暂未读完；原记忆未改动。" }
        finally { localLoading = false }
    }
    val spectrumRevision = connection.revision
    val spectrum = snapshot.takeIf {
        source == OrbisAtlasSource.ST && knownOwner && resumed && hostVisible &&
            canRead && !loading && error == null && connection.error == null
    }
    val summaryActive = canRead && summaryState.loaded && summaryState.enabled &&
        !summaryState.unreadable && !summaryState.busy && resumed && hostVisible
    var roaming by remember(owner, spectrumRevision, bootstrap.phase, source, hostVisible, resumed, canRead, knownOwner) {
        mutableStateOf(false)
    }
    fun spectrumAuthorized() = spectrum != null && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        store.state.value.let { it.available && it.revision == spectrumRevision && it.error == null } &&
        connections.atlasBootstrap.state.value.readAllowed

    val referenceIndex = selected
    val copyReference: (() -> Unit)? = if (spectrum != null && referenceIndex != null) {
        {
            if (referenceIndex == selected && spectrum === snapshot && spectrumAuthorized()) {
                val copied = copyAtlasReference(context, spectrum.memoryRefAt(referenceIndex))
                Toast.makeText(context, if (copied) "已复制记忆引用" else "请刷新星图后重试", Toast.LENGTH_SHORT).show()
            }
        }
    } else null
    if (roaming && spectrum != null) {
        OrbisSpectrumView(
            snapshot = spectrum,
            authorized = ::spectrumAuthorized,
            summaryAuthorized = {
                spectrumAuthorized() &&
                    connections.atlasSummary.state.value.let { it.loaded && it.enabled && !it.unreadable && !it.busy }
            },
            summaryEnabled = summaryActive,
            loadSummary = { starId -> connections.atlasSummary.fetchSummary(spectrumRevision, starId) },
            loadOrbit = { starIds -> connections.atlasSummary.fetchOrbit(spectrumRevision, starIds) },
            onSummaryNotice = { message ->
                android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show()
            },
            close = { roaming = false },
        )
        return
    }
    fun camera() = Atlas.Camera(yaw, pitch, zoom)
    fun updateCamera(value: Atlas.Camera) { yaw = value.yaw; pitch = value.pitch; zoom = value.zoom }
    fun reset() { updateCamera(Atlas.Camera()); selected = null }
    val animate = displayMode == OrbisAtlasDisplayMode.LIGHTWEIGHT && graph != null && hostVisible && resumed && !paused && !reducedMotion && selected == null && !dragging
    LaunchedEffect(animate) {
        if (!animate) return@LaunchedEffect
        // A composition-owned frame loop: cancelled on pause, selection, touch, background or exit.
        // Throttle drawing to about 30fps; never catch up hidden/background time on resume.
        var last = 0L
        while (isActive) withFrameNanos { now ->
            if (last == 0L) last = now
            else if (now - last >= 30_000_000L) {
                val seconds = ((now - last) / 1_000_000_000.0).coerceAtMost(Atlas.MAX_FRAME_SECONDS)
                updateCamera(Atlas.advance(camera(), seconds))
                clock += seconds
                last = now
            }
        }
    }
    val motionLabel = when {
        displayMode == OrbisAtlasDisplayMode.GALAXY -> "银河静览 · 拖动旋转 · 双指缩放 · 轻触记忆星点"
        reducedMotion -> "减小动效已开启 · 可手动旋转"
        selected != null -> "已聚焦星点 · 关闭卡片继续漫游"
        paused -> "自转已暂停 · 可手动旋转"
        else -> "轻牵星云 · 松手归位 · 双指缩放 · 轻触星点"
    }
    OrbisInterfaceTheme { OrbisPageSurface {
        Scaffold(containerColor = Color(0xFF080A17),
            topBar = {
                OrbisPageHeader(title = "记忆星盘", subtitle = if (source == OrbisAtlasSource.LOCAL) "本机 · 状态、时间与标签族" else "${source.label} · 时间、类型与关联",
                    avatar = { Text("✦", fontSize = 21.sp) }, navigationIcon = {
                        if (onNavigateBack == null) BackButton()
                        else TextButton(onClick = onNavigateBack) { Text("返回", color = atlasInk()) }
                    },
                    actions = {
                        if (source == OrbisAtlasSource.ST) {
                            TextButton(
                                enabled = spectrum != null,
                                onClick = { selected = null; roaming = true }
                            ) { Text("星海漫游", maxLines = 1) }
                        }
                    },
                    modifier = Modifier.background(OrbisTheme.colors.page).statusBarsPadding())
            },
            bottomBar = { OrbisChatDock(currentLabel = "当前 星盘") },
        ) { padding ->
            OrbisAtlasContentTheme {
            BoxWithConstraints(Modifier.fillMaxSize().padding(padding)) {
                val compact = maxHeight < 490.dp
                // Keep every control reachable with large system text or a short/landscape viewport.
                // Normal portrait keeps the original inline metadata card; constrained layouts use a dialog.
                val constrained = maxHeight < 440.dp || LocalDensity.current.fontScale > 1.4f
                if (graph != null) OrbisMemoryAtlasCanvas(
                    demo = graph, camera = { camera() }, clock = { clock }, selected = selected,
                    motionLabel = motionLabel, motionAllowed = displayMode == OrbisAtlasDisplayMode.LIGHTWEIGHT && hostVisible && resumed && !paused && !reducedMotion,
                    onCamera = ::updateCamera, onSelected = { selected = it },
                    onDragging = { dragging = it }, onReset = ::reset,
                    onToggleMotion = { if (displayMode == OrbisAtlasDisplayMode.LIGHTWEIGHT) paused = !paused }, modifier = Modifier.fillMaxSize(),
                    displayMode = displayMode,
                    sourceDescription = if (source == OrbisAtlasSource.LOCAL) "本机助手记忆，只读元信息，不含正文或摘要" else null,
                    typeColor = if (source == OrbisAtlasSource.LOCAL) ::localMemoryAtlasColor else null,
                )
                if (source == OrbisAtlasSource.LOCAL && knownOwner) OrbisDesireGlow(pendingDesireCount,
                    hostVisible && resumed && !paused && !reducedMotion && selected == null && !dragging,
                    Modifier.fillMaxSize(), showLabel = false)
                Column(Modifier.align(Alignment.TopStart).fillMaxWidth().padding(top = if (compact) 16.dp else 25.dp)) {
                    Column(Modifier.padding(horizontal = 22.dp)) {
                        if (source == OrbisAtlasSource.LOCAL && pendingDesireCount > 0)
                            Text("${pendingDesireCount} 件想做的事", color = atlasSecondary(Color(0xFFE5C4C4)), fontSize = 11.sp)
                        Text("${source.label} · MEMORY ATLAS", color = atlasSecondary(Color(0xFFBAA484)), fontSize = 10.sp, lineHeight = 14.sp, letterSpacing = 2.sp)
                        if (!constrained) Text("记忆星盘", color = atlasInk(), fontSize = if (compact) 25.sp else 28.sp,
                            fontFamily = FontFamily.Serif, lineHeight = 36.sp, letterSpacing = 6.sp,
                            modifier = Modifier.padding(top = 9.dp, bottom = 7.dp).semantics { heading() })
                        Text(when (source) {
                            OrbisAtlasSource.LOCAL -> "本机助手记忆 · 仅当前 AI · 不含正文或摘要"
                            OrbisAtlasSource.ST -> "真实 ST · 只读元信息"
                            OrbisAtlasSource.DEMO -> "合成演示 · 非真实记忆"
                        }, color = atlasSecondary(Color(0xFFB6ACB2)), fontSize = 12.sp, lineHeight = 17.sp)
                        Text(when {
                            showDemo -> "56 个合成示例星点，不代表你的记忆"
                            source == OrbisAtlasSource.LOCAL && !knownOwner -> "此 AI 已不存在，未读取其他 AI 的记忆"
                            source == OrbisAtlasSource.LOCAL && localLoading -> "正在读取本机元信息快照…"
                            source == OrbisAtlasSource.LOCAL && localError != null ->
                                (if (localSnapshot != null) "保留上次快照 · " else "") + localError
                            source == OrbisAtlasSource.LOCAL -> localSnapshot?.let {
                                "${it.stars.size} 个星点 · ${it.edges.size} 条同标签连线" +
                                    if (it.truncated) " · 仅显示部分快照" else ""
                            } ?: "等待读取本机元信息"
                            connection.error != null -> "本机授权读取失败，请进入连接设置"
                            !bootstrap.readAllowed -> "授权待确认或已撤销 · 读取已暂停，请进入连接设置"
                            !connection.available -> "尚未启用连接 · 请配置星盘专用服务"
                            loading -> "正在读取元信息…"
                            error != null -> (if (snapshot != null) "保留上次快照 · " else "") + error
                            snapshot != null -> "${snapshot!!.stars.size} 个星点 · ${snapshot!!.edges.size} 条关联" +
                                (if (snapshot!!.truncated) " · 已达到显示上限" else "")
                            else -> "等待连接"
                        }, color = atlasSecondary(Color(0xFFB6ACB2)), fontSize = 11.sp, lineHeight = 16.sp,
                            modifier = Modifier.padding(top = 3.dp))
                        FlowRow {
                            OrbisAtlasSource.entries.forEach { target ->
                                TextButton(onClick = { source = target; selected = null }) {
                                    Text((if (source == target) "● " else "") + target.label, color = atlasInk())
                                }
                            }
                            if (source == OrbisAtlasSource.ST) TextButton(onClick = { configure = true }) { Text("连接设置", color = atlasInk()) }
                            TextButton(onClick = { refresh++ }, enabled = when (source) {
                                OrbisAtlasSource.LOCAL -> knownOwner && !localLoading
                                OrbisAtlasSource.ST -> canRead && !loading
                                OrbisAtlasSource.DEMO -> false
                            }) { Text("刷新", color = atlasInk()) }
                        }
                    }
                    Row(Modifier.align(Alignment.End).padding(end = 10.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = {
                            displayMode = if (displayMode == OrbisAtlasDisplayMode.LIGHTWEIGHT) OrbisAtlasDisplayMode.GALAXY else OrbisAtlasDisplayMode.LIGHTWEIGHT
                            displayPreferences.edit().putString("display-mode", displayMode.storedValue).apply()
                            reset()
                        }, modifier = Modifier.semantics { contentDescription = "切换星图外观，当前${if (displayMode == OrbisAtlasDisplayMode.GALAXY) "银河" else "轻量"}" }) {
                            Text(if (displayMode == OrbisAtlasDisplayMode.GALAXY) "银河 ▾" else "轻量 ▾", color = atlasInk())
                        }
                        AtlasControl(if (paused) "▷" else "Ⅱ", if (paused) "继续星盘自转" else "暂停星盘自转",
                            enabled = !reducedMotion && displayMode == OrbisAtlasDisplayMode.LIGHTWEIGHT, onClick = { paused = !paused })
                        AtlasControl("⌂", "重置星盘视角", onClick = ::reset)
                        AtlasControl("+", "放大星盘", enabled = zoom < Atlas.MAX_ZOOM,
                            onClick = { updateCamera(Atlas.zoomTo(camera(), zoom + .15)) })
                        AtlasControl("−", "缩小星盘", enabled = zoom > Atlas.MIN_ZOOM,
                            onClick = { updateCamera(Atlas.zoomTo(camera(), zoom - .15)) })
                    }
                }
                Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(bottom = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (source == OrbisAtlasSource.LOCAL && pendingDesireCount > 10)
                        Text("想要的有很多…", color = atlasSecondary(Color(0xFFFFCAD1)), fontSize = 14.sp)
                    selected?.let { index -> graph?.stars?.getOrNull(index)?.let { star ->
                        if (!constrained) AtlasMetadata(star, showDemo, onClose = { selected = null }, onCopyReference = copyReference,
                            local = if (source == OrbisAtlasSource.LOCAL) localSnapshot?.metadata?.getOrNull(index) else null, modifier = Modifier
                            .padding(start = 18.dp, end = 18.dp, bottom = 10.dp))
                    } }
                    composition?.takeIf { it.hasMemories }?.let { profile ->
                        Text(if (source == OrbisAtlasSource.LOCAL) "按当前快照状态配色 · 连线仅为同标签示意，不作语义推断" else if (showDemo) "演示配色 · 星云微光为装饰" else
                            if (profile.sampled) "按已显示记忆配色 · 非全库占比 · 星云微光为装饰" else "按当前快照的记忆类别配色 · 星云微光为装饰",
                            color = atlasSecondary(Color(0xFFB6ACB2)), fontSize = 10.sp, lineHeight = 15.sp,
                            modifier = Modifier.padding(horizontal = 18.dp))
                    }
                    FlowRow(Modifier.padding(horizontal = 18.dp), horizontalArrangement = Arrangement.spacedBy(18.dp, Alignment.CenterHorizontally),
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        (if (source == OrbisAtlasSource.LOCAL) localMemoryAtlasStates else Atlas.SUPPORTED_TYPES)
                            .filter { (composition?.counts?.get(it) ?: 0) > 0 }.forEach { name ->
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                Box(Modifier.size(5.dp).background(atlasStateColor(if (source == OrbisAtlasSource.LOCAL) localMemoryAtlasColor(name) else Galaxy.tintForType(name).color()), CircleShape))
                                Text("${if (source == OrbisAtlasSource.LOCAL) localMemoryStateLabel(name) else name} ${composition?.counts?.get(name) ?: 0}", color = atlasSecondary(Color(0xFFCFBEC4)), fontSize = 11.sp, lineHeight = 16.sp)
                            }
                        }
                    }
                    Text(motionLabel, color = atlasSecondary(Color(0xFFB09E92)), fontSize = 10.sp, lineHeight = 15.sp,
                        modifier = Modifier.padding(horizontal = 14.dp))
                }
                if (source == OrbisAtlasSource.LOCAL && localSnapshot?.stars?.isEmpty() == true && localError == null && !localLoading) {
                    Text("此 AI 暂无本机记忆星点", color = atlasInk(), modifier = Modifier.align(Alignment.Center))
                }
                if (source == OrbisAtlasSource.ST && snapshot?.stars?.isEmpty() == true && error == null && !loading) {
                    Text("此 ST 范围暂无可显示的记忆", color = atlasInk(), modifier = Modifier.align(Alignment.Center))
                }
                if (constrained) selected?.let { index -> graph?.stars?.getOrNull(index)?.let { star ->
                    Dialog(onDismissRequest = { selected = null }) {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            AtlasMetadata(star, showDemo, onClose = { selected = null }, onCopyReference = copyReference,
                                local = if (source == OrbisAtlasSource.LOCAL) localSnapshot?.metadata?.getOrNull(index) else null)
                        }
                    }
                } }
            }
            }
        }
        if (configure) OrbisIntegrationSettingsDialog(OrbisIntegration.ST_ATLAS, assistantIdOverride = owner) { configure = false }
    } }
}

@Composable
internal fun AtlasControl(symbol: String, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled,
        modifier = Modifier.size(48.dp).semantics { contentDescription = label }) {
        OrbisInterfaceSurface("header", shape = CircleShape, color = if (LocalInterfaceTheme.current != null) OrbisTheme.colors.panel else Color(0xA6171521),
            border = BorderStroke(1.dp, AtlasGold.copy(alpha = if (enabled) .27f else .12f)), modifier = Modifier.size(36.dp)) {
            Box(contentAlignment = Alignment.Center) {
                Text(symbol, fontSize = 19.sp, color = atlasInk().copy(alpha = if (enabled) 1f else .3f), fontFamily = FontFamily.Serif)
            }
        }
    }
}

internal fun copyAtlasReference(context: Context, reference: String?): Boolean {
    if (reference == null) return false
    return try {
        val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return false
        clipboard.setPrimaryClip(ClipData.newPlainText("记忆引用", reference))
        true
    } catch (_: RuntimeException) {
        false
    }
}

@Composable
internal fun AtlasMetadata(star: Atlas.Star, demo: Boolean, onClose: () -> Unit, modifier: Modifier = Modifier,
    local: OrbisMemoryMetadata? = null, onCopyReference: (() -> Unit)? = null) {
    val localTime = remember(star.storedAt) {
        DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm").withZone(ZoneId.systemDefault()).format(Instant.parse(star.storedAt))
    }
    OrbisInterfaceSurface("card", modifier.fillMaxWidth(), color = if (LocalInterfaceTheme.current != null) OrbisTheme.colors.panel else Color(0xF21E1A28), shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, AtlasGold.copy(alpha = .34f))) {
        Box(Modifier.padding(start = 18.dp, end = 6.dp, top = 10.dp, bottom = 15.dp)) {
            Column(Modifier.padding(end = 42.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(if (local != null) "本机记忆元信息 · 不含正文或摘要" else if (demo) "演示星点" else "ST 记忆元信息 · 不含正文", fontSize = 10.sp, lineHeight = 14.sp, color = atlasSecondary(Color(0xFFB6A78F)))
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text("记录时间", color = atlasSecondary(Color(0xFFB6A78F)), fontSize = 13.sp, lineHeight = 19.sp)
                    Text(localTime, color = atlasInk(), fontSize = 13.sp, lineHeight = 19.sp, modifier = Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text(if (local != null) "浮现状态" else "记忆类型", color = atlasSecondary(Color(0xFFB6A78F)), fontSize = 13.sp, lineHeight = 19.sp)
                    Text(if (local != null) localMemoryStateLabel(local.state) else star.type, color = atlasInk(), fontSize = 13.sp, lineHeight = 19.sp, modifier = Modifier.weight(1f))
                }
                if (local != null) {
                    val modifiedTime = remember(local.updatedAt) {
                        DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm").withZone(ZoneId.systemDefault())
                            .format(Instant.ofEpochMilli(local.updatedAt))
                    }
                    Text("修改时间 $modifiedTime", color = atlasInk(), fontSize = 12.sp, lineHeight = 18.sp)
                    Text("星点 ${local.id.take(8)} · 修订 ${local.revision}", color = atlasInk(), fontSize = 12.sp, lineHeight = 18.sp)
                    Text("标签族：${local.tags.distinct().joinToString(" · ").ifEmpty { "尚无标签" }}",
                        color = atlasInk(), fontSize = 12.sp, lineHeight = 18.sp, maxLines = 3,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                } else if (!demo && onCopyReference != null) {
                    TextButton(onClick = onCopyReference) { Text("复制记忆引用", color = atlasInk()) }
                }
            }
            IconButton(onClick = onClose, modifier = Modifier.align(Alignment.TopEnd).size(48.dp)
                .semantics { contentDescription = "关闭星点信息" }) { Text("×", color = atlasInk(), fontSize = 22.sp) }
        }
    }
}

/** Observes the existing Android animation preference; never writes system settings. */
@Composable
private fun atlasSystemReducedMotion(): Boolean {
    val resolver = LocalContext.current.contentResolver
    fun read() = runCatching { Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
        .getOrDefault(false)
    var reduced by remember(resolver) { mutableStateOf(read()) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { reduced = read() }
        }
        val registered = runCatching {
            resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
            reduced = read()
        }.isSuccess
        onDispose { if (registered) resolver.unregisterContentObserver(observer) }
    }
    return reduced
}
