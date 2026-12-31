package me.rerere.rikkahub.data.orbis.character

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private val wardrobeGalleryKinds = setOf(CharacterAssetKind.POSE, CharacterAssetKind.EXPRESSION)

@Serializable
data class CharacterWardrobeOutfit(
    val id: String,
    val name: String,
    val assets: List<CharacterAsset>,
    val widgetAssetId: String? = null,
    val widgetExpressionId: String? = null,
    val updatedAt: Long = 0L,
) {
    val hasAmbientArt: Boolean
        get() = CharacterPresentation(assets = assets).hasAmbientArt

    fun preferredPreviewAsset(): CharacterAsset? =
        CharacterPresentation(
            assets = assets,
            widgetAssetId = widgetAssetId,
            widgetExpressionId = widgetExpressionId,
        ).preferredWidgetPose() ?: assets.firstOrNull { it.kind == CharacterAssetKind.POSE }
}

@Serializable
data class CharacterWardrobeState(
    val version: Int = 1,
    val activeOutfitId: String? = null,
    val outfits: List<CharacterWardrobeOutfit> = emptyList(),
) {
    /**
     * Reconciles [activeOutfitId] against the assistant's live [CharacterProfile] so full-pack
     * replacement, builtin clear, or backup restore never leave a stale active badge or clobber
     * an unrelated wardrobe outfit on the next switch.
     */
    fun resolvedActiveOutfitId(profile: CharacterProfile): String? {
        val currentPoseHashes = profile.presentation.assets
            .filter { it.kind == CharacterAssetKind.POSE }
            .map { it.sha256 }
            .toSet()
        if (currentPoseHashes.isEmpty() || outfits.isEmpty()) return null
        val currentActive = activeOutfitId?.let { id -> outfits.firstOrNull { it.id == id } }
        if (currentActive != null) {
            val activeHashes = currentActive.assets
                .filter { it.kind == CharacterAssetKind.POSE }
                .map { it.sha256 }
                .toSet()
            if (activeHashes == currentPoseHashes) return currentActive.id
        }
        outfits.firstOrNull { outfit ->
            outfit.assets.filter { it.kind == CharacterAssetKind.POSE }.map { it.sha256 }.toSet() == currentPoseHashes
        }?.let { return it.id }
        if (currentActive != null) {
            val activeHashes = currentActive.assets
                .filter { it.kind == CharacterAssetKind.POSE }
                .map { it.sha256 }
                .toSet()
            if (activeHashes.any { it in currentPoseHashes }) return currentActive.id
        }
        return null
    }
}

data class CharacterWardrobeBatchResult(
    val profile: CharacterProfile,
    val wardrobe: CharacterWardrobeState,
    val importedNames: List<String>,
    val activatedName: String?,
    val autoSavedOriginal: Boolean,
)

/**
 * Per-owner multi-outfit wardrobe stored in a dedicated sibling namespace (`orbis-character-wardrobes`)
 * so active `orbis-characters/<owner>/profile.json` stays <= 64 assets and 100% compatible with
 * `CharacterBackup` and single-pack export. Switching outfits reuses `CharacterStore.installWidgetGallery`,
 * strictly preserving portrait, hit regions, room, card, colors, lines, greetings, notes, and unlock settings.
 */
class CharacterWardrobeStore(base: File, owner: String) {
    private val root: File
    private val lock: Any

    init {
        require(CharacterRules.owner(owner)) { "character_owner" }
        val namespace = File(base.canonicalFile, NAMESPACE)
        root = File(namespace, owner)
        require(namespace.canonicalFile == namespace && root.canonicalFile == root) { "character_path" }
        lock = locks.computeIfAbsent(root.path) { Any() }
    }

    private fun file(name: String): File = File(root, name).also {
        require(it.canonicalFile == it.absoluteFile && !Files.isSymbolicLink(it.toPath())) { "character_path" }
    }

