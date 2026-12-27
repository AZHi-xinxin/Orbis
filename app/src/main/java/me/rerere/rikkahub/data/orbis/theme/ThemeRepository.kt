package me.rerere.rikkahub.data.orbis.theme

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Every transaction rereads disk under the owner's lock, including after a backup restore. */
internal class ThemeRepository(private val root: File, private val availableBytes: (File) -> Long = { it.usableSpace }) {
    private val lock = locks.getOrPut(root.absolutePath) { Any() }
    val changes: StateFlow<Long> get() = signals.getOrPut(root.absolutePath) { MutableStateFlow(0) }
    init { require(root.parentFile.name == "orbis-themes" && root.name.matches(Regex("[A-Za-z0-9_-]{1,80}"))) }
    private fun file(name: String): File {
        require(name.matches(Regex("[A-Za-z0-9_.-]{1,100}")))
        val file = File(root, name)
        check(root.canonicalFile == root.absoluteFile && file.canonicalFile == file.absoluteFile) { "theme_path_changed" }
        return file
    }
    fun <T> withLock(block: () -> T): T = synchronized(lock, block)
    fun cachedLauncher(): ThemeLauncherLayout? = launcherCache[root.absolutePath]
    fun snapshot(): ThemeState = synchronized(lock) {
        val f = file("themes.json")
        if (!f.exists()) return@synchronized ThemeState().also { launcherCache[root.absolutePath] = it.launcher }
        check(f.length() <= 2 * 1024 * 1024) { "theme_store_invalid" }
        themeJson.decodeFromString<ThemeState>(f.readText()).also { state ->
            check(state.schema == 1 && state.entries.size <= 30 && state.entries.map { it.id }.distinct().size == state.entries.size) { "theme_store_invalid" }
            state.validateExpressions()
            state.launcher.validate()
            check(state.materialTextColors.size <= 30) { "theme_store_invalid" }
            state.materialTextColors.forEach { (id, colors) ->
                check(state.entries.any { it.id == id }) { "theme_store_invalid" }
                colors.validate()
            }
            state.validateInterfaceBackgroundStrength()
            state.standaloneAvatarFrames?.validate()
            state.pendingAvatarFrames?.validate()
            state.customFont?.validate()
            check(state.messageNotes.size <= THEME_BUBBLE_NOTE_MAX_ENTRIES) { "theme_store_invalid" }
            state.messageNotes.forEach { (id, note) ->
                check(isCanonicalBubbleNoteMessageId(id)) { "theme_store_invalid" }
                note.validate()
            }
            state.entries.forEach { e ->
                check(e.id.matches(Regex("[A-Za-z0-9_-]{1,80}")) && e.authorRole in setOf("ai", "human") && e.versions.size <= 20 && e.revision >= 0) { "theme_store_invalid" }
                e.draft?.validate(); e.versions.forEach { it.body.validate() }
            }
            (listOfNotNull(state.active, state.pending) + state.previous.filterNotNull()).forEach { check(state.resolve(it) != null) { "theme_version_missing" } }
            launcherCache[root.absolutePath] = state.launcher
        }
    }
    private fun save(next: ThemeState) {
        val bytes = themeJson.encodeToString(next).toByteArray()
        require(bytes.size <= 2 * 1024 * 1024) { "theme_store_full" }
        val target = file("themes.json"); check(root.isDirectory || root.mkdirs())
        val tmp = file("pending-${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { tmp.delete() }
        launcherCache[root.absolutePath] = next.launcher
        signals.getOrPut(root.absolutePath) { MutableStateFlow(0) }.value++
    }
    fun write(text: String, id: String? = null, expected: Int = 0): ThemeEntry = synchronized(lock) {
        val body = parseTheme(text); val state = snapshot()
        val old = id?.let { key -> state.entries.firstOrNull { it.id == key } ?: error("theme_not_found") }
        check(old == null && expected == 0 || old?.authorRole == "ai" && old.revision == expected) { "theme_revision_or_owner_conflict" }
        check(old != null || state.entries.size < 30) { "theme_store_full" }
        requireAssets(body)
        // Draft revision is also guarded, so two writers cannot silently replace each other.
        val entry = (old ?: ThemeEntry(UUID.randomUUID().toString())).copy(revision = expected + 1, draft = body)
        save(state.copy(entries = if(old == null) state.entries + entry else state.entries.map { if(it.id == entry.id) entry else it }))
        entry
    }
    /** Merge only the supplied fields into this theme; absent fields remain exactly as authored. */
    fun patch(text: String, id: String, expected: Int): ThemeEntry = synchronized(lock) {
        require(text.toByteArray().size <= 32 * 1024) { "theme_package_too_large" }
        val old = editable(snapshot(),id,expected)
        val base = old.draft ?: old.versions.lastOrNull()?.body ?: error("theme_draft_missing")
        val delta = themeJson.parseToJsonElement(text) as? JsonObject ?: error("theme_patch_invalid")
        fun merge(base: JsonObject, patch: JsonObject, depth: Int): JsonObject {
            require(depth <= 12) { "theme_patch_invalid" }
            val result=base.toMutableMap()
            patch.forEach { (k,v) ->
                if(v==JsonNull) result.remove(k)
                else result[k]=if(v is JsonObject) merge(result[k] as? JsonObject ?: JsonObject(emptyMap()),v,depth+1) else v
            }
            return JsonObject(result)
        }
        var merged = merge(themeJson.encodeToJsonElement(base).jsonObject,delta,0)
        // Replacing/removing an image in a draft updates its manifest too. Published
        // versions and actual files stay intact for active themes and undo.
        if ("assets" !in delta) {
            val next = themeJson.decodeFromJsonElement<ThemePackage>(merged)
            val refs = next.assetReferences().values.toSet()
            val removed = base.assetReferences().values.toSet() - refs
            val assets = (next.assets.filterNot { it in removed } + refs).distinct()
            merged = JsonObject(merged + ("assets" to JsonArray(assets.map(::JsonPrimitive))))
        }
        write(merged.toString(),id,expected)
    }
    fun publish(id: String, expected: Int): ThemeEntry = synchronized(lock) {
        val state = snapshot(); val old = editable(state, id, expected)
        val body = old.draft ?: error("theme_draft_missing"); body.validate()
        requireAssets(body)
        // A small edit must not force a new theme after twenty publications. Keep the
        // active and pending versions plus recent revisions; prune only old undo refs.
        val newVersion = ThemeVersion(old.revision + 1, body)
        val protected = (listOfNotNull(state.active,state.pending) + state.expressionRefs()).filter { it.id==id }.map { it.revision }.toSet()
        check(protected.size < 20) { "theme_expression_versions_full" }
        val keep = (listOf(newVersion) + old.versions.filter { it.revision in protected } + old.versions.reversed())
            .distinctBy { it.revision }.take(20).sortedBy { it.revision }
        val next = old.copy(revision = old.revision + 1, draft = null, versions = keep)
        save(state.copy(entries = state.entries.map { if (it.id == id) next else it },
            previous=state.previous.filter { it==null || it.id!=id || keep.any { v -> v.revision==it.revision } }))
        next
    }
    private fun editable(state: ThemeState, id: String, expected: Int): ThemeEntry {
        val entry = state.entries.firstOrNull { it.id == id } ?: error("theme_not_found")
        check(entry.authorRole == "ai" && entry.revision == expected) { "theme_revision_or_owner_conflict" }
        return entry
    }
    /** AI can request only a published immutable version. Human grants never come from JSON. */
    fun requestApply(ref: ThemeRef): Boolean = synchronized(lock) {
        val state = snapshot(); check(state.resolve(ref) != null) { "theme_version_missing" }
        if (state.allowAiApply || ref.id in state.autoApply) { applyLocked(state, ref); true }
        else { save(state.copy(pending = ref)); false }
    }
    fun confirm(ref: ThemeRef) = synchronized(lock) {
        val state = snapshot(); check(state.resolve(ref) != null) { "theme_version_missing" }; applyLocked(state, ref)
    }
    private fun applyLocked(state: ThemeState, ref: ThemeRef) {
        val body = state.resolve(ref) ?: error("theme_version_missing")
        requireAssets(body)
        save(state.copy(active = ref, pending = null, previous = if (ref == state.active) state.previous else (state.previous + state.active).takeLast(20)))
    }
    /** Narrow human grant; never writable through package JSON or the AI tool. */
    fun allowMoodEffects(allowed: Boolean) = synchronized(lock) {
        val state = snapshot(); save(state.copy(allowMoodEffects = allowed))
    }
    /** Null restores the ordinary theme. A message target can only come from the host. */
    fun setExpression(ref: ThemeRef?, messageId: String? = null, bodySample: ThemeBodySample? = null) = synchronized(lock) {
        val state = snapshot()
        check(ref == null || state.allowMoodEffects) { "theme_mood_not_allowed" }
        ref?.let { requireAssets(state.resolve(it)?.takeIf { body -> body.expression != null }
            ?: error("theme_expression_missing")) }
        if (messageId != null) {
            require(runCatching { UUID.fromString(messageId).toString() == messageId }.getOrDefault(false)) { "theme_expression_message_invalid" }
            check(ref == null || messageId in state.messageExpressions || state.messageExpressions.size < 256) { "theme_expression_history_full" }
            val next = if (ref == null) state.messageExpressions - messageId else state.messageExpressions + (messageId to ref)
            if (next != state.messageExpressions) save(state.copy(messageExpressions = next))
        } else {
            // Native manual choices may be owner-wide. Tool choices always carry the
            // host conversation and body revision so a later body event can take over.
            val anchor = if (state.bodyFollow.enabled) ThemeBodyManualAnchor(
                conversationId = bodySample?.conversationId, bodyRevision = bodySample?.revision ?: -1,
                bindingId = state.bodyBinding(bodySample)?.id, followRevision = state.bodyFollow.revision) else null
            if (state.expression != ref || state.bodyManualAnchor != anchor)
                save(state.copy(expression = ref, bodyManualAnchor = anchor))
        }
    }
    /** AI configuration cannot grant effects or clear a human's pause. */
    fun configureBodyFollow(enabled: Boolean, bindings: List<ThemeBodyBinding>, expected: Int,
                            bodySample: ThemeBodySample?): ThemeBodyFollow = synchronized(lock) {
        val state = snapshot()
        check(state.bodyFollow.revision == expected) { "theme_body_follow_revision_conflict" }
        check(expected < Int.MAX_VALUE) { "theme_body_follow_revision_limit" }
        val next = ThemeBodyFollow(expected + 1, enabled, bindings).also { it.validate() }
        bindings.forEach { binding ->
            requireAssets(state.resolve(binding.target)?.takeIf { it.expression != null }
                ?: error("theme_expression_missing"))
        }
        if (enabled) {
            val available = bodySample?.takeIf { it.available } ?: error("theme_body_follow_body_unavailable")
            require(bindings.all { it.dimensionId in available.dimensions }) { "theme_body_follow_dimension_missing" }
        }
        save(state.copy(bodyFollow = next, bodyManualAnchor = null))
        next
    }
    /** Human-only display controls. They never revoke the existing mood permission. */
    fun humanReturnToBase() = synchronized(lock) {
        val state = snapshot()
        if (state.expression != null || state.messageExpressions.isNotEmpty() || !state.bodyFollowPaused || state.bodyManualAnchor != null)
            save(state.copy(expression = null, messageExpressions = emptyMap(), bodyFollowPaused = true, bodyManualAnchor = null))
    }
    fun resumeBodyFollow() = synchronized(lock) {
        val state = snapshot()
        if (state.bodyFollowPaused || state.bodyManualAnchor != null)
            save(state.copy(bodyFollowPaused = false, bodyManualAnchor = null))
    }
    fun clearMessageExpressions() = synchronized(lock) { save(snapshot().copy(messageExpressions = emptyMap())) }
    fun saveLauncher(next: ThemeLauncherLayout, expected: Int): ThemeLauncherLayout = synchronized(lock) {
        val state = snapshot()
        check(state.launcher.revision == expected) { "theme_layout_revision_conflict" }
        next.validate()
        val saved = next.copy(revision = expected + 1)
        save(state.copy(launcher = saved)); saved
    }
    fun restoreLauncher(ids: Set<String>): ThemeLauncherLayout = synchronized(lock) {
        require(ids.isNotEmpty() && ids.all { it in themeLauncherCatalog }) { "theme_layout_invalid" }
        val state = snapshot()
        if (state.launcher.hidden.none { it in ids }) return@synchronized state.launcher
        saveLauncher(state.launcher.copy(hidden = state.launcher.hidden - ids), state.launcher.revision)
    }
    fun dismissPending() = synchronized(lock) { save(snapshot().copy(pending = null)) }
    /** Human direct equip/clear for standalone avatar frames (works with or without an active full theme). */
    fun setStandaloneAvatarFrame(target: String, frame: ThemeAvatarFrame?) = synchronized(lock) {
        require(target in setOf("assistant", "user", "both")) { "theme_avatar_frame_invalid" }
        frame?.validate()
        frame?.asset?.let { check(asset(it).isFile) { "theme_asset_missing" } }
        val state = snapshot()
        val cur = state.standaloneAvatarFrames ?: ThemeAvatarFrames()
        val next = when (target) {
            "assistant" -> cur.copy(assistant = frame)
            "user" -> cur.copy(user = frame)
            else -> ThemeAvatarFrames(assistant = frame, user = frame)
        }.takeUnless { it.isEmpty() }
        val nextPending = state.pendingAvatarFrames?.let { p ->
            when (target) {
                "assistant" -> p.copy(assistant = null)
                "user" -> p.copy(user = null)
                else -> null
            }?.takeUnless { it.isEmpty() }
        }
        save(state.copy(standaloneAvatarFrames = next, pendingAvatarFrames = nextPending))
    }
    /** AI tool proposal/apply for standalone avatar frames; respects the same allowAiApply gate. */
    fun requestAiAvatarFrame(target: String, frame: ThemeAvatarFrame?): Boolean = synchronized(lock) {
        require(target in setOf("assistant", "user", "both")) { "theme_avatar_frame_invalid" }
        frame?.validate()
        frame?.asset?.let { check(asset(it).isFile) { "theme_asset_missing" } }
        val state = snapshot()
        if (state.allowAiApply) {
            val cur = state.standaloneAvatarFrames ?: ThemeAvatarFrames()
            val next = when (target) {
                "assistant" -> cur.copy(assistant = frame)
                "user" -> cur.copy(user = frame)
                else -> ThemeAvatarFrames(assistant = frame, user = frame)
            }.takeUnless { it.isEmpty() }
            save(state.copy(standaloneAvatarFrames = next, pendingAvatarFrames = null))
            true
        } else {
            val base = state.pendingAvatarFrames ?: state.standaloneAvatarFrames ?: ThemeAvatarFrames()
            val nextPending = when (target) {
                "assistant" -> base.copy(assistant = frame)
                "user" -> base.copy(user = frame)
                else -> ThemeAvatarFrames(assistant = frame, user = frame)
            }.takeUnless { it.isEmpty() }
            save(state.copy(pendingAvatarFrames = nextPending))
            false
        }
    }
    fun confirmPendingAvatarFrames() = synchronized(lock) {
        val state = snapshot()
        val pending = state.pendingAvatarFrames ?: return@synchronized
        pending.validate()
        pending.assetList().forEach { check(asset(it).isFile) { "theme_asset_missing" } }
        save(state.copy(standaloneAvatarFrames = pending.takeUnless { it.isEmpty() }, pendingAvatarFrames = null))
    }
    fun dismissPendingAvatarFrames() = synchronized(lock) {
        save(snapshot().copy(pendingAvatarFrames = null))
    }
    /** Native human control only; never exposed as a tool action or accepted theme property. */
    fun followHumanFont(enabled: Boolean) = synchronized(lock) { save(snapshot().copy(followHumanFont = enabled)) }
    fun allowAiApply(allowed: Boolean) = synchronized(lock) {
        save(snapshot().copy(allowAiApply = allowed, autoApply = if(allowed) snapshot().autoApply else emptySet()))
    }
    fun allowAuto(id: String, allowed: Boolean) = synchronized(lock) {
        val state = snapshot(); check(state.entries.any { it.id == id }) { "theme_not_found" }
        save(state.copy(autoApply = if (allowed) state.autoApply + id else state.autoApply - id))
    }
    fun revert() = synchronized(lock) {
        val state = snapshot(); check(state.previous.isNotEmpty()) { "theme_no_previous" }
        save(state.copy(active = state.previous.last(), previous = state.previous.dropLast(1), pending = null))
    }
    fun renderFailed(ref: ThemeRef) = synchronized(lock) {
        val state = snapshot()
        if (state.active == ref || ref in state.expressionRefs()) save(state.copy(
            active = state.active?.takeUnless { it == ref }, pending = null,
            expression = state.expression?.takeUnless { it == ref },
            messageExpressions = state.messageExpressions.filterValues { it != ref },
            bodyFollow = state.bodyFollow.withoutTargets { it == ref }, bodyManualAnchor = null,
            autoApply = state.autoApply - ref.id, allowAiApply = false))
    }
    fun useOriginal() = synchronized(lock) {
        val state = snapshot(); save(state.copy(active = null, pending = null, previous = if (state.active != null) (state.previous + state.active).takeLast(20) else state.previous))
    }
    fun delete(id: String, expected: Int) = synchronized(lock) {
        val state = snapshot(); editable(state, id, expected)
        save(state.copy(entries = state.entries.filterNot { it.id == id }, materialTextColors = state.materialTextColors - id,
            interfaceBackgroundStrength = state.interfaceBackgroundStrength - id, active = state.active?.takeUnless { it.id == id },
            expression = state.expression?.takeUnless { it.id == id },
            messageExpressions = state.messageExpressions.filterValues { it.id != id },
            bodyFollow = state.bodyFollow.withoutTargets { it.id == id }, bodyManualAnchor = null,
            pending = state.pending?.takeUnless { it.id == id }, previous = state.previous.filter { it?.id != id }, autoApply = state.autoApply - id))
    }
    /** Native human controls: built-ins are separate entries, never edits of an AI's design. */
    fun prepareMaterialPreset(preset: MaterialThemePreset, fallbackWallpaper: String): ThemeRef = synchronized(lock) {
        val state = snapshot()
        val existing = state.entries.firstOrNull { it.id == preset.id }
        if (existing != null) {
            check(existing.authorRole == "human") { "theme_revision_or_owner_conflict" }
            val ref = ThemeRef(existing.id,existing.versions.last().revision)
            requireAssets(state.resolve(ref) ?: error("theme_version_missing"))
            return@synchronized ref
        }
        check(state.entries.size < 30) { "theme_store_full" }
        // First use keeps the user's current wallpaper, if any; the built-in image is a fallback.
        val wallpaper = state.resolve()?.background?.asset?.takeIf { asset(it).isFile } ?: fallbackWallpaper
        val body = materialThemePreset(preset,wallpaper); requireAssets(body)
        val entry = ThemeEntry(preset.id,revision=1,authorRole="human",versions=listOf(ThemeVersion(1,body)))
        // A first static variant keeps the current human ink choices; later visits keep its own edits.
        val inheritedInk = if(preset==MaterialThemePreset.LIQUID_STILL) state.materialTextColors[state.active?.id] else null
        save(state.copy(entries=state.entries+entry,materialTextColors=if(inheritedInk!=null)
            state.materialTextColors+(preset.id to inheritedInk) else state.materialTextColors))
        ThemeRef(entry.id,1)
    }
    fun setMaterialBackground(expected: ThemeRef, wallpaper: String): ThemeRef = synchronized(lock) {
        val state = snapshot()
        check(state.active == expected) { "theme_revision_or_owner_conflict" }
        check(MaterialThemePreset.fromId(expected.id) != null) { "theme_not_material_preset" }
        val old = state.entries.first { it.id == expected.id }
        check(old.authorRole == "human") { "theme_revision_or_owner_conflict" }
        val body = state.resolve(expected) ?: error("theme_version_missing")
        val changed = body.copy(background=ThemeBackground("image",wallpaper,dim=0f))
        val nextBody = changed.copy(assets=changed.assetReferences().values.distinct()).also { it.validate();requireAssets(it) }
        val ref = ThemeRef(old.id,old.revision+1)
        val keep = (listOf(ThemeVersion(ref.revision,nextBody)) + old.versions.filter { it.revision == expected.revision } + old.versions.reversed())
            .distinctBy { it.revision }.take(20).sortedBy { it.revision }
        val next = old.copy(revision=ref.revision,versions=keep)
        val previous = (state.previous + state.active).filter {
            it == null || it.id != old.id || keep.any { v -> v.revision == it.revision }
        }.takeLast(20)
        save(state.copy(entries=state.entries.map { if(it.id==old.id)next else it },active=ref,pending=null,previous=previous))
        ref
    }

    /** Explicit native editor only. Does not grant AI access or change published versions. */
    fun setMaterialTextColor(expected: ThemeRef, target: MaterialTextTarget, color: String?) = synchronized(lock) {
        val state = snapshot()
        check((state.active == expected || state.allowMoodEffects && state.expression == expected) &&
            state.resolve(expected) != null) { "theme_revision_or_owner_conflict" }
        val next = (state.materialTextColors[expected.id] ?: MaterialTextColors()).with(target, color)
        val preferences = if (next == MaterialTextColors()) state.materialTextColors - expected.id
            else state.materialTextColors + (expected.id to next)
        save(state.copy(materialTextColors = preferences))
    }

    /** Human display preference only; AI tools and immutable authored versions cannot set it. */
    fun setInterfaceBackgroundStrength(expected: ThemeRef, strength: Float?) = synchronized(lock) {
        val state = snapshot()
        val body = state.resolve(expected)
        check((state.active == expected || state.allowMoodEffects && state.expression == expected) &&
            body != null) { "theme_revision_or_owner_conflict" }
        strength?.let {
            validateInterfaceBackgroundStrength(it)
            check(body.interfaceTheme != null) { "theme_interface_missing" }
        }
        val preferences = if (strength == null) state.interfaceBackgroundStrength - expected.id
            else state.interfaceBackgroundStrength + (expected.id to strength)
        if (preferences != state.interfaceBackgroundStrength) save(state.copy(interfaceBackgroundStrength = preferences))
    }

    fun asset(name: String): File { require(name.matches(Regex("[a-f0-9]{64}\\.(png|jpg|webp)"))) { "theme_asset_invalid" }; return file(name) }
    fun fontAsset(name: String): File { require(name.matches(themeFontAssetRegex)) { "theme_font_invalid" }; return file(name) }
    fun fonts(): List<String> = synchronized(lock) {
        file("themes.json")
        root.listFiles().orEmpty().filter { it.isFile && it.name.matches(themeFontAssetRegex) }.map { it.name }.sorted()
    }
    fun fontInventory(): JsonArray = synchronized(lock) {
        val state = snapshot()
        JsonArray(fonts().map { name ->
            val active = state.customFont?.takeIf { it.asset == name }
            val noteCount = state.messageNotes.values.count { it.fontAsset == name }
            buildJsonObject {
                put("asset", name)
                put("format", name.substringAfterLast('.'))
                put("bytes", fontAsset(name).length())
                put("in_use", active != null || noteCount > 0)
                if (noteCount > 0) put("bubble_note_refs", noteCount)
                if (active != null) {
                    put("name", active.name)
                    put("scope", active.scope)
                }
            }
        })
    }
    fun importFont(bytes: ByteArray, extension: String): String = synchronized(lock) {
        require(extension in setOf("ttf", "otf")) { "theme_font_invalid" }
        inspectFontBytes(bytes, expectedExtension = extension)
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val name = "$hash.$extension"
        val target = fontAsset(name)
        if (!target.exists()) {
            check(root.isDirectory || root.mkdirs()) { "theme_storage_unavailable" }
            check(availableBytes(root) >= bytes.size.toLong() + 64L * 1024 * 1024) { "theme_storage_full" }
            val tmp = file("font-${UUID.randomUUID()}.tmp")
            try {
                FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } finally { tmp.delete() }
        }
        signals.getOrPut(root.absolutePath) { MutableStateFlow(0) }.value++
        name
    }
    fun setCustomFont(font: ThemeCustomFont?) = synchronized(lock) {
        val state = snapshot()
        if (font != null) {
            font.validate()
            check(fontAsset(font.asset).isFile) { "theme_font_missing" }
        }
        if (state.customFont != font) save(state.copy(customFont = font))
    }
    fun setMessageNote(messageId: String, note: ThemeBubbleNote?) = synchronized(lock) {
        require(isCanonicalBubbleNoteMessageId(messageId)) { "theme_note_message_invalid" }
        val state = snapshot()
        if (note == null) {
            if (messageId in state.messageNotes) save(state.copy(messageNotes = state.messageNotes - messageId))
            return@synchronized
        }
        note.validate()
        note.asset?.let { check(asset(it).isFile) { "theme_asset_missing" } }
        note.fontAsset?.let { check(fontAsset(it).isFile) { "theme_font_missing" } }
        val stamped = if (note.createdAtMs > 0L) note else note.copy(createdAtMs = System.currentTimeMillis())
        val next = (state.messageNotes + (messageId to stamped)).pruneToBubbleNoteLimit()
        save(state.copy(messageNotes = next))
    }
    fun removeMessageNotes(messageIds: Collection<String>): Int = synchronized(lock) {
        if (messageIds.isEmpty()) return@synchronized 0
        val state = snapshot()
        if (state.messageNotes.isEmpty()) return@synchronized 0
        val toRemove = messageIds.filter { it in state.messageNotes }.toSet()
        if (toRemove.isEmpty()) return@synchronized 0
        save(state.copy(messageNotes = state.messageNotes - toRemove))
        toRemove.size
    }
    fun deleteFont(name: String): Boolean = synchronized(lock) {
        val target = fontAsset(name)
        val state = snapshot()
        check(
            state.customFont?.asset != name &&
                state.messageNotes.values.none { it.fontAsset == name },
        ) { "theme_font_in_use" }
        if (!target.exists()) return@synchronized false
        check(target.isFile && target.delete()) { "theme_font_delete_failed" }
        signals.getOrPut(root.absolutePath) { MutableStateFlow(0) }.value++
        true
    }
    fun missingAssetFields(body: ThemePackage): List<String> = synchronized(lock) {
        body.assets.filterNot { asset(it).isFile }.flatMap { missing ->
            body.assetReferences().filterValues { it == missing }.keys.toList().ifEmpty { listOf("assets[${body.assets.indexOf(missing)}]") }
        }
    }
    private fun requireAssets(body: ThemePackage) {
        missingAssetFields(body).firstOrNull()?.let { throw ThemeAssetException(it) }
    }
    fun assets(): List<String> = synchronized(lock) { file("themes.json"); root.listFiles().orEmpty().filter { it.isFile && it.name.matches(Regex("[a-f0-9]{64}\\.(png|jpg|webp)")) }.map { it.name }.sorted() }
    fun assetInventory(): JsonArray = synchronized(lock) {
        val state = snapshot()
        JsonArray(assets().map { name -> buildJsonObject {
            put("asset", name); put("bytes", asset(name).length())
            val references = state.entries.flatMap { entry ->
                buildList {
                    if (entry.draft?.assets?.contains(name) == true) add("${entry.id}:draft")
                    entry.versions.filter { name in it.body.assets }.forEach { add("${entry.id}:${it.revision}") }
                }
            } + buildList {
                if (name in state.standaloneAvatarFrames?.assetList().orEmpty()) add("standaloneAvatarFrames")
                if (name in state.pendingAvatarFrames?.assetList().orEmpty()) add("pendingAvatarFrames")
                state.messageNotes.filterValues { it.asset == name }.keys.sorted().forEach { add("messageNote:$it") }
            }
            put("in_use", references.isNotEmpty())
            put("references", JsonArray(references.map(::JsonPrimitive)))
        } })
    }
    /** Explicit AI cleanup only. Retained history and unpublished drafts protect their images too. */
    fun deleteAsset(name: String): Boolean = synchronized(lock) {
        val target = asset(name)
        val state = snapshot()
        check(
            state.entries.none { name in it.draft?.assets.orEmpty() || it.versions.any { v -> name in v.body.assets } } &&
                name !in state.standaloneAvatarFrames?.assetList().orEmpty() &&
                name !in state.pendingAvatarFrames?.assetList().orEmpty() &&
                state.messageNotes.values.none { it.asset == name },
        ) {
            "theme_asset_in_use"
        }
        if (!target.exists()) return@synchronized false
        check(target.isFile && target.delete()) { "theme_asset_delete_failed" }
        signals.getOrPut(root.absolutePath) { MutableStateFlow(0) }.value++
        true
    }
    /** Host-validated raster only, with a content-addressed name. No tool accepts paths or URLs. */
    fun importAsset(bytes: ByteArray, extension: String): String = synchronized(lock) {
        require(bytes.isNotEmpty() && bytes.size <= 10 * 1024 * 1024 && extension in setOf("png", "jpg", "webp")) { "theme_asset_invalid" }
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val name = "$hash.$extension"; val target = asset(name)
        if (!target.exists()) {
            check(root.isDirectory || root.mkdirs()) { "theme_storage_unavailable" }
            // Retained versions and imported drafts share this directory. A lifetime image-count
            // limit eventually prevents both the human picker and AI from changing any wallpaper.
            // Keep those files intact; reserve disk space instead of evicting someone else's assets.
            check(availableBytes(root) >= bytes.size.toLong() + 64L * 1024 * 1024) { "theme_storage_full" }
            val tmp = file("asset-${UUID.randomUUID()}.tmp")
            try { FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }; Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE) }
            finally { tmp.delete() }
        }
        signals.getOrPut(root.absolutePath) { MutableStateFlow(0) }.value++
        name
    }
    companion object { private val launcherCache = ConcurrentHashMap<String, ThemeLauncherLayout>(); private val locks = ConcurrentHashMap<String, Any>(); private val signals = ConcurrentHashMap<String, MutableStateFlow<Long>>() }
}
