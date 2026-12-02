package me.rerere.ai.ui

import kotlinx.serialization.Serializable

/** Local provenance for text already produced elsewhere. Created by the authenticated host
 * append path, not inferred from prose. It carries no model or tool execution claims and is
 * deliberately outside content-part metadata so provider serializers send only the text. */
@Serializable
data class ExternalAssistantMetadata(
    val source: String,
    val requestId: String,
    val receivedAt: Long,
)