    fun read(): CharacterWardrobeState = synchronized(lock) {
        readLocked()
    }

    private fun readLocked(): CharacterWardrobeState {
        val f = file(INDEX_FILE)
        if (!f.exists()) return CharacterWardrobeState()
        val parsed = CharacterStore.json.decodeFromString<CharacterWardrobeState>(
            f.inputStream().use { it.characterReadBounded(WARDROBE_JSON_BYTES) }.toString(Charsets.UTF_8)
        )
        validateState(parsed)
        return parsed
    }

    fun previewFile(outfit: CharacterWardrobeOutfit): File? = synchronized(lock) {
        val asset = outfit.preferredPreviewAsset() ?: return@synchronized null
        val target = file("${asset.sha256}.png")
        target.takeIf { it.isFile && it.length() in 1..CharacterRules.IMAGE_BYTES.toLong() }
    }

    fun assetBytes(asset: CharacterAsset): ByteArray = synchronized(lock) {
        assetBytesLocked(asset.sha256)
    }

    private fun assetBytesLocked(sha256: String): ByteArray {
        require(sha256.matches(SHA_REGEX)) { "character_image" }
        return file("$sha256.png").inputStream()
            .use { it.characterReadBounded(CharacterRules.IMAGE_BYTES) }
            .also { require(characterSha(it) == sha256) { "character_image" } }
    }

    /**
     * Snapshots the assistant's current active POSE + EXPRESSION gallery into the wardrobe.
     * Useful when saving a hand-assembled custom gallery before trying another outfit.
     */
    fun saveCurrentAsOutfit(
        store: CharacterStore,
        name: String,
        now: Long = System.currentTimeMillis(),
    ): CharacterWardrobeState = synchronized(lock) {
        val cleanName = normalizeOutfitName(name, fallback = DEFAULT_ORIGINAL_NAME)
        val current = store.read()
        val gallery = current.presentation.assets.filter { it.kind in wardrobeGalleryKinds }
        require(gallery.any { it.kind == CharacterAssetKind.POSE }) { "character_missing" }
        val bytesBySha = gallery.distinctBy { it.sha256 }.associate { asset ->
            asset.sha256 to store.assetBytes(asset)
        }
        val state = readLocked()
        val existingIndex = state.outfits.indexOfFirst { it.name == cleanName }
        require(existingIndex >= 0 || state.outfits.size < MAX_OUTFITS) { "character_wardrobe_full" }
        bytesBySha.forEach { (sha, bytes) -> writeAssetIfMissingLocked(sha, bytes) }
        val outfitId = if (existingIndex >= 0) state.outfits[existingIndex].id else newOutfitId()
        val outfit = CharacterWardrobeOutfit(
            id = outfitId,
            name = cleanName,
            assets = gallery,
            widgetAssetId = current.presentation.widgetAssetId?.takeIf { id -> gallery.any { it.id == id } },
            widgetExpressionId = current.presentation.widgetExpressionId?.takeIf { id -> gallery.any { it.id == id } },
            updatedAt = now,
        )
        val updatedList = if (existingIndex >= 0) {
            state.outfits.toMutableList().apply { set(existingIndex, outfit) }
        } else {
            state.outfits + outfit
        }
        val next = state.copy(activeOutfitId = outfit.id, outfits = updatedList)
        saveStateLocked(next)
        pruneUnreferencedAssetsLocked(next)
        next
    }

    /**
     * Imports a single gallery-only CharacterDraft into the wardrobe and optionally activates it immediately.
     * On first wardrobe use, automatically preserves the assistant's pre-existing gallery as "原形象".
     */
    fun importGalleryToWardrobe(
        store: CharacterStore,
        draft: CharacterDraft,
        expectedRevision: Long,
        outfitName: String? = null,
        activate: Boolean = true,
        now: Long = System.currentTimeMillis(),
    ): CharacterWardrobeBatchResult = importMultipleGalleriesToWardrobe(
        store = store,
        drafts = listOf(outfitName to draft),
        expectedRevision = expectedRevision,
        activateFirst = activate,
        now = now,
    )

