package me.rerere.rikkahub.data.orbis.observation

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.AppDatabase
import org.koin.core.context.GlobalContext

internal const val THEME_RETURN_OBSERVATION = "用户刚才选择不看脸色，已自行回到原主题，现仍可选择调用工具展示脸色层或选择无动作"

/** Called only AFTER a successful human return-to-base action; never called by an AI tool. */
internal suspend fun recordThemeReturnObservation(context: Context, owner: String, conversation: String): Boolean =
    try {
        val koin = GlobalContext.get()
        recordThemeReturnObservation(context, owner, conversation, koin.get(), koin.get())
    } catch (cancelled: CancellationException) { throw cancelled
    } catch (_: Exception) { false }

internal suspend fun recordThemeReturnObservation(context: Context, owner: String, conversation: String,
    settings: SettingsStore, db: AppDatabase): Boolean = withContext(Dispatchers.IO) {
    fun allowed() = settings.settingsFlow.value.let { current ->
        !current.init && current.aiGlobalObservation && current.assistants.any { it.id.toString() == owner }
    }
    if (!allowed()) return@withContext false
    val queue = ThemeReturnObservationQueue.open(context)
    queue.initializeConsent(true, settings.settingsFlow.value.readRevision)
    val epoch = queue.enabledEpoch(settings.settingsFlow.value.readRevision) ?: return@withContext false
    // This DAO excludes consultation windows as well as mismatched owners. No content is read.
    if (db.conversationDao().getSummaryOfAssistant(conversation, owner) == null) return@withContext false
    if (!allowed()) return@withContext false
    queue.record(owner, conversation, expectedEpoch = epoch)
}

/** SettingsStore calls this before publishing a consent change and when loading durable settings. */
internal fun synchronizeThemeReturnObservationConsent(context: Context, enabled: Boolean, revision: Long) =
    ThemeReturnObservationQueue.open(context).synchronizeConsent(enabled, revision)

@Serializable
private data class ThemeReturnNotice(val owner: String, val conversation: String, val id: String, val at: Long)

@Serializable
private data class ThemeReturnObservationState(val schema: Int = 1, val enabled: Boolean = false,
    val epoch: Long = 0, val consentRevision: Long = 0, val pending: List<ThemeReturnNotice> = emptyList())

internal data class ThemeReturnObservationClaim(val epoch: Long, val eventId: String?) {
    val notice: String? get() = eventId?.let { THEME_RETURN_OBSERVATION }
}

/** Android may expose its trusted data directory through /data/user/0 or /data/data. */
internal fun themeReturnObservationDirectory(noBackupDirectory: File): File =
    // Resolve only the platform-provided base. Queue/leaf links must still fail the guards below.
    File(noBackupDirectory.canonicalFile, "orbis-observation-ui")

/** Small host-only queue, outside backups. No authored theme, conversation text or private body data. */
internal class ThemeReturnObservationQueue(private val root: File) {
    private val lock = locks.getOrPut(root.absolutePath) { Any() }
    private val file: File get() {
        check(root.canonicalFile == root.absoluteFile) { "observation_queue_path_changed" }
        return File(root, "theme-return.json").also {
            check(it.canonicalFile == it.absoluteFile) { "observation_queue_path_changed" }
        }
    }

    /** A first use may initialize the gate; an existing revoked gate must never be reopened here. */
    fun initializeConsent(enabled: Boolean, revision: Long = 0) = synchronized(lock) {
        require(revision >= 0)
        if (!file.exists()) write(ThemeReturnObservationState(enabled = enabled, epoch = 1, consentRevision = revision))
    }

    fun synchronizeConsent(enabled: Boolean, revision: Long) = synchronized(lock) {
        require(revision >= 0)
        val state = read()
        // A delayed DataStore emission must not reopen a gate closed by a newer durable write.
        if (revision < state.consentRevision) return@synchronized
        if (state.enabled != enabled || !file.exists()) write(state.copy(enabled = enabled,
            epoch = Math.addExact(state.epoch, 1), consentRevision = revision,
            pending = if (enabled) state.pending else emptyList()))
        else if (revision > state.consentRevision || !enabled && state.pending.isNotEmpty())
            write(state.copy(consentRevision = revision, pending = if (enabled) state.pending else emptyList()))
    }

    fun enabledEpoch(settingsRevision: Long = Long.MAX_VALUE): Long? = synchronized(lock) {
        read().takeIf { it.enabled && settingsRevision >= it.consentRevision }?.epoch
    }

    fun record(owner: String, conversation: String, at: Long = System.currentTimeMillis(),
        expectedEpoch: Long? = null): Boolean = synchronized(lock) {
        checkId(owner); checkId(conversation)
        require(at >= 0)
        val state = read()
        if (!state.enabled || expectedEpoch != null && state.epoch != expectedEpoch) return@synchronized false
        val next = state.pending.filterNot { it.owner == owner && it.conversation == conversation } +
            ThemeReturnNotice(owner, conversation, UUID.randomUUID().toString(), at)
        write(state.copy(pending = next.takeLast(128)))
        true
    }

    /** One generation claims at most one matching event; its frozen report owns retries/tool steps. */
    fun claim(owner: String, conversation: String, humanTurn: Boolean,
        settingsRevision: Long = Long.MAX_VALUE): ThemeReturnObservationClaim? = synchronized(lock) {
        checkId(owner); checkId(conversation)
        val state = read()
        if (!state.enabled || settingsRevision < state.consentRevision) return@synchronized null
        val event = if (humanTurn) state.pending.singleOrNull { it.owner == owner && it.conversation == conversation } else null
        if (event != null) write(state.copy(pending = state.pending.filterNot { it.id == event.id }))
        ThemeReturnObservationClaim(state.epoch, event?.id)
    }

    fun isCurrent(epoch: Long): Boolean = synchronized(lock) {
        read().let { it.enabled && it.epoch == epoch }
    }

    private fun read(): ThemeReturnObservationState {
        val f = file
        if (!f.exists()) return ThemeReturnObservationState()
        check(f.length() <= 64 * 1024) { "observation_queue_invalid" }
        return json.decodeFromString<ThemeReturnObservationState>(f.readText()).also { state ->
            check(state.schema == 1 && state.epoch >= 0 && state.consentRevision >= 0 && state.pending.size <= 128) { "observation_queue_invalid" }
            check(state.pending.map { it.owner to it.conversation }.distinct().size == state.pending.size)
            state.pending.forEach { checkId(it.owner); checkId(it.conversation); checkId(it.id); check(it.at >= 0) }
        }
    }

    private fun write(state: ThemeReturnObservationState) {
        val target = file
        check(root.isDirectory || root.mkdirs()) { "observation_queue_unavailable" }
        val temp = File(root, "theme-return-${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temp).use { stream ->
                stream.write(json.encodeToString(state).toByteArray(Charsets.UTF_8)); stream.fd.sync()
            }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { temp.delete() }
    }

    companion object {
        private val json = Json { encodeDefaults = true }
        private val locks = ConcurrentHashMap<String, Any>()
        private fun checkId(value: String) {
            require(value.matches(Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")))
        }
        fun open(context: Context) = ThemeReturnObservationQueue(themeReturnObservationDirectory(context.noBackupFilesDir))
    }
}
