package me.rerere.rikkahub.ui.pages.orbis

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.graphicsLayer
import me.rerere.rikkahub.ui.components.message.ThemeMotionProvider
import me.rerere.rikkahub.ui.components.message.LocalThemeMotionClock
import androidx.compose.ui.zIndex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.data.ai.tools.OrbisToolGroup as CatalogToolGroup
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyGridState

internal data class OrbisLauncherSection(val key: String, val title: String? = null,
    val ids: List<String>, val fullWidth: Boolean = false)

/** Preserve the established page sections; saved ordering only arranges entries inside each section. */
internal val orbisLauncherSections = listOf(
    OrbisLauncherSection("community-games", ids = listOf("COMMUNITY", "TABLETOP", "BOARDGAMES")),
    OrbisLauncherSection("encounter-feature", ids = listOf("ENCOUNTER"), fullWidth = true),
    OrbisLauncherSection("topic-reminder", ids = listOf("TOPIC_REMINDER"), fullWidth = true),
    OrbisLauncherSection("work", "工作台", orbisToolEntries.filter { it.group == OrbisToolGroup.WORK }.map { it.destination.name }),
    OrbisLauncherSection("play", "休息一下", orbisToolEntries.filter { it.group == OrbisToolGroup.PLAY && it.destination != OrbisToolDestination.COMMUNITY }.map { it.destination.name }),
    OrbisLauncherSection("utilities", ids = listOf("AGENT_WORK", "CONNECTIONS", "CALLS"), fullWidth = true),
)
internal fun launcherSectionFor(id: String) = orbisLauncherSections.firstOrNull { id in it.ids }?.key

