package me.rerere.rikkahub.data.orbis.external

import java.security.MessageDigest
import kotlin.uuid.Uuid

class ExternalAssistantAppendException(val code: String) : IllegalStateException(code)

data class ExternalAssistantAppendResult(
    val requestId: String,
    val messageId: String,
    val conversationId: String,
    val assistantId: String,
    val createdAt: String,
    val duplicate: Boolean,
    val messagePresent: Boolean,
    val messageSelected: Boolean,
)

/** Identity belongs to the authenticated host, never to JSON supplied by the caller. */
data class ExternalAssistantAppendRequest(
    val callerIdentity: String,
    val conversationId: Uuid,
    val source: String,
    val requestId: String,
    val text: String,
) {
    init {
        if (text.isBlank()) throw ExternalAssistantAppendException("external_assistant_text_required")
        if (callerIdentity.isBlank() || source.isBlank() || requestId.isBlank())
            throw ExternalAssistantAppendException("external_assistant_identity_required")
    }

    // Hash exact Kotlin string code units; charset replacement must not make two distinct
    // decoded JSON strings (including unmatched surrogates) share an idempotency identity.
    val textSha256: String = MessageDigest.getInstance("SHA-256").let { digest ->
        text.forEach { char ->
            digest.update((char.code ushr 8).toByte())
            digest.update(char.code.toByte())
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }
}
