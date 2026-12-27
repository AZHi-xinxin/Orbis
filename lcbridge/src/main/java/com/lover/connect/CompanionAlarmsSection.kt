package com.lover.connect

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private data class CompanionAlarmUiRow(
    val id: String,
    val hour: Int,
    val minute: Int,
    val message: String,
    val triggerAtMs: Long,
    val updatedAtMs: Long,
    val timeZone: String,
    val state: String,
    val isActive: Boolean,
)

private val ACTIVE_ALARM_UI_STATES = setOf(
    "scheduled_unverified",
    "registration_missing",
    "permission_blocked",
    "restore_unconfirmed",
    "schedule_unknown",
    "cancel_unknown",
    "ringing",
)

private fun parseAlarmUiRows(snapshot: JSONObject): List<CompanionAlarmUiRow> {
    val array = snapshot.optJSONArray("alarms") ?: return emptyList()
    return (0 until array.length()).mapNotNull { idx ->
        val obj = array.optJSONObject(idx) ?: return@mapNotNull null
        val state = obj.optString("state", obj.optString("status", "unknown"))
        CompanionAlarmUiRow(
            id = obj.optString("alarm_id", ""),
            hour = obj.optInt("hour", 0),
            minute = obj.optInt("minute", 0),
            message = obj.optString("message", ""),
            triggerAtMs = obj.optLong("trigger_at_ms", 0L),
            updatedAtMs = obj.optLong("updated_at_ms", 0L),
            timeZone = obj.optString("time_zone", ZoneId.systemDefault().id),
            state = state,
            isActive = state in ACTIVE_ALARM_UI_STATES,
        )
    }
}

private fun formatAlarmClockTime(row: CompanionAlarmUiRow): String {
    val hhmm = "%02d:%02d".format(row.hour, row.minute)
    val dateLabel = runCatching {
        val zone = ZoneId.of(row.timeZone)
        val dt = Instant.ofEpochMilli(row.triggerAtMs).atZone(zone)
        DateTimeFormatter.ofPattern("MM-dd").format(dt)
    }.getOrNull()
    return if (dateLabel != null) "$dateLabel $hhmm" else hhmm
}

private fun alarmStateLabel(state: String): String = when (state) {
    "scheduled_unverified" -> "等待响铃"
    "ringing" -> "正在响铃"
    "registration_missing" -> "系统登记缺失"
    "permission_blocked" -> "缺少精确闹钟权限"
    "restore_unconfirmed" -> "恢复待确认"
    "schedule_unknown" -> "调度待核对"
    "cancel_unknown" -> "取消待核对"
    "fired" -> "已触发"
    "stopped" -> "已响完停止"
    "cancelled" -> "已取消"
    "ring_failed" -> "响铃异常"
    "missed_unconfirmed" -> "已过期未确认"
    "superseded" -> "已被同时间替换"
    "overdue_unconfirmed" -> "已过点待确认"
    "playback_started_unconfirmed" -> "播放状态待确认"
    else -> state
}

/**
 * Human-facing Companion Alarm ledger panel:
 * - Shows active upcoming alarms only by default (fired/stopped one-shot alarms move to collapsed history).
 * - Provides one-tap cleanup for finished/expired alarm history without touching upcoming active alarms.
 */