    /**
     * Batch-imports 1..N gallery ZIP drafts into the wardrobe in a single user action.
     * All incoming drafts are validated upfront before modifying disk or switching the active gallery.
     */
    fun importMultipleGalleriesToWardrobe(
        store: CharacterStore,
        drafts: List<Pair<String?, CharacterDraft>>,
        expectedRevision: Long,
        activateFirst: Boolean = true,
        now: Long = System.currentTimeMillis(),
    ): CharacterWardrobeBatchResult = synchronized(lock) {
        require(drafts.isNotEmpty()) { "character_archive" }
        drafts.forEach { (_, draft) ->
            require(draft.isWidgetGallery()) { "character_archive" }
            val incoming = requireNotNull(draft.presentation)
            require(draft.assets.keys == incoming.assets.map { it.sha256 }.toSet()) { "character_assets" }
            draft.assets.forEach { (sha, bytes) ->
                require(bytes.size in 8..CharacterRules.IMAGE_BYTES && characterSha(bytes) == sha) { "character_image" }
            }
        }

        val currentProfile = store.read()
        require(currentProfile.revision == expectedRevision) { "character_conflict" }

        var state = readLocked()
        var autoSavedOriginal = false
        var mutableOutfits = state.outfits.toMutableList()
        val pendingPngs = linkedMapOf<String, ByteArray>()

        // Auto-backup existing active gallery on first wardrobe use so the human never loses their old look.
        val currentGallery = currentProfile.presentation.assets.filter { it.kind in wardrobeGalleryKinds }
        val currentPoseHashes = currentGallery.filter { it.kind == CharacterAssetKind.POSE }.map { it.sha256 }.toSet()
        val incomingFirstHashes = drafts.first().second.presentation?.assets
            .orEmpty().filter { it.kind == CharacterAssetKind.POSE }.map { it.sha256 }.toSet()
        if (mutableOutfits.isEmpty() && currentPoseHashes.isNotEmpty() && currentPoseHashes != incomingFirstHashes) {
            val origBytes = runCatching {
                currentGallery.distinctBy { it.sha256 }.associate { it.sha256 to store.assetBytes(it) }
            }.getOrNull()
            if (origBytes != null) {
                pendingPngs.putAll(origBytes)
                val originalTitle = normalizeOutfitName(
                    currentProfile.pack?.title?.takeIf { it.isNotBlank() && it != "未命名角色" },
                    fallback = DEFAULT_ORIGINAL_NAME,
                )
                val incomingTitles = drafts.map { (override, d) ->
                    normalizeOutfitName(override ?: d.pack.title, fallback = "新套装")
                }.toSet()
                val safeOriginalName = if (originalTitle in incomingTitles) DEFAULT_ORIGINAL_NAME else originalTitle
                mutableOutfits += CharacterWardrobeOutfit(
                    id = newOutfitId(),
                    name = safeOriginalName,
                    assets = currentGallery,
                    widgetAssetId = currentProfile.presentation.widgetAssetId?.takeIf { id -> currentGallery.any { it.id == id } },
                    widgetExpressionId = currentProfile.presentation.widgetExpressionId?.takeIf { id -> currentGallery.any { it.id == id } },
                    updatedAt = now,
                )
                autoSavedOriginal = true
            }
        }

        val importedIds = mutableListOf<String>()
        val importedNames = mutableListOf<String>()
        drafts.forEachIndexed { index, (overrideName, draft) ->
            val incoming = requireNotNull(draft.presentation)
            val cleanName = normalizeOutfitName(overrideName ?: draft.pack.title, fallback = "套装 ${index + 1}")
            val existingIdx = mutableOutfits.indexOfFirst { it.name == cleanName }
            require(existingIdx >= 0 || mutableOutfits.size < MAX_OUTFITS) { "character_wardrobe_full" }
            pendingPngs.putAll(draft.assets)
            val outfitId = if (existingIdx >= 0) mutableOutfits[existingIdx].id else newOutfitId()
            val outfit = CharacterWardrobeOutfit(
                id = outfitId,
                name = cleanName,
                assets = incoming.assets,
                widgetAssetId = incoming.preferredWidgetPose()?.id,
                widgetExpressionId = incoming.widgetExpressionId?.takeIf { id -> incoming.assets.any { it.id == id } },
                updatedAt = now + index,
            )
            if (existingIdx >= 0) {
                mutableOutfits[existingIdx] = outfit
            } else {
                mutableOutfits += outfit
            }
            importedIds += outfit.id
            importedNames += outfit.name
        }

        // Write verified PNGs first, then activate the first imported outfit (if requested), then commit wardrobe.json.
        pendingPngs.forEach { (sha, bytes) -> writeAssetIfMissingLocked(sha, bytes) }

        val targetActiveId = if (activateFirst) importedIds.first() else state.activeOutfitId
        val nextProfile = if (activateFirst) {
            store.installWidgetGallery(drafts.first().second, expectedRevision)
        } else {
            currentProfile
        }

        state = CharacterWardrobeState(
            version = 1,
            activeOutfitId = targetActiveId,
            outfits = mutableOutfits,
        )
        saveStateLocked(state)
        pruneUnreferencedAssetsLocked(state)

        CharacterWardrobeBatchResult(
            profile = nextProfile,
            wardrobe = state,
            importedNames = importedNames,
            activatedName = if (activateFirst) importedNames.firstOrNull() else null,
            autoSavedOriginal = autoSavedOriginal,
        )
    }