@Composable internal fun OrbisLauncherGrid(
    store: ThemeRepository?, modifier: Modifier = Modifier,
    header: @Composable () -> Unit, footer: (@Composable () -> Unit)? = null,
    assistantName: String = "",
    toolGroupsForEntry: (String) -> List<CatalogToolGroup> = { emptyList() },
    onStopToolGroups: (suspend (Set<String>) -> Boolean)? = null,
    onOpenToolCatalog: (() -> Unit)? = null,
    tile: @Composable (String, Boolean, Modifier) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val signal by (store?.changes ?: remember { kotlinx.coroutines.flow.MutableStateFlow(0L) }).collectAsState()
    val cached = remember(store) { store?.cachedLauncher() }
    var layout by remember(store) { mutableStateOf(cached ?: ThemeLauncherLayout()) }
    var loaded by remember(store) { mutableStateOf(store == null || cached != null) }
    var editing by rememberSaveable(store?.hashCode()) { mutableStateOf(false) }
    var hiddenOpen by remember(store) { mutableStateOf(false) }
    var pendingHide by remember(store) { mutableStateOf<String?>(null) }
    var dragging by remember(store) { mutableStateOf(false) }
    var busy by remember(store) { mutableStateOf(false) }
    var error by remember(store) { mutableStateOf<String?>(null) }
    var baseRevision by remember(store) { mutableIntStateOf(0) }
    LaunchedEffect(store, signal, dragging, busy) {
        if (store != null && !dragging && !busy) {
            try { layout = withContext(Dispatchers.IO) { store.snapshot().launcher }; loaded = true }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "布局暂时无法读取；原记录已保留，请稍后重开。"; loaded = false }
        }
    }
    fun save(next: ThemeLauncherLayout, expected: Int = layout.revision) {
        if (store == null || !loaded || busy) return
        busy = true
        scope.launch {
            try {
                layout = withContext(Dispatchers.IO) { store.saveLauncher(next, expected) }; error = null
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "布局未保存，可能已在另一处更新；已重新读取，请再整理一次。" }
            finally { busy = false }
        }
    }
    fun requestHide(id: String) {
        if (busy || dragging || !loaded) return
        error = null
        if (onStopToolGroups != null && toolGroupsForEntry(id).isNotEmpty()) pendingHide = id
        else save(layout.copy(hidden = layout.hidden + id))
    }
    fun hide(id: String, stopRelatedTools: Boolean) {
        val repository = store ?: return
        if (!loaded || busy || dragging) return
        val previous = layout
        val groupIds = toolGroupsForEntry(id).map { it.id }.toSet()
        val stop = onStopToolGroups
        busy = true
        error = null
        scope.launch {
            try {
                val result = persistLauncherHide(stopRelatedTools,
                    stopTools = { groupIds.isNotEmpty() && stop?.invoke(groupIds) == true },
                    hideEntry = {
                        layout = withContext(Dispatchers.IO) {
                            repository.saveLauncher(previous.copy(hidden = previous.hidden + id), previous.revision)
                        }
                    })
                error = result.message
                if (result == LauncherHideResult.HIDDEN) pendingHide = null
            } finally { busy = false }
        }
    }
    BackHandler(editing && !dragging) { editing = false }
    val items = if (loaded) layout.visible() else emptyList()
    val grid = rememberLazyGridState()
    val reorder = rememberReorderableLazyGridState(grid) { from, to ->
        val a = from.key as? String; val b = to.key as? String
        if (a in items && b in items && !busy && launcherSectionFor(a!!) == launcherSectionFor(b!!))
            layout = layout.moved(a, b)
    }
    ThemeMotionProvider(editing || LocalInterfaceTheme.current?.body?.hasMotion() == true) {
    val clock = LocalThemeMotionClock.current
    val colors = OrbisTheme.colors
    BoxWithConstraints(modifier) {
        val columns = when {
            maxWidth >= 330.dp && LocalDensity.current.fontScale <= 1.3f -> 3
            maxWidth >= 220.dp -> 2
            else -> 1
        }
        LazyVerticalGrid(GridCells.Fixed(columns), state = grid, modifier = Modifier.fillMaxSize().testTag("orbis-tool-grid")
                .semantics { stateDescription = if (loaded) "工具布局已加载" else "正在读取工具布局" },
            contentPadding = PaddingValues(14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item("heading", span = { GridItemSpan(maxLineSpan) }) { header() }
            orbisLauncherSections.forEach { section ->
                val sectionItems = items.filter { it in section.ids }
                if (sectionItems.isNotEmpty()) {
                    section.title?.let { title ->
                        item("section-${section.key}", span = { GridItemSpan(maxLineSpan) }) {
                            Text(title, Modifier.padding(top = 8.dp, bottom = 1.dp).semantics { heading() },
                                color = colors.ink, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    items(sectionItems, key = { it }, span = { GridItemSpan(if (section.fullWidth) maxLineSpan else 1) }) { id ->
                ReorderableItem(reorder, key = id) { isDragging ->
                    Box(Modifier.zIndex(if (isDragging) 1f else 0f).graphicsLayer {
                        rotationZ = if (editing && !isDragging && clock != null)
                            (kotlin.math.sin(clock.value / 1000f * 11f + id.hashCode() % 7) * 1.2f) else 0f
                    }.testTag("tool-shortcut-$id")
                        .then(if (loaded && !busy) Modifier.longPressDraggableHandle(
                            onDragStarted = { baseRevision = layout.revision; dragging = true; editing = true },
                            onDragStopped = { save(layout, baseRevision); dragging = false },
                        ) else Modifier)
                        .semantics {
                            if (editing) customActions = listOf(
                                CustomAccessibilityAction("前移") {
                                    val index = sectionItems.indexOf(id)
                                    if (index > 0) save(layout.moved(id, sectionItems[index - 1])); index > 0
                                },
                                CustomAccessibilityAction("后移") {
                                    val index = sectionItems.indexOf(id)
                                    if (index < sectionItems.lastIndex) save(layout.moved(id, sectionItems[index + 1])); index < sectionItems.lastIndex
                                },
                                CustomAccessibilityAction("隐藏入口") { requestHide(id); true },
                            )
                        }) {
                        tile(id, editing, Modifier.fillMaxWidth())
                        if (editing) IconButton(onClick = { requestHide(id) },
                            enabled = !busy && !dragging, modifier = Modifier.align(Alignment.TopEnd)
                                .size(48.dp).testTag("hide-shortcut-$id")) {
                            Text("×", color = colors.ink, modifier = Modifier.semantics { contentDescription = "隐藏${themeLauncherCatalog[id]}" })
                        }
                    }
                }
            }
                }
            }
            if (loaded && items.isEmpty()) item("empty", span = { GridItemSpan(maxLineSpan) }) {
                Text("所有入口已隐藏，可从下方恢复。", Modifier.padding(16.dp), color = colors.mutedInk)
            }
            if (!loaded) item("loading", span = { GridItemSpan(maxLineSpan) }) {
                Text(error ?: "正在读取已保存的布局…", Modifier.padding(16.dp), color = colors.mutedInk)
            }
            if (footer != null) item("footer", span = { GridItemSpan(maxLineSpan) }) { footer() }
            item("layout-controls", span = { GridItemSpan(maxLineSpan) }) {
                Column {
                    OrbisInterfaceActionBar(Modifier.fillMaxWidth().testTag("tool-layout-controls")) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = { hiddenOpen = true }, enabled = loaded && !busy && !dragging,
                                modifier = Modifier.weight(1f)) {
                                Text("已隐藏 ${layout.hidden.count { it in themeLauncherCatalog }}", color = colors.ink)
                            }
                            TextButton(onClick = { editing = !editing }, enabled = loaded && !busy && !dragging,
                                modifier = Modifier.weight(1f)) {
                                Text(if (editing) "完成整理" else "整理布局", color = colors.ink)
                            }
                        }
                    }
                    error?.let { Text(it, color = colors.ink, style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
    }
    }
    pendingHide?.let { id ->
        OrbisLauncherHideDialog(id, assistantName, toolGroupsForEntry(id), busy, error,
            onHideOnly = { hide(id, false) }, onHideAndStop = { hide(id, true) },
            onOpenCatalog = { pendingHide = null; onOpenToolCatalog?.invoke() },
            onDismiss = { pendingHide = null })
    }
    if (hiddenOpen) AlertDialog(onDismissRequest = { hiddenOpen = false }, title = { Text("恢复隐藏入口") },
        text = {
            androidx.compose.foundation.lazy.LazyColumn {
                item { Text("恢复图标不改变 AI 工具供给；已停用的组请在「AI工具目录」恢复。") }
                val hidden = themeLauncherCatalog.filterKeys { it in layout.hidden }
                if (hidden.isEmpty()) item { Text("没有隐藏的入口") }
                hidden.forEach { (id, label) -> item(id) {
                    TextButton(onClick = { save(layout.copy(hidden = layout.hidden - id)) }, enabled = !busy,
                        modifier = Modifier.fillMaxWidth().testTag("restore-shortcut-$id")) { Text("＋ $label") }
                } }
            }
        }, confirmButton = { TextButton(onClick = { hiddenOpen = false }) { Text("完成") } })
}