@Composable
internal fun CompanionAlarmsSection() {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var rows by remember { mutableStateOf<List<CompanionAlarmUiRow>>(emptyList()) }
    var totalHistoryCount by remember { mutableIntStateOf(0) }
    var clearableHistoryCount by remember { mutableIntStateOf(0) }
    var clearableHistoryIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var pendingClearIds by remember { mutableStateOf<Set<String>?>(null) }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var showHistory by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    val liveRingingAlarm by AlarmRingService.activeAlarm.collectAsState()

    suspend fun reload() {
        loading = true
        loadError = null
        try {
            val snap = withContext(Dispatchers.IO) { AndroidCompanionAlarms(context).querySnapshot(includeHistory = true) }
            rows = parseAlarmUiRows(snap)
            totalHistoryCount = snap.optInt("history_count", rows.count { !it.isActive })
            clearableHistoryCount = snap.optInt("clearable_history_count", totalHistoryCount)
            val idsArr = snap.optJSONArray("clearable_history_ids")
            clearableHistoryIds = buildSet {
                if (idsArr != null) {
                    for (i in 0 until idsArr.length()) {
                        idsArr.optString(i).takeIf { it.isNotBlank() }?.let(::add)
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            loadError = "闹钟台账读取失败；原有记录未改动，请稍后刷新。"
        } finally {
            loading = false
        }
    }

    LaunchedEffect(Unit) { reload() }
    LaunchedEffect(liveRingingAlarm?.alarmId, liveRingingAlarm?.generation) {
        if (!loading) reload()
    }

    val activeRows = remember(rows) { rows.filter { it.isActive } }
    val historyRows = remember(rows) { rows.filterNot { it.isActive } }

    pendingClearIds?.let { confirmedIds ->
        AlertDialog(
            onDismissRequest = { pendingClearIds = null },
            title = { Text("清空过期闹铃历史？") },
            text = {
                Text(
                    "将清理确认时可安全移除的 ${confirmedIds.size} 条已响完、已取消或已过期的历史记录；尚未响铃的活跃闹钟以及确认期间新过期的项均不受影响（3 分钟宽限窗内刚过点的记录也会自动保留）。",
                )
            },
            confirmButton = {
                Button(
                    enabled = !busy,
                    onClick = {
                        pendingClearIds = null
                        busy = true
                        notice = null
                        scope.launch {
                            try {
                                val res = withContext(Dispatchers.IO) {
                                    AndroidCompanionAlarms(context).clearHistory(expectedIds = confirmedIds)
                                }
                                notice = res.optString("message", "已清理过期闹钟历史。")
                                reload()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                notice = "清理未确认完成，请刷新核对。"
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { Text("确认清理") }
            },
            dismissButton = {
                TextButton(onClick = { pendingClearIds = null }) { Text("取消") }
            },
        )
    }

    Column(
        modifier = Modifier.fillMaxWidth().testTag("companion-alarms-section"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("陪伴闹钟", fontSize = 18.sp, fontWeight = FontWeight.Medium)
            TextButton(
                enabled = !loading && !busy,
                onClick = { scope.launch { notice = null; reload() } },
            ) { Text("刷新") }
        }
        Text(
            "一次性闹钟响完停止后会自动移出活跃列表、归入历史；需要查看回执时可展开历史，或一键清空过期闹铃。",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (loadError != null) {
            Text(loadError!!, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
        } else if (loading) {
            Text("正在读取闹钟台账…", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            if (activeRows.isEmpty()) {
                Text(
                    "当前没有等待响铃的活跃陪伴闹钟。",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                activeRows.forEach { row ->
                    Card(modifier = Modifier.fillMaxWidth().testTag("companion-alarm-active-${row.id}")) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    "${formatAlarmClockTime(row)} · ${alarmStateLabel(row.state)}",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                if (row.message.isNotBlank()) {
                                    Text(
                                        row.message,
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            if (row.state == "ringing") {
                                Button(
                                    enabled = !busy,
                                    onClick = {
                                        val stopped = AndroidCompanionAlarms(context).stopRingingById(row.id)
                                        if (!stopped) notice = "该闹钟已结束或已切换，请刷新核对。"
                                        scope.launch { reload() }
                                    },
                                ) { Text("关闭") }
                            } else {
                                TextButton(
                                    enabled = !busy,
                                    onClick = {
                                        busy = true
                                        notice = null
                                        scope.launch {
                                            try {
                                                val res = withContext(Dispatchers.IO) {
                                                    AndroidCompanionAlarms(context).cancelById(row.id)
                                                }
                                                val ok = res.optBoolean("ok", false)
                                                val msg = res.optString("message", "").trim()
                                                notice = when {
                                                    msg.isNotEmpty() -> msg
                                                    ok -> "已取消该闹钟。"
                                                    else -> "取消未确认，请刷新核对。"
                                                }
                                                reload()
                                            } catch (cancelled: CancellationException) {
                                                throw cancelled
                                            } catch (_: Exception) {
                                                notice = "取消未确认，请刷新核对。"
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    },
                                ) { Text("取消") }
                            }
                        }
                    }
                }
            }

            if (historyRows.isNotEmpty() || totalHistoryCount > 0 || clearableHistoryCount > 0) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (historyRows.isNotEmpty()) {
                        TextButton(
                            onClick = { showHistory = !showHistory },
                            modifier = Modifier.testTag("companion-alarm-toggle-history"),
                        ) {
                            Text(if (showHistory) "收起已结束历史（$totalHistoryCount 条）" else "查看已结束历史（$totalHistoryCount 条）")
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    if (clearableHistoryCount > 0) {
                        OutlinedButton(
                            enabled = !busy,
                            onClick = {
                                if (clearableHistoryIds.isNotEmpty()) pendingClearIds = clearableHistoryIds
                            },
                            modifier = Modifier.testTag("companion-alarm-clear-history"),
                        ) {
                            Text("一键清过期闹铃（$clearableHistoryCount）", fontSize = 12.sp)
                        }
                    }
                }
                if (showHistory) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        historyRows.take(20).forEach { row ->
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                                ),
                            ) {
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        "${formatAlarmClockTime(row)} · ${alarmStateLabel(row.state)}",
                                        fontSize = 13.sp,
                                    )
                                    if (row.message.isNotBlank()) {
                                        Text(
                                            row.message,
                                            fontSize = 11.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                        if (historyRows.size > 20) {
                            Text(
                                "还有 ${historyRows.size - 20} 条更早的历史记录，可直接点「一键清过期闹铃」清理。",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        if (notice != null) {
            Text(
                notice!!,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.testTag("companion-alarm-notice"),
            )
        }
    }
}