    /**
     * Switches the active widget/pet gallery to a saved outfit in one tap.
     * Syncs any manual edits on the currently active outfit before swapping, then delegates to
     * `CharacterStore.installWidgetGallery` so portrait, card, greeting, lines, and preferences stay intact.
     */
    fun activateOutfit(
        store: CharacterStore,
        outfitId: String,
        expectedRevision: Long,
        now: Long = System.currentTimeMillis(),
    ): Pair<CharacterProfile, CharacterWardrobeState> = synchronized(lock) {
        val state = readLocked()
        val target = state.outfits.firstOrNull { it.id == outfitId }
            ?: throw IllegalArgumentException("character_wardrobe_missing")

        val currentProfile = store.read()
        require(currentProfile.revision == expectedRevision) { "character_conflict" }

        val mutableOutfits = state.outfits.toMutableList()
        // Sync back local pose/expression edits ONLY when the active profile genuinely matches prevId;
        // never clobber a saved outfit after a full-pack replace or backup restore.
        val prevId = state.resolvedActiveOutfitId(currentProfile)
        if (prevId != null && prevId != outfitId) {
            val prevIdx = mutableOutfits.indexOfFirst { it.id == prevId }
            val currentGallery = currentProfile.presentation.assets.filter { it.kind in wardrobeGalleryKinds }
            if (prevIdx >= 0 && currentGallery.any { it.kind == CharacterAssetKind.POSE }) {
                val syncedBytes = runCatching {
                    currentGallery.distinctBy { it.sha256 }.associate { it.sha256 to store.assetBytes(it) }
                }.getOrNull()
                if (syncedBytes != null) {
                    syncedBytes.forEach { (sha, bytes) -> writeAssetIfMissingLocked(sha, bytes) }
                    mutableOutfits[prevIdx] = mutableOutfits[prevIdx].copy(
                        assets = currentGallery,
                        widgetAssetId = currentProfile.presentation.widgetAssetId?.takeIf { id -> currentGallery.any { it.id == id } },
                        widgetExpressionId = currentProfile.presentation.widgetExpressionId?.takeIf { id -> currentGallery.any { it.id == id } },
                        updatedAt = now,
                    )
                }
            }
        }

        val targetBytes = target.assets.distinctBy { it.sha256 }.associate { asset ->
            asset.sha256 to assetBytesLocked(asset.sha256)
        }
        val preview = requireNotNull(target.preferredPreviewAsset()) { "character_assets" }
        val draft = CharacterDraft(
            pack = CharacterPack(
                title = target.name,
                sha256 = preview.sha256,
                width = preview.width,
                height = preview.height,
            ),
            interactions = CharacterInteractions(),
            png = requireNotNull(targetBytes[preview.sha256]) { "character_image" },
            presentation = CharacterPresentation(
                assets = target.assets,
                widgetAssetId = target.widgetAssetId,
                widgetExpressionId = target.widgetExpressionId,
            ),
            assets = targetBytes,
        )

        val updatedProfile = store.installWidgetGallery(draft, expectedRevision)
        val nextState = CharacterWardrobeState(
            version = 1,
            activeOutfitId = outfitId,
            outfits = mutableOutfits,
        )
        saveStateLocked(nextState)
        pruneUnreferencedAssetsLocked(nextState)
        updatedProfile to nextState
    }

