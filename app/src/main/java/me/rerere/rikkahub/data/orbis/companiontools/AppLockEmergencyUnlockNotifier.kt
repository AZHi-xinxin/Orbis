package me.rerere.rikkahub.data.orbis.companiontools

import android.content.Context
import com.lover.connect.AppLockEmergencyUnlockRecord
import com.lover.connect.AppLockManager
import com.lover.connect.resolveLockedAppDisplayLabel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.ai.ui.HostUserAddress
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.orbis.OrbisEventBinding
import me.rerere.rikkahub.data.orbis.OrbisIncomingEvent
import me.rerere.rikkahub.data.orbis.isAppLockUnlockEventSource
import me.rerere.rikkahub.service.ChatService
import org.koin.core.context.GlobalContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

private val UNLOCK_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

internal fun buildAppLockEmergencyUnlockEventSource(assistantId: String, conversationId: String): String? {
    val a = assistantId.trim()
    val c = conversationId.trim()
    val candidate = "app_lock_unlock.$a.$c"
    return candidate.takeIf(::isAppLockUnlockEventSource)
}

internal fun formatAppLockEmergencyUnlockFeedback(
    record: AppLockEmergencyUnlockRecord,
    resolveAppLabel: (String) -> String,
    hostAddress: HostUserAddress = HostUserAddress(),
    zoneId: ZoneId = ZoneId.systemDefault(),
): String {
    fun formatPkg(pkg: String): String {
        val label = resolveAppLabel(pkg).trim()
        return if (label.isNotEmpty() && label != pkg) "$label（$pkg）" else pkg
    }
    val actionDesc = when (record.unlockSource) {
        "notification_unlock_all" -> "通过系统通知栏触发了「紧急解除全部锁定」"
        else -> "在全屏拦人页双击触发了「紧急解除全部锁定」"
    }
    val unlockedText = record.unlockedPackages.joinToString("、") { formatPkg(it) }
    val timeText = runCatching {
        Instant.ofEpochMilli(record.unlockedAtMs).atZone(zoneId).format(UNLOCK_TIME_FORMATTER)
    }.getOrDefault("刚才")
    return buildString {
        append("[应用锁强制解锁提醒]\n")
        append("${hostAddress.human}刚刚$actionDesc。\n")
        record.triggerPackageName?.takeIf { it.isNotBlank() }?.let { trigger ->
            append("当时尝试打开的应用：${formatPkg(trigger)}\n")
        }
        append("已解除锁定的应用：$unlockedText\n")
        append("解除时间：$timeText")
    }
}

/** Bridges lcbridge emergency app-lock unlocks back to the original Orbis conversation. */
object AppLockEmergencyUnlockNotifier {
    fun install(applicationContext: Context) {
        val appCtx = applicationContext.applicationContext
        AppLockManager.onEmergencyUnlock = { _, records ->
            dispatch(appCtx, records)
        }
    }

    private fun dispatch(context: Context, records: List<AppLockEmergencyUnlockRecord>) {
        if (records.isEmpty()) return
        val koin = GlobalContext.getOrNull() ?: return
        val appScope = runCatching { koin.get<AppScope>() }.getOrNull() ?: return
        appScope.launch {
            val chat = runCatching { koin.get<ChatService>() }.getOrNull() ?: return@launch
            val settings = runCatching { koin.get<SettingsStore>().settingsFlow.value }.getOrNull()
            val address = HostUserAddress(
                if (settings == null || settings.init) "" else settings.displaySetting.hostUserAddress,
            )
            records.forEach { record ->
                val source = buildAppLockEmergencyUnlockEventSource(record.assistantId, record.conversationId)
                    ?: return@forEach
                val text = formatAppLockEmergencyUnlockFeedback(
                    record = record,
                    resolveAppLabel = { pkg -> resolveLockedAppDisplayLabel(context, pkg) },
                    hostAddress = address,
                )
                try {
                    chat.bindOrbisEvents(
                        setOf(source),
                        OrbisEventBinding(record.assistantId, record.conversationId),
                    )
                    chat.acceptOrbisEvent(
                        OrbisIncomingEvent(
                            event_id = "app_lock_unlock_${record.unlockedAtMs}_${UUID.randomUUID().toString().take(8)}",
                            source = source,
                            text = text,
                            wake = true,
                            occurred_at = record.unlockedAtMs,
                        ),
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Unlock has already succeeded locally; never crash or block if target chat was deleted.
                }
            }
        }
    }
}
