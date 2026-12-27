package me.rerere.rikkahub.data.sync

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.migration.SettingsJsonMigrator
import me.rerere.rikkahub.data.db.AppDatabaseFactory
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.SQLiteConfiguration
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.sync.importer.ArchiveCapacity
import me.rerere.rikkahub.data.ai.contextpruning.ContextPruningBackup
import me.rerere.rikkahub.data.orbis.character.CharacterBackup
import me.rerere.rikkahub.data.orbis.voice.VoiceCallBackup
import me.rerere.rikkahub.data.orbis.voice.OrbisVoiceCallRepository
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Shared archive format and restore lifecycle for local, WebDAV and S3 backups. */
class BackupManager(
    private val context: Context,
    private val database: AppDatabase?,
    private val settingsStore: SettingsStore?,
    private val json: Json,
) {
    private val restoreMutex = Mutex()

    suspend fun createBackup(includeDatabase: Boolean, includeFiles: Boolean, includeConnectionSecrets: Boolean = true): File = withContext(Dispatchers.IO) {
        val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
        val archive = File.createTempFile("backup_${timestamp}_", ".zip", context.cacheDir)
        val staging = Files.createTempDirectory(context.cacheDir.toPath(), "backup-").toFile()
        try {
            val settings = requireNotNull(settingsStore).settingsFlowRaw.first()
            require(!settings.init) { "请先完成应用初始化，再导出可恢复的备份" }
            val settingsJson = if(includeConnectionSecrets) json.encodeToString(settings)
                else BackupSettingsPrivacy.sanitize(json.encodeToString(settings))
            // Even a files-only export needs the same committed reference snapshot for exclusions.
            val snapshot = File(staging, SQLiteConfiguration.DATABASE_NAME)
            var recovery = emptyList<Pair<String, File>>()
            var expanded = 0L
            var entries = 0
            val coroutine = currentCoroutineContext()
            fun reserve(name: String, size: Long) {
                ArchiveCapacity.requireSafePath(name)
                ArchiveCapacity.requireSize(size, NativeBackupBudget.entryLimit(name), allowEmpty = true)
                expanded += size
                ArchiveCapacity.requireSize(expanded, ArchiveCapacity.MAX_EXPANDED_BYTES, allowEmpty = true)
                require(++entries <= ArchiveCapacity.MAX_ENTRIES) { "备份文件数量超过安全上限" }
            }
            val excludedUploads = if (includeDatabase || includeFiles) {
                val live = context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME)
                // Finish first-open creation/migrations before opening the read-only observer.
                val sourceDatabase = requireNotNull(database).openHelper.writableDatabase
                val capture = {
                    ArchiveCapacity.requireSpace(staging.usableSpace, 2 * (live.length() + File(live.path + "-wal").length()))
                    DatabaseBackup.createSnapshot(sourceDatabase, snapshot)
                    val excluded = DatabaseBackup.excludeConsultations(context, snapshot, settingsJson)
                    if (includeDatabase) {
                        // Capture both bounded journals before releasing the consistency check.
                        // A live commit may clear a journal; mixing that with an older DB is refused.
                        recovery = ConversationRecoveryBackup.stageSnapshot(context.noBackupFilesDir,
                            File(staging, "conversation-recovery-snapshot"), DatabaseBackup.conversationOwners(context, snapshot),
                            checkCancelled = { coroutine.ensureActive() }, beforeFile = ::reserve)
                    }
                    excluded
                }
                if (includeDatabase) ConversationBackupConsistency.capture(context, live, capture) else capture()
            } else emptySet()
            ZipOutputStream(NativeBackupBudget.Output(FileOutputStream(archive)) { archive.parentFile!!.usableSpace }).use { zip ->
                val settingsBytes = settingsJson.toByteArray(Charsets.UTF_8)
                reserve("settings.json", settingsBytes.size.toLong())
                zip.putNextEntry(ZipEntry("settings.json")); zip.write(settingsBytes); zip.closeEntry()
                if (includeDatabase) {
                    reserve(DatabaseBackup.ARCHIVE_DATABASE, snapshot.length())
                    addFile(zip, snapshot, DatabaseBackup.ARCHIVE_DATABASE) { coroutine.ensureActive() }
                    // The Room page can lag behind either recovery journal. Preserve both exact
                    // committed copies with that database, including damaged bytes for diagnosis.
                    for ((name, file) in recovery) {
                        coroutine.ensureActive()
                        addFile(zip, file, name) { coroutine.ensureActive() }
                    }
                }
                if (includeFiles) {
                    for (folder in listOf(FileFolders.UPLOAD, FileFolders.SKILLS, FileFolders.FONTS)) {
                        val directory = File(context.filesDir, folder)
                        val files = if (folder == FileFolders.SKILLS) directory.walkTopDown().asSequence()
                        else directory.listFiles().orEmpty().asSequence()
                        for (file in files.filter { it.isFile }) {
                            currentCoroutineContext().ensureActive()
                            val relative = file.relativeTo(directory).invariantSeparatorsPath
                            PendingRestore.resolveInside(directory, relative)
                            if (folder == FileFolders.UPLOAD && "$folder/$relative" in excludedUploads) continue
                            reserve("$folder/$relative", file.length())
                            addFile(zip, file, "$folder/$relative") { coroutine.ensureActive() }
                        }
                    }
                    // Semantic, locked snapshots only. Do not scan these directories or include credentials/sidecars.
                    OrbisVoiceCallRepository(context).snapshotForBackup(DatabaseBackup.conversationOwners(context, snapshot)) { name, bytes ->
                        coroutine.ensureActive()
                        VoiceCallBackup.decode(name, bytes)
                        reserve(name, bytes.size.toLong())
                        zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
                    }
                    val schedule = me.rerere.rikkahub.data.orbis.schedule.OrbisScheduleStore.open(context).load()
                    val kaomoji = me.rerere.rikkahub.data.orbis.OrbisKaomojis.open(context).snapshotForBackup()
                    for ((name, bytes) in listOf(
                        OrbisLocalToolBackup.SCHEDULE to OrbisLocalToolBackup.encodeSchedule(schedule),
                        OrbisLocalToolBackup.KAOMOJI to OrbisLocalToolBackup.encodeKaomoji(kaomoji),
                        me.rerere.rikkahub.data.files.FileProtection.PATH to me.rerere.rikkahub.data.files.FileProtection.encode(
                            me.rerere.rikkahub.data.files.FileProtection(File(context.filesDir.canonicalFile,
                                me.rerere.rikkahub.data.files.FileProtection.PATH)).snapshot()).toByteArray(),
                    )) {
                        currentCoroutineContext().ensureActive()
                        reserve(name, bytes.size.toLong())
                        zip.putNextEntry(ZipEntry(name))
                        zip.write(bytes)
                        zip.closeEntry()
                    }
                    val gallery = me.rerere.rikkahub.data.orbis.gallery.GalleryBackup.stageSnapshot(
                        context.filesDir, File(staging, "gallery-snapshot"),
                        checkCancelled = { coroutine.ensureActive() }, beforeFile = ::reserve)
                    for ((name, file) in gallery) {
                        coroutine.ensureActive()
                        addFile(zip, file, name) { coroutine.ensureActive() }
                    }
                    val spaces = me.rerere.rikkahub.data.orbis.spaces.CompanionSpacesBackup.stageSnapshot(
                        context.filesDir, File(staging, "companion-spaces-snapshot"),
                        checkCancelled = { coroutine.ensureActive() }, beforeFile = ::reserve)
                    for ((name, file) in spaces) {
                        coroutine.ensureActive()
                        addFile(zip, file, name) { coroutine.ensureActive() }
                    }
                    val themes = me.rerere.rikkahub.data.orbis.theme.ThemeBackup.stageSnapshot(
                        context.filesDir, File(staging, "themes-snapshot"),
                        checkCancelled = { coroutine.ensureActive() }, beforeFile = ::reserve)
                    for ((name, file) in themes) {
                        coroutine.ensureActive()
                        addFile(zip, file, name) { coroutine.ensureActive() }
                    }
                    val plugins = me.rerere.rikkahub.data.orbis.plugins.PluginBackup.stageSnapshot(
                        context.filesDir, File(staging, "plugins-snapshot"),
                        checkCancelled = { coroutine.ensureActive() }, beforeFile = ::reserve)
                    for ((name, file) in plugins) {
                        coroutine.ensureActive()
                        addFile(zip, file, name) { coroutine.ensureActive() }
                    }
                    val activities = me.rerere.rikkahub.data.orbis.activities.ActivitiesBackup.stageSnapshot(
                        context.filesDir, File(staging, "activities-snapshot"),
                        checkCancelled = { coroutine.ensureActive() }, beforeFile = ::reserve)
                    for ((name, file) in activities) {
                        coroutine.ensureActive()
                        addFile(zip, file, name) { coroutine.ensureActive() }
                    }
                    val policies = ContextPruningBackup.stageSnapshot(
                        context.filesDir, File(staging, "context-pruning-snapshot"),
                        DatabaseBackup.conversationOwners(context, snapshot),
                        checkCancelled = { coroutine.ensureActive() }, beforeFile = ::reserve)
                    for ((name, file) in policies) {
                        coroutine.ensureActive()
                        addFile(zip, file, name) { coroutine.ensureActive() }
                    }
                    val characters = CharacterBackup.stageSnapshot(context.noBackupFilesDir,
                        File(staging, "character-snapshot"), settings.assistants.map { it.id.toString() }.toSet(),
                        checkCancelled = { coroutine.ensureActive() }, beforeFile = ::reserve)
                    for ((name, file) in characters) {
                        coroutine.ensureActive()
                        addFile(zip, file, name) { coroutine.ensureActive() }
                    }
                }
            }
            // Exactly the restore metadata policy, after ZIP footer has been written. No false success
            // for an oversized settings file/database/attachment, entry count or aggregate expansion.
            ZipFile(archive).use { NativeBackupBudget.inspect(archive.length(), it.entries().asSequence()) }
            archive
        } catch (e: Throwable) {
            archive.delete()
            throw e
        } finally {
            staging.deleteRecursively()
        }
    }

    suspend fun stageRestore(archive: File, includeDatabase: Boolean, includeFiles: Boolean, replaceLocalTools: Boolean = false,
        bootstrapSettings: Settings? = null, verifiedCloudSource: VerifiedCloudRestoreSource? = null) =
        withContext(Dispatchers.IO) {
            ArchiveCapacity.requireSize(archive.length(), ArchiveCapacity.MAX_ZIP_BYTES)
            verifiedCloudSource?.let {
                it.validate()
                require(replaceLocalTools && includeDatabase && includeFiles && archive.length() == it.point.bytes) {
                    "verified_restore_source_mismatch"
                }
            }
            restoreMutex.withLock {
                val restore = pendingRestore(context, json)
                val staging = restore.createStagingDirectory()
                try {
                    val payload = File(staging, "payload")
                    val stagedDatabase = File(payload, "database/${SQLiteConfiguration.DATABASE_NAME}")
                    val stagedWal = File(stagedDatabase.path + "-wal")
                    val seen = mutableSetOf<String>()
                    var restoredEntries = 0
                    var archiveEntries = 0
                    var expandedBytes = 0L
                    ZipFile(archive).use { zip ->
                        val budget = NativeBackupBudget.inspect(archive.length(), zip.entries().asSequence())
                        // Reserve extraction plus possible WAL normalization/migration copies before writing.
                        ArchiveCapacity.requireSpace(staging.usableSpace, budget.expandedBytes +
                            if (includeDatabase) 2 * budget.databaseBytes else 0)
                        for (entry in zip.entries()) {
                            currentCoroutineContext().ensureActive()
                            require(++archiveEntries <= ArchiveCapacity.MAX_ENTRIES) { "备份文件数量过多" }
                            if (entry.isDirectory) continue
                            val target = when (entry.name) {
                                "settings.json" -> File(staging, "settings.json")
                                DatabaseBackup.ARCHIVE_DATABASE -> if (includeDatabase) stagedDatabase else null
                                DatabaseBackup.WAL -> if (includeDatabase) stagedWal else null
                                DatabaseBackup.SHM -> null // Rebuilt by SQLite; never restore shared-memory state.
                                else -> if (ConversationRecoveryBackup.inNamespace(entry.name)) {
                                    require(ConversationRecoveryBackup.maxBytes(entry.name) != null) { ConversationRecoveryBackup.INVALID }
                                    if (includeDatabase) ConversationRecoveryBackup.exactFile(File(payload, "no-backup"), entry.name) else null
                                } else if (includeFiles && entry.name.startsWith("${CharacterBackup.DIRECTORY}/")) {
                                    CharacterBackup.exactFile(File(payload, "no-backup"), entry.name)
                                } else if (includeFiles && (OrbisLocalToolBackup.maxBytes(entry.name) != null || isAttachment(entry.name))) {
                                    PendingRestore.resolveInside(File(payload, "files"), entry.name)
                                } else null
                            } ?: continue
                            require(seen.add(entry.name)) { "Duplicate backup entry: ${entry.name}" }
                            check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs()) {
                                "Cannot create backup staging directory"
                            }
                            FileOutputStream(target).use { output ->
                                val coroutine = currentCoroutineContext()
                                expandedBytes += ArchiveCapacity.copyZipEntry(zip, entry, output,
                                    minOf(NativeBackupBudget.entryLimit(entry.name), ArchiveCapacity.MAX_EXPANDED_BYTES - expandedBytes),
                                    { coroutine.ensureActive() }, { ArchiveCapacity.requireSpace(staging.usableSpace, it.toLong()) })
                                output.fd.sync()
                            }
                            restoredEntries++
                        }
                    }
                    require(restoredEntries > 0) { "No selected data found in the backup" }
                    try { OrbisLocalToolBackup.validateStaged(payload) }
                    catch (failure: Exception) {
                        throw IllegalArgumentException(OrbisLocalToolBackup.publicError(failure.message) ?: "本地工具备份校验失败；原数据未更改")
                    }
                    require(!stagedWal.exists() || stagedDatabase.exists()) { "Backup WAL has no matching database" }
                    if (stagedDatabase.exists()) {
                        DatabaseBackup.normalize(context, stagedDatabase)
                        // Reject unsupported schemas before publishing; run supported old migrations on the copy.
                        val room = AppDatabaseFactory.create(context, stagedDatabase.absolutePath)
                        try {
                            DatabaseBackup.checkpoint(room.openHelper.writableDatabase)
                        } finally {
                            room.close()
                        }
                        DatabaseBackup.removeSidecars(stagedDatabase)
                    }
                    if (ConversationRecoveryBackup.hasStaged(payload)) {
                        require(stagedDatabase.isFile) { ConversationRecoveryBackup.INVALID }
                        ConversationRecoveryBackup.validateStaged(payload, DatabaseBackup.conversationOwners(context, stagedDatabase))
                        ConversationRecoveryBackup.requireNoConflicts(payload, context.noBackupFilesDir)
                    }
                    if (ContextPruningBackup.hasStagedPolicies(payload) || VoiceCallBackup.hasStaged(payload)) {
                        try {
                            val owners = if (stagedDatabase.exists()) DatabaseBackup.conversationOwners(context, stagedDatabase)
                                else DatabaseBackup.conversationOwners(requireNotNull(database).openHelper.readableDatabase)
                            ContextPruningBackup.validateOwnership(payload, owners)
                            VoiceCallBackup.validateOwnership(payload, owners)
                        } catch (failure: Exception) {
                            throw IllegalArgumentException(OrbisLocalToolBackup.publicError(failure.message)
                                ?: "上下文清理标记归属校验失败；原数据未更改")
                        }
                    }

                    val settingsFile = File(staging, "settings.json")
                    if (settingsFile.exists()) {
                        val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                        val text = java.io.InputStreamReader(settingsFile.inputStream(), decoder).use { it.readText() }
                        val decoded = json.decodeFromString<Settings>(SettingsJsonMigrator.migrate(text))
                        require(!decoded.init) { "Backup contains uninitialized settings" }
                        val settings = BackupBootstrapConnection.preserve(decoded, bootstrapSettings)
                        // Persist the migrated value once, including generated IDs, for restart/retry consistency.
                        val migrated = json.encodeToString(settings.copy(
                            autoBackup = settings.autoBackup.copy(enabled = false, archiveDirectoryUri = null,
                                controllerAssistant = null, controllerWorkspace = null, controllerDestination = null),
                            connectionProposals = settings.connectionProposals.map { it.copy(alwaysAllow = false) }))
                        ArchiveCapacity.requireSize(migrated.toByteArray(Charsets.UTF_8).size.toLong(), NativeBackupBudget.MAX_SETTINGS_BYTES)
                        PendingRestore.writeDurably(settingsFile, migrated)
                    }
                    validateCharacters(payload, settingsFile, json)
                    if (replaceLocalTools) {
                        // Written only by the native, explicitly confirmed version restore; never
                        // extracted from ZIP input. Automatic recovery continues to preserve conflicts.
                        require(stagedDatabase.isFile && includeFiles && settingsFile.isFile)
                        val before = requireNotNull(settingsStore).settingsFlowRaw.first()
                        PendingRestore.writeDurably(File(staging, "original-settings.json"), json.encodeToString(before))
                        PendingRestore.writeDurably(File(staging, "replace-local-tools"), "explicit-version-restore-v1")
                    }
                    // This source is supplied only by the verified native cloud downloader,
                    // never extracted from an archive. All restores invalidate older epochs.
                    CloudRestoreProof.stage(staging, verifiedCloudSource)
                    currentCoroutineContext().ensureActive()
                    restore.publish(staging)
                } finally {
                    staging.deleteRecursively()
                }
            }
        }

    private fun isAttachment(name: String): Boolean {
        val folder = name.substringBefore('/')
        if (folder !in listOf(FileFolders.UPLOAD, FileFolders.SKILLS, FileFolders.FONTS) || '/' !in name) return false
        val relative = name.substringAfter('/')
        require(relative.isNotBlank()) { "Invalid backup attachment: $name" }
        require(folder == FileFolders.SKILLS || '/' !in relative) { "Invalid backup attachment: $name" }
        return true
    }

    private fun addFile(zip: ZipOutputStream, file: File, name: String, checkCancelled: () -> Unit) {
        val expected = file.length()
        zip.putNextEntry(ZipEntry(name))
        val copied = file.inputStream().use {
            me.rerere.rikkahub.data.sync.importer.RikkaChatArchive.copyLimited(it, zip,
                minOf(expected, NativeBackupBudget.entryLimit(name)), checkCancelled)
        }
        require(copied == expected) { "备份期间源文件发生变化；请停止编辑后重新导出" }
        zip.closeEntry()
    }

    companion object {
        private fun pendingRestore(context: Context, json: Json) = PendingRestore(
            root = File(context.noBackupFilesDir, "backup-restore"),
            databaseFile = context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME),
            filesDir = context.filesDir,
            noBackupFilesDir = context.noBackupFilesDir,
            validateBeforeJournal = { payload ->
                me.rerere.rikkahub.data.orbis.theme.ThemeBackup.validateStaged(payload)
                validateCharacters(payload, File(payload.parentFile, "settings.json"), json)
                if (ConversationRecoveryBackup.hasStaged(payload)) {
                    val staged = File(payload, "database/${SQLiteConfiguration.DATABASE_NAME}")
                    require(staged.isFile) { ConversationRecoveryBackup.INVALID }
                    ConversationRecoveryBackup.validateStaged(payload, DatabaseBackup.conversationOwners(context, staged))
                }
                if (ContextPruningBackup.hasStagedPolicies(payload) || VoiceCallBackup.hasStaged(payload)) {
                    val staged = File(payload, "database/${SQLiteConfiguration.DATABASE_NAME}")
                    val selected = if (staged.exists()) staged else context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME)
                    val owners = DatabaseBackup.conversationOwners(context, selected)
                    ContextPruningBackup.validateOwnership(payload, owners)
                    VoiceCallBackup.validateOwnership(payload, owners)
                }
            },
        )

        private fun validateCharacters(payload: File, settingsFile: File, json: Json) {
            if (!CharacterBackup.hasStagedCharacters(payload)) return
            require(settingsFile.isFile && settingsFile.length() in 1..NativeBackupBudget.MAX_SETTINGS_BYTES) {
                "character_backup_owner"
            }
            val settings = json.decodeFromString<Settings>(settingsFile.readText(Charsets.UTF_8))
            require(!settings.init) { "character_backup_owner" }
            CharacterBackup.validateStaged(payload, settings.assistants.map { it.id.toString() }.toSet(),
                verifyPixels = { file, width, height ->
                    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeFile(file.path, bounds)
                    require(bounds.outMimeType == "image/png" && bounds.outWidth == width && bounds.outHeight == height) {
                        "character_backup_invalid"
                    }
                    val image = android.graphics.BitmapFactory.decodeFile(file.path)
                    requireNotNull(image) { "character_backup_invalid" }.recycle()
                })
        }

        /** Must finish before Koin, Room, SettingsStore or any background consumers are initialized. */
        suspend fun applyPendingRestore(context: Context, json: Json): Boolean = withContext(Dispatchers.IO) {
            // A pending restore may replace assistant identities. Invalidate only device-local
            // widget bindings before it starts; never carry a desktop route through restoration.
            if (File(context.noBackupFilesDir, "backup-restore/pending").isDirectory) {
                me.rerere.rikkahub.ui.widget.CharacterWidgetBindings.invalidateForRestore(context)
            }
            pendingRestore(context, json).apply { settingsJson ->
                SettingsStore.restoreBeforeInitialization(context, json.decodeFromString<Settings>(settingsJson))
            }
        }
    }
}