    /** Clears the active outfit pointer without deleting saved outfits (e.g. after full-pack replace or clear). */
    fun clearActiveSelection(): CharacterWardrobeState = synchronized(lock) {
        val state = readLocked()
        if (state.activeOutfitId == null) return@synchronized state
        val next = state.copy(activeOutfitId = null)
        saveStateLocked(next)
        next
    }

    /** Cycles to the next saved outfit in the wardrobe (used by desktop pet long-press "换装"). */
    fun cycleNextOutfit(
        store: CharacterStore,
        now: Long = System.currentTimeMillis(),
    ): CharacterWardrobeOutfit? = synchronized(lock) {
        val state = readLocked()
        if (state.outfits.size < 2) return@synchronized null
        val currentProfile = store.read()
        val resolvedActive = state.resolvedActiveOutfitId(currentProfile)
        val curIdx = state.outfits.indexOfFirst { it.id == resolvedActive }
        val nextOutfit = state.outfits[(curIdx + 1).mod(state.outfits.size)]
        activateOutfit(store, nextOutfit.id, currentProfile.revision, now)
        nextOutfit
    }

    fun renameOutfit(outfitId: String, newName: String, now: Long = System.currentTimeMillis()): CharacterWardrobeState = synchronized(lock) {
        val cleanName = normalizeOutfitName(newName, fallback = "")
        require(cleanName.isNotEmpty()) { "character_assets" }
        val state = readLocked()
        val idx = state.outfits.indexOfFirst { it.id == outfitId }
        require(idx >= 0) { "character_wardrobe_missing" }
        val updated = state.outfits.toMutableList().apply {
            set(idx, this[idx].copy(name = cleanName, updatedAt = now))
        }
        val next = state.copy(outfits = updated)
        saveStateLocked(next)
        next
    }

    fun deleteOutfit(outfitId: String): CharacterWardrobeState = synchronized(lock) {
        val state = readLocked()
        val remaining = state.outfits.filterNot { it.id == outfitId }
        require(remaining.size != state.outfits.size) { "character_wardrobe_missing" }
        val next = state.copy(
            activeOutfitId = state.activeOutfitId?.takeIf { id -> remaining.any { it.id == id } },
            outfits = remaining,
        )
        saveStateLocked(next)
        pruneUnreferencedAssetsLocked(next)
        next
    }

