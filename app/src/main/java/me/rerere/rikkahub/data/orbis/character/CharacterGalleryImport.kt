package me.rerere.rikkahub.data.orbis.character

import kotlinx.serialization.encodeToString

private val galleryKinds = setOf(CharacterAssetKind.POSE, CharacterAssetKind.EXPRESSION)

internal fun CharacterDraft.isWidgetGallery(): Boolean {
    val entries = presentation?.assets ?: return false
    return entries.any { it.kind == CharacterAssetKind.POSE } && entries.all { it.kind in galleryKinds }
}

/** An art swap keeps the receiver's portrait, hit regions, room, card, speech and preferences. */
internal fun CharacterStore.installWidgetGallery(draft: CharacterDraft, expectedRevision: Long): CharacterProfile = withOwnerLock {
    require(draft.isWidgetGallery()) { "character_archive" }
    val current = read()
    require(current.revision == expectedRevision) { "character_conflict" }
    val incoming = requireNotNull(draft.presentation)
    require(draft.assets.keys == incoming.assets.map { it.sha256 }.toSet()) { "character_assets" }
    val kept = current.presentation.assets.filterNot { it.kind in galleryKinds }
    require(incoming.assets.size + kept.size <= 64) { "character_assets_full" }
    val ids = kept.mapTo(mutableSetOf()) { it.id }
    val reserved = incoming.assets.mapTo(mutableSetOf()) { it.id }
    var serial = 0
    val gallery = incoming.assets.map { asset ->
        if (asset.id !in ids) asset else {
            var id: String
            do { id = "sprite_" + serial++ } while (id in ids || id in reserved)
            asset.copy(id = id)
        }
    }
    val remap = incoming.assets.mapIndexed { i, asset -> asset.id to gallery[i].id }.toMap()
    val next = current.presentation.copy(
        assets = gallery + kept,
        widgetAssetId = incoming.preferredWidgetPose()?.id?.let(remap::get),
        widgetExpressionId = incoming.widgetExpressionId?.let(remap::get),
    )
    val pack = current.pack ?: draft.pack
    val png = current.pack?.let(::imageBytes) ?: draft.png
    val lines = current.interactions
    CharacterRules.validate(current.copy(pack = pack, presentation = next))
    // Count retained artwork too, without keeping a second room/background bundle in memory.
    val keptBytes = kept.distinctBy { it.sha256 }.filterNot { it.sha256 in draft.assets }
        .sumOf { assetBytes(it).size.toLong() }
    val metaBytes = listOf(
        CharacterStore.json.encodeToString(pack),
        CharacterStore.json.encodeToString(lines),
        CharacterStore.json.encodeToString(sanitizePresentationForExport(next, includeLines = true)),
    ).sumOf { it.toByteArray().size.toLong() }
    require(keptBytes + draft.assets.values.sumOf { it.size.toLong() } + png.size + metaBytes <= CharacterArchive.TOTAL_BYTES) {
        "character_too_large"
    }
    install(CharacterDraft(pack, lines, png, next, draft.assets), expectedRevision)
}
