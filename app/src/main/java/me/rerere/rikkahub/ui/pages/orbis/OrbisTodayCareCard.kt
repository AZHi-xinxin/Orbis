package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.orbis.TodayCareSummary
import me.rerere.rikkahub.data.orbis.character.openCharacterStore
import me.rerere.rikkahub.data.orbis.loadTodayCareSummary
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.widget.OrbisCharacterWidget

/**
 * Minimalist 2–4 line plain-Chinese today-notes card (「我替你记着的事」).
 * Aggregates today's AI care note, upcoming companion alarms, local schedules & due anniversaries.
 */
@Composable
internal fun OrbisTodayCareCard(
    assistantId: String?,
    assistantName: String,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current.applicationContext
    val navigator = LocalNavController.current
    val scope = rememberCoroutineScope()
    var summary by remember(assistantId) { mutableStateOf<TodayCareSummary?>(null) }
    var collapsed by rememberSaveable(assistantId) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var reloadTick by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                reloadTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(assistantId, reloadTick) {
        try {
            summary = withContext(Dispatchers.IO) { loadTodayCareSummary(context, assistantId) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            summary = null
        }
    }

    val current = summary ?: return
    val colors = OrbisTheme.colors

    OrbisInterfaceSurface(
        role = "card",
        modifier = modifier.fillMaxWidth().testTag("orbis-today-care-card"),
        shape = RoundedCornerShape(18.dp),
        radius = 18,
        color = colors.panel,
        contentColor = colors.ink,
        border = BorderStroke(1.dp, colors.border.copy(alpha = 0.65f)),
    ) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable { collapsed = !collapsed },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "✦ 我替你记着的事 · ${current.date}",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = if (collapsed) "展开 ⌄" else "收起 ⌃",
                    fontSize = 11.sp,
                    color = colors.mutedInk,
                )
            }
            if (!collapsed) {
                if (current.isEmpty) {
                    Text(
                        text = "今天还没有待办、闹钟或临近纪念日；你也可以让 ${assistantName.ifBlank { "伙伴" }} 帮你写一句今日叮嘱。",
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = colors.mutedInk,
                    )
                } else {
                    current.lines.forEach { line ->
                        Text(
                            text = "• $line",
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = colors.ink,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (assistantId != null) {
                        FilterChip(
                            selected = current.showOnWidget,
                            enabled = !busy,
                            onClick = {
                                busy = true
                                scope.launch {
                                    try {
                                        withContext(Dispatchers.IO) {
                                            val store = openCharacterStore(context, assistantId)
                                            val profile = store.read()
                                            store.save(
                                                profile.copy(
                                                    presentation = profile.presentation.copy(
                                                        showTodayNoteOnWidget = !current.showOnWidget,
                                                    ),
                                                ),
                                                profile.revision,
                                            )
                                        }
                                        OrbisCharacterWidget.refresh(context)
                                        reloadTick++
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                            label = {
                                Text(
                                    if (current.showOnWidget) "已挂到小组件" else "挂到小组件",
                                    fontSize = 11.sp,
                                )
                            },
                            modifier = Modifier.testTag("orbis-today-care-widget-toggle"),
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(
                        onClick = { navigator.navigate(Screen.OrbisSchedule) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) { Text("日程", fontSize = 11.sp) }
                    TextButton(
                        onClick = { navigator.navigate(Screen.OrbisPhoneSection("LOCAL")) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) { Text("闹钟/纪念日", fontSize = 11.sp) }
                }
            }
        }
    }
}
