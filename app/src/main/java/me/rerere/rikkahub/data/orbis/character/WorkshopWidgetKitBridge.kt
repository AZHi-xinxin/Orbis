package me.rerere.rikkahub.data.orbis.character

import java.util.UUID

data class WorkshopWidgetAssetMapping(
    val kind: CharacterAssetKind,
    val tag: String,
    val emotion: String,
)

private val KNOWN_WIDGET_KIT_MAPPINGS = mapOf(
    "pose-neutral" to WorkshopWidgetAssetMapping(CharacterAssetKind.POSE, "pose-neutral", "calm"),
    "pose-wave" to WorkshopWidgetAssetMapping(CharacterAssetKind.POSE, "pose-wave", "smile"),
    "pose-invite" to WorkshopWidgetAssetMapping(CharacterAssetKind.POSE, "pose-invite", "smile"),
    "pose-arms" to WorkshopWidgetAssetMapping(CharacterAssetKind.POSE, "pose-arms", "calm"),
    "pose-cup" to WorkshopWidgetAssetMapping(CharacterAssetKind.POSE, "pose-cup", "calm"),
    "pose-think" to WorkshopWidgetAssetMapping(CharacterAssetKind.POSE, "pose-think", "think"),
    "pose-heart" to WorkshopWidgetAssetMapping(CharacterAssetKind.POSE, "pose-heart", "shy"),
    "expression-calm" to WorkshopWidgetAssetMapping(CharacterAssetKind.EXPRESSION, "expression-calm", "calm"),
    "expression-smile" to WorkshopWidgetAssetMapping(CharacterAssetKind.EXPRESSION, "expression-smile", "smile"),
    "expression-cry" to WorkshopWidgetAssetMapping(CharacterAssetKind.EXPRESSION, "expression-cry", "cry"),
    "expression-think" to WorkshopWidgetAssetMapping(CharacterAssetKind.EXPRESSION, "expression-think", "think"),
    "expression-angry" to WorkshopWidgetAssetMapping(CharacterAssetKind.EXPRESSION, "expression-angry", "angry"),
    "expression-shy" to WorkshopWidgetAssetMapping(CharacterAssetKind.EXPRESSION, "expression-shy", "shy"),
    "expression-sleepy" to WorkshopWidgetAssetMapping(CharacterAssetKind.EXPRESSION, "expression-sleepy", "sleepy"),
)

private val ASSET_TAG_REGEX = Regex("[a-z][a-z0-9_-]{0,47}")

private fun sanitizeWorkshopTag(raw: String, fallback: String): String {
    val normalized = raw.trim().lowercase().replace(Regex("[^a-z0-9_-]+"), "-").trim('-', '_')
    return if (ASSET_TAG_REGEX.matches(normalized)) normalized else fallback
}

/**
 * Classifies an AI Image Workshop asset label into a valid character widget asset kind/tag/emotion.
 * Exact [me.rerere.rikkahub.data.orbis.workshop.WIDGET_KIT_VARIANTS] labels map directly to poses
 * and expressions; arbitrary/single-image labels fall back cleanly to a calm pose.
 */
fun classifyWorkshopWidgetAsset(label: String): WorkshopWidgetAssetMapping {
    val key = label.trim().lowercase()
    KNOWN_WIDGET_KIT_MAPPINGS[key]?.let { return it }
    if (key.startsWith("expression-")) {
        val rawEmotion = key.removePrefix("expression-")
        val emotion = if (rawEmotion in characterEmotions) rawEmotion else "calm"
        return WorkshopWidgetAssetMapping(
            kind = CharacterAssetKind.EXPRESSION,
            tag = sanitizeWorkshopTag(key, "expression-$emotion"),
            emotion = emotion,
        )
    }
    if (key.startsWith("pose-")) {
        return WorkshopWidgetAssetMapping(
            kind = CharacterAssetKind.POSE,
            tag = sanitizeWorkshopTag(key, "pose-custom"),
            emotion = "calm",
        )
    }
    return WorkshopWidgetAssetMapping(
        kind = CharacterAssetKind.POSE,
        tag = sanitizeWorkshopTag(key, "workshop-pose"),
        emotion = "calm",
    )
}

data class WorkshopDecodedWidgetImage(
    val label: String,
    val png: ByteArray,
    val sha256: String,
    val width: Int,
    val height: Int,
    val kindOverride: CharacterAssetKind? = null,
    val emotionOverride: String? = null,
)

data class WorkshopWidgetInstallPlan(
    val draft: CharacterDraft?,
    val addedCount: Int,
    val skippedDuplicateCount: Int,
    val addedPosesCount: Int,
    val addedExpressionsCount: Int,
)

/**
 * Pure merge planner for installing decoded AI Workshop images directly into an assistant's
 * [CharacterProfile]:
 * - Deduplicates by `(kind, sha256)` so repeated imports or partial-then-full widget kits stay idempotent.
 * - Enforces the 64-asset cap (`character_assets_full`) and 128 MiB export-safe total size cap (`character_too_large`).
 * - Preserves existing portrait, assets, greeting, today note, switches, and appearance preferences.
 */