    private fun validateState(state: CharacterWardrobeState) {
        require(state.version == 1 && state.outfits.size <= MAX_OUTFITS) { "character_assets" }
        val ids = state.outfits.map { it.id }
        require(ids.distinct().size == ids.size) { "character_assets" }
        state.outfits.forEach { outfit ->
            require(outfit.id.matches(OUTFIT_ID_REGEX)) { "character_assets" }
            require(CharacterRules.text(outfit.name, MAX_NAME_CHARS, blank = false)) { "character_assets" }
            require(outfit.assets.isNotEmpty() && outfit.assets.size <= 64) { "character_assets" }
            require(outfit.assets.all { it.kind in wardrobeGalleryKinds }) { "character_assets" }
            require(outfit.assets.any { it.kind == CharacterAssetKind.POSE }) { "character_assets" }
            validatePresentation(
                CharacterPresentation(
                    assets = outfit.assets,
                    widgetAssetId = outfit.widgetAssetId?.takeIf { id -> outfit.assets.any { it.id == id } },
                    widgetExpressionId = outfit.widgetExpressionId?.takeIf { id -> outfit.assets.any { it.id == id } },
                )
            )
        }
    }

    private fun saveStateLocked(state: CharacterWardrobeState) {
        validateState(state)
        val bytes = CharacterStore.json.encodeToString(state).toByteArray(Charsets.UTF_8)
        require(bytes.size <= WARDROBE_JSON_BYTES) { "character_too_large" }
        atomicLocked(INDEX_FILE, bytes)
    }

    private fun writeAssetIfMissingLocked(sha256: String, bytes: ByteArray) {
        require(sha256.matches(SHA_REGEX) && bytes.size in 8..CharacterRules.IMAGE_BYTES && characterSha(bytes) == sha256) {
            "character_image"
        }
        val target = file("$sha256.png")
        if (target.isFile && target.length() == bytes.size.toLong()) {
            val ok = runCatching {
                characterSha(target.inputStream().use { it.characterReadBounded(CharacterRules.IMAGE_BYTES) }) == sha256
            }.getOrDefault(false)
            if (ok) return
        }
        atomicLocked("$sha256.png", bytes)
    }

    private fun pruneUnreferencedAssetsLocked(state: CharacterWardrobeState) {
        val keep = state.outfits.flatMap { it.assets }.map { it.sha256 }.toSet()
        root.listFiles().orEmpty()
            .filter { it.name.matches(PNG_FILE_REGEX) && it.name.removeSuffix(".png") !in keep }
            .forEach { if (it.canonicalFile == it.absoluteFile && !Files.isSymbolicLink(it.toPath())) it.delete() }
    }

    private fun atomicLocked(name: String, bytes: ByteArray) {
        require(root.isDirectory || root.mkdirs()) { "character_storage" }
        require(root.canonicalFile == root.absoluteFile) { "character_path" }
        val temporary = file("pending-${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temporary).use { it.write(bytes); it.fd.sync() }
            Files.move(temporary.toPath(), file(name).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
    }

    companion object {
        const val NAMESPACE = "orbis-character-wardrobes"
        const val MAX_OUTFITS = 16
        const val MAX_NAME_CHARS = 24
        const val DEFAULT_ORIGINAL_NAME = "原形象"
        private const val INDEX_FILE = "wardrobe.json"
        private const val WARDROBE_JSON_BYTES = 1024 * 1024
        private val SHA_REGEX = Regex("[a-f0-9]{64}")
        private val PNG_FILE_REGEX = Regex("[a-f0-9]{64}\\.png")
        private val OUTFIT_ID_REGEX = Regex("outfit_[a-f0-9]{12}")
        private val locks = ConcurrentHashMap<String, Any>()

        private fun newOutfitId(): String = "outfit_" + UUID.randomUUID().toString().replace("-", "").take(12)

        internal fun normalizeOutfitName(raw: String?, fallback: String): String {
            val cleaned = raw.orEmpty()
                .filterNot { it.isISOControl() }
                .trim()
                .removeSuffix(".zip")
                .removeSuffix(".ZIP")
                .trim()
                .take(MAX_NAME_CHARS)
            return cleaned.ifBlank { fallback }
        }
    }
}
