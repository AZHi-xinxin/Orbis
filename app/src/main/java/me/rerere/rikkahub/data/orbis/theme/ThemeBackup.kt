package me.rerere.rikkahub.data.orbis.theme

import java.io.File
import java.io.FileOutputStream
import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.data.sync.importer.ArchiveCapacity

/** Explicit FILES backup only. Pending applications and auto-apply permission never travel. */
internal object ThemeBackup {
    private val path = Regex("orbis-themes/([A-Za-z0-9_-]{1,80})/(themes\\.json|[a-f0-9]{64}\\.(png|jpg|webp|ttf|otf))")
    fun maxBytes(name: String): Int? = path.matchEntire(name)?.let { if (it.groupValues[2] == "themes.json") 2 * 1024 * 1024 else 10 * 1024 * 1024 }
    private fun exact(root: File, name: String): File = File(root.canonicalFile, name).also {
        require(it.canonicalFile == it.absoluteFile && it.toPath().startsWith(root.canonicalFile.toPath())) { "theme_backup_path" }
    }
    private fun owners(root: File): List<File> {
        val folder = exact(root, "orbis-themes")
        if (!folder.exists()) return emptyList()
        require(folder.isDirectory) { "theme_backup_path" }
        return folder.listFiles().orEmpty().map { owner ->
            require(owner.isDirectory && owner.name.matches(Regex("[A-Za-z0-9_-]{1,80}")) && owner.canonicalFile == owner.absoluteFile) { "theme_backup_path" }
            owner
        }
    }
    private fun read(file: File, name: String): ByteArray {
        require(file.isFile && file.canonicalFile == file.absoluteFile && file.length() in 1..requireNotNull(maxBytes(name)).toLong()) { "theme_backup_invalid" }
        return file.inputStream().use { input ->
            val out = java.io.ByteArrayOutputStream(); val buffer = ByteArray(8192)
            while (true) { val n = input.read(buffer); if (n < 0) break
                require(out.size().toLong() + n <= requireNotNull(maxBytes(name))) { "theme_backup_invalid" }; out.write(buffer, 0, n) }
            out.toByteArray()
        }
    }
    fun validate(name: String, bytes: ByteArray) {
        require(bytes.size in 1..requireNotNull(maxBytes(name))) { "theme_backup_invalid" }
        if (!name.endsWith("/themes.json")) {
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            val fileName = name.substringAfterLast('/')
            require(fileName.substringBefore('.') == hash) { "theme_backup_invalid" }
            val ext = fileName.substringAfterLast('.')
            if (ext == "ttf" || ext == "otf") {
                try { inspectFontBytes(bytes, expectedExtension = ext) } catch (_: Exception) { error("theme_backup_invalid") }
            }
        } else {
            val state = themeJson.decodeFromString<ThemeState>(bytes.toString(Charsets.UTF_8))
            require(state.schema == 1 && state.entries.size <= 30 && state.entries.map { it.id }.distinct().size == state.entries.size) { "theme_backup_invalid" }
            state.launcher.validate(); state.validateExpressions()
            state.validateInterfaceBackgroundStrength()
            state.customFont?.validate()
            require(state.messageNotes.size <= THEME_BUBBLE_NOTE_MAX_ENTRIES) { "theme_backup_invalid" }
            state.messageNotes.forEach { (id, note) ->
                require(isCanonicalBubbleNoteMessageId(id)) { "theme_backup_invalid" }
                note.validate()
            }
            state.entries.forEach { e ->
                require(e.id.matches(Regex("[A-Za-z0-9_-]{1,80}")) && e.authorRole in setOf("ai", "human") && e.revision >= 0 && e.versions.size <= 20) { "theme_backup_invalid" }
                e.draft?.validate(); e.versions.forEach { it.body.validate() }
            }
            (listOfNotNull(state.active,state.pending) + state.previous.filterNotNull()).forEach { require(state.resolve(it) != null) { "theme_backup_invalid" } }
        }
    }
    private fun validateAssetFile(file: File, name: String) {
        val limit = requireNotNull(maxBytes(name)) { "theme_backup_path" }
        require(file.isFile && file.canonicalFile == file.absoluteFile && file.length() in 1..limit.toLong()) { "theme_backup_invalid" }
        val fileName = name.substringAfterLast('/')
        val expectedHash = fileName.substringBefore('.')
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        var total = 0L
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                require(total <= limit.toLong()) { "theme_backup_invalid" }
                digest.update(buffer, 0, n)
            }
        }
        require(total > 0L) { "theme_backup_invalid" }
        val actualHash = digest.digest().joinToString("") { "%02x".format(it) }
        require(actualHash == expectedHash) { "theme_backup_invalid" }
        val ext = fileName.substringAfterLast('.')
        if (ext == "ttf" || ext == "otf") {
            val fontBytes = read(file, name)
            try { inspectFontBytes(fontBytes, expectedExtension = ext) } catch (_: Exception) { error("theme_backup_invalid") }
        }
    }
    private fun copyAssetFile(source: File, target: File, name: String) {
        validateAssetFile(source, name)
        val length = source.length()
        require(target.parentFile.isDirectory || target.parentFile.mkdirs()) { "theme_backup_path" }
        ArchiveCapacity.requireSpace(target.parentFile.usableSpace, length)
        val tmp = File(target.parentFile, ".copy-${java.util.UUID.randomUUID()}.tmp")
        try {
            source.inputStream().use { input ->
                FileOutputStream(tmp).use { output ->
                    val buffer = ByteArray(8192)
                    var copied = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        copied += n
                        require(copied <= length) { "theme_backup_invalid" }
                        output.write(buffer, 0, n)
                    }
                    output.fd.sync()
                }
            }
            validateAssetFile(tmp, name)
            try {
                java.nio.file.Files.move(tmp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Exception) {
                java.nio.file.Files.move(tmp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }
    private fun validateOwner(root: File, owner: File): List<Pair<String, File>> {
        val store = ThemeRepository(owner); val state = store.snapshot()
        val assets = state.entries.flatMap { e -> e.versions.flatMap { it.body.assets } + e.draft?.assets.orEmpty() }.toSet() +
            state.standaloneAvatarFrames?.assetList().orEmpty() +
            state.pendingAvatarFrames?.assetList().orEmpty() +
            state.messageNotes.values.mapNotNull { it.asset }
        assets.forEach { require(store.asset(it).isFile) { "theme_backup_asset_missing" } }
        (listOfNotNull(state.customFont?.asset) + state.messageNotes.values.mapNotNull { it.fontAsset }).distinct()
            .forEach { require(store.fontAsset(it).isFile) { "theme_backup_asset_missing" } }
        val knownAssets = store.assets().toSet() + store.fonts().toSet()
        return owner.listFiles().orEmpty().filter { it.name == "themes.json" || it.name in knownAssets }.map { file ->
            val name = "orbis-themes/${owner.name}/${file.name}"; val exact = exact(root, name)
            if (file.name == "themes.json") validate(name, read(exact, name))
            else validateAssetFile(exact, name)
            name to exact
        }
    }
    fun stageSnapshot(filesDir: File, destination: File, checkCancelled: () -> Unit = {}, beforeFile: (String, Long) -> Unit = { _, _ -> }): List<Pair<String, File>> {
        val result = mutableListOf<Pair<String,File>>()
        owners(filesDir).forEach { owner ->
            ThemeRepository(owner).withLock {
                validateOwner(filesDir, owner).forEach { (name, source) ->
                    checkCancelled()
                    val target = exact(destination, name); require(!target.exists()); require(target.parentFile.isDirectory || target.parentFile.mkdirs())
                    if (source.name == "themes.json") {
                        val bytes = themeJson.encodeToString(ThemeRepository(owner).snapshot().copy(autoApply = emptySet(), pending = null, allowAiApply = false, allowMoodEffects = false, bodyManualAnchor = null)).toByteArray()
                        beforeFile(name, bytes.size.toLong())
                        ArchiveCapacity.requireSpace(target.parentFile.usableSpace, bytes.size.toLong())
                        FileOutputStream(target).use { it.write(bytes); it.fd.sync() }
                    } else {
                        beforeFile(name, source.length())
                        copyAssetFile(source, target, name)
                    }
                    result += name to target
                }
            }
        }
        return result
    }
    fun validateStaged(payload: File) { val root=File(payload,"files"); owners(root).forEach { validateOwner(root,it) } }
    fun prepareBeforeJournal(payload: File, live: File) {
        validateStaged(payload)
        val root = File(payload, "files")
        owners(root).forEach { incoming ->
            val source = ThemeRepository(incoming).snapshot()
            val liveOwner = exact(live, "orbis-themes/${incoming.name}")
            val liveRepo = ThemeRepository(liveOwner)
            val old = liveRepo.snapshot()
            val byId = old.entries.associateBy { it.id }
            require(source.entries.all { byId[it.id] == null || byId[it.id] == it }) { "theme_backup_conflict" }
            val merged = old.copy(entries = old.entries + source.entries.filter { it.id !in byId })
            require(merged.entries.size <= 30) { "theme_backup_conflict" }
            val mergedNotes = (source.messageNotes + old.messageNotes).pruneToBubbleNoteLimit()
            val localHasThemes = old.entries.isNotEmpty() || old.standaloneAvatarFrames != null
            val restored = if (!localHasThemes) {
                source.copy(
                    autoApply = emptySet(),
                    pending = null,
                    allowAiApply = false,
                    allowMoodEffects = false,
                    bodyManualAnchor = null,
                    customFont = old.customFont ?: source.customFont,
                    messageNotes = mergedNotes,
                )
            } else {
                merged.copy(
                    customFont = old.customFont ?: source.customFont,
                    messageNotes = mergedNotes,
                )
            }
            val restoredBytes = themeJson.encodeToString(restored).toByteArray(Charsets.UTF_8)
            require(restoredBytes.size <= 2 * 1024 * 1024) { "theme_backup_conflict" }
            validate("orbis-themes/${incoming.name}/themes.json", restoredBytes)
            // Verify every incoming asset against any same-named live file (content-addressed SHA-256 check).
            validateOwner(root, incoming).filter { !it.first.endsWith("/themes.json") }.forEach { (name, _) ->
                val target = exact(live, name)
                if (target.exists()) {
                    try { validateAssetFile(target, name) } catch (_: Exception) { error("theme_backup_conflict") }
                }
            }
            // Stream-copy live assets & fonts needed by the merged store into staging without bulk heap buffering.
            (old.entries.flatMap { e -> e.versions.flatMap { it.body.assets } + e.draft?.assets.orEmpty() } +
                old.standaloneAvatarFrames?.assetList().orEmpty() +
                old.pendingAvatarFrames?.assetList().orEmpty() +
                listOfNotNull(old.customFont?.asset) +
                old.messageNotes.values.mapNotNull { it.asset } +
                old.messageNotes.values.mapNotNull { it.fontAsset } +
                liveRepo.fonts()).distinct().forEach { asset ->
                val name = "orbis-themes/${incoming.name}/$asset"
                val destination = exact(root, name)
                if (!destination.exists()) {
                    val sourceFile = exact(live, name)
                    if (sourceFile.exists()) copyAssetFile(sourceFile, destination, name)
                }
            }
            val themesFile = exact(incoming, "themes.json")
            ArchiveCapacity.requireSpace(themesFile.parentFile.usableSpace, restoredBytes.size.toLong())
            FileOutputStream(themesFile).use { it.write(restoredBytes); it.fd.sync() }
            // Re-validate the actual final staged store through ThemeRepository before journaling.
            validateOwner(root, incoming)
        }
    }
    fun stripRestoredPermissions(payload: File) {
        val root = File(payload, "files")
        owners(root).forEach { owner ->
            val state = ThemeRepository(owner).snapshot()
            val stripped = state.copy(autoApply = emptySet(), pending = null, allowAiApply = false, allowMoodEffects = false, bodyManualAnchor = null)
            val bytes = themeJson.encodeToString(stripped).toByteArray(Charsets.UTF_8)
            require(bytes.size <= 2 * 1024 * 1024) { "theme_backup_invalid" }
            val themesFile = exact(owner, "themes.json")
            ArchiveCapacity.requireSpace(themesFile.parentFile.usableSpace, bytes.size.toLong())
            FileOutputStream(themesFile).use { it.write(bytes); it.fd.sync() }
            validateOwner(root, owner)
        }
    }
}