fun planWorkshopWidgetInstall(
    current: CharacterProfile,
    existingPortraitBytes: ByteArray?,
    existingAssetByteSizes: Map<String, Long>,
    incoming: List<WorkshopDecodedWidgetImage>,
    idGenerator: () -> String = { "workshop_" + UUID.randomUUID().toString().replace("-", "").take(12) },
): WorkshopWidgetInstallPlan {
    require(incoming.isNotEmpty()) { "character_image" }
    val existingKeys = current.presentation.assets.map { it.kind to it.sha256 }.toMutableSet()
    val usedIds = current.presentation.assets.map { it.id }.toMutableSet()
    val newlyAdded = mutableListOf<CharacterAsset>()
    val newAssetBytes = linkedMapOf<String, ByteArray>()
    var skippedDuplicates = 0

    for (item in incoming) {
        require(item.png.size in 8..CharacterRules.IMAGE_BYTES && characterSha(item.png) == item.sha256) { "character_image" }
        require(item.width in 1..CharacterRules.MAX_EDGE && item.height in 1..CharacterRules.MAX_EDGE) { "character_image" }
        val base = classifyWorkshopWidgetAsset(item.label)
        val kind = item.kindOverride ?: base.kind
        val emotion = item.emotionOverride?.takeIf { it in characterEmotions } ?: base.emotion
        val tag = when {
            item.kindOverride == null -> base.tag
            kind == CharacterAssetKind.EXPRESSION -> sanitizeWorkshopTag(item.label, "expression-$emotion")
            else -> sanitizeWorkshopTag(item.label, "pose-custom")
        }
        val dedupKey = kind to item.sha256
        if (!existingKeys.add(dedupKey)) {
            skippedDuplicates += 1
            continue
        }
        var nextId = idGenerator()
        while (nextId in usedIds) {
            nextId = "workshop_" + UUID.randomUUID().toString().replace("-", "").take(12)
        }
        usedIds += nextId
        newlyAdded += CharacterAsset(
            id = nextId,
            kind = kind,
            tag = tag,
            sha256 = item.sha256,
            width = item.width,
            height = item.height,
            emotion = emotion,
        )
        newAssetBytes.putIfAbsent(item.sha256, item.png)
    }

    if (newlyAdded.isEmpty()) {
        return WorkshopWidgetInstallPlan(
            draft = null,
            addedCount = 0,
            skippedDuplicateCount = skippedDuplicates,
            addedPosesCount = 0,
            addedExpressionsCount = 0,
        )
    }

    require(current.presentation.assets.size + newlyAdded.size <= 64) { "character_assets_full" }

    val first = incoming.first()
    val targetPack: CharacterPack
    val targetPortraitBytes: ByteArray
    if (current.pack != null) {
        targetPack = current.pack
        targetPortraitBytes = requireNotNull(existingPortraitBytes) { "character_image" }
    } else {
        targetPack = CharacterPack(
            sha256 = first.sha256,
            width = first.width,
            height = first.height,
        )
        targetPortraitBytes = first.png
    }

    // Check total archive footprint (existing distinct assets + new distinct assets + portrait) so
    // the resulting character profile always remains exportable via CharacterArchive.write.
    val combinedSizes = LinkedHashMap<String, Long>(existingAssetByteSizes)
    newAssetBytes.forEach { (sha, bytes) -> combinedSizes[sha] = bytes.size.toLong() }
    val totalExportBytes = combinedSizes.values.sum() + targetPortraitBytes.size.toLong()
    require(totalExportBytes <= CharacterArchive.TOTAL_BYTES) { "character_too_large" }

    val preferredPoseId = newlyAdded.firstOrNull { it.kind == CharacterAssetKind.POSE && it.tag == "pose-neutral" }?.id
        ?: newlyAdded.firstOrNull { it.kind == CharacterAssetKind.POSE }?.id
        ?: newlyAdded.first().id
    val nextWidgetAssetId = current.presentation.widgetAssetId ?: preferredPoseId

    val nextPresentation = current.presentation.copy(
        assets = current.presentation.assets + newlyAdded,
        widgetAssetId = nextWidgetAssetId,
    )
    CharacterRules.validate(
        current.copy(
            pack = targetPack,
            presentation = nextPresentation,
        ),
    )

    val draft = CharacterDraft(
        pack = targetPack,
        interactions = current.interactions,
        png = targetPortraitBytes,
        presentation = nextPresentation,
        assets = newAssetBytes,
    )
    return WorkshopWidgetInstallPlan(
        draft = draft,
        addedCount = newlyAdded.size,
        skippedDuplicateCount = skippedDuplicates,
        addedPosesCount = newlyAdded.count { it.kind == CharacterAssetKind.POSE },
        addedExpressionsCount = newlyAdded.count { it.kind == CharacterAssetKind.EXPRESSION },
    )
}
