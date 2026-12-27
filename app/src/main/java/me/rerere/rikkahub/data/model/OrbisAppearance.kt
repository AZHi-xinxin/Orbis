package me.rerere.rikkahub.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

internal const val DEFAULT_VOICE_TRANSCRIPT_FONT_SIZE_RATIO = 1.0f
internal const val MIN_VOICE_TRANSCRIPT_FONT_SIZE_RATIO = 0.70f
internal const val MAX_VOICE_TRANSCRIPT_FONT_SIZE_RATIO = 1.40f

internal const val DEFAULT_CHAT_AVATAR_SIZE_DP = 27
internal const val MIN_CHAT_AVATAR_SIZE_DP = 24
internal const val MAX_CHAT_AVATAR_SIZE_DP = 48

internal fun normalizeVoiceTranscriptFontSizeRatio(ratio: Float): Float =
    if (ratio.isFinite()) ratio.coerceIn(MIN_VOICE_TRANSCRIPT_FONT_SIZE_RATIO, MAX_VOICE_TRANSCRIPT_FONT_SIZE_RATIO)
    else DEFAULT_VOICE_TRANSCRIPT_FONT_SIZE_RATIO

internal fun normalizeChatAvatarSizeDp(sizeDp: Int): Int =
    sizeDp.coerceIn(MIN_CHAT_AVATAR_SIZE_DP, MAX_CHAT_AVATAR_SIZE_DP)

/** Outer touch/layout box for a chat side avatar; preserves >=32dp pat target and extra room for frames. */
internal fun computeOrbisSideAvatarOuterSizeDp(avatarSizeDp: Int, hasFrame: Boolean): Int {
    val clean = normalizeChatAvatarSizeDp(avatarSizeDp)
    val padding = if (hasFrame) 7 else 5
    return maxOf(32, clean + padding)
}

/** Horizontal gutter reserved beside a side-avatar message row (outer box + 9dp row gap). */
internal fun computeOrbisSideAvatarGutterDp(avatarSizeDp: Int, hasFrame: Boolean): Int =
    computeOrbisSideAvatarOuterSizeDp(avatarSizeDp, hasFrame) + 9

/** Local presentation preferences; never a model prompt or an assistant identity. */
@Serializable
data class OrbisAppearance(
    val bubbleStyle: OrbisBubbleStyle = OrbisBubbleStyle.SILK,
    val bubbleOpacity: Float = .92f,
    /** Only the chat composer's backdrop; text and controls retain their own contrast. */
    val composerOpacity: Float = 1f,
    /** Floating chat header backdrops only; labels, icons, rings and borders remain visible. */
    val headerOpacity: Float = .75f,
    /** False inherits the current assistant's existing image without changing it. */
    val backgroundEnabled: Boolean = false,
    val backgroundStyle: OrbisBackgroundStyle = OrbisBackgroundStyle.PAPER,
    val backgroundImage: String? = null,
    val floatingStars: Boolean = true,
    val reduceMotion: Boolean = false,
    /** Opaque ARGB for chat prose only; null preserves theme-driven text colors. */
    val chatTextColor: Int? = null,
    /** Optional opaque ARGB for reasoning text only; null follows prose text color. */
    val reasoningTextColor: Int? = null,
    /** Opacity/depth multiplier for reasoning text (0.35..1.0); defaults softer than prose. */
    val reasoningTextAlpha: Float = 0.72f,
    /** Global external-event detail backdrop only; never fades text or the collapsed control. */
    val eventOpacity: Float = .22f,
    /** Paragraph bubbles and optional action styling; never rewritten into chat text. */
    val chatFlow: OrbisChatFlowSettings = OrbisChatFlowSettings(),
    /** Null preserves the pre-split value above, including an existing customized value. */
    val userBubbleOpacity: Float? = null,
    val assistantBubbleOpacity: Float? = null,
    /** Visual style for thinking/tool compact strip & expanded card. */
    val processCardStyle: OrbisProcessCardStyle = OrbisProcessCardStyle.MATCH_BUBBLE,
    /** Optional manual backdrop opacity (0.0..1.0) for thinking/tool strip & card; null = smart adaptive. */
    val processCardOpacity: Float? = null,
    /** Optional opaque ARGB for voice-note transcript text; null uses contrast-adaptive theme color. */
    val voiceTranscriptTextColor: Int? = null,
    /** Optional light backing card opacity (0.0..1.0) behind voice-note transcript; 0f = bare text. */
    val voiceTranscriptCardOpacity: Float = 0f,
    /** Independent font-size scale ratio (0.70..1.40) for voice-note transcripts; 1.0 = match body. */
    val voiceTranscriptFontSizeRatio: Float = DEFAULT_VOICE_TRANSCRIPT_FONT_SIZE_RATIO,
    /** Chat side avatar inner diameter/width in dp (24..48); defaults to 27dp. */
    val chatAvatarSizeDp: Int = DEFAULT_CHAT_AVATAR_SIZE_DP,
) {
    fun bubbleOpacityForRole(user: Boolean): Float {
        val legacy = bubbleOpacity.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: .92f
        return (if (user) userBubbleOpacity else assistantBubbleOpacity)
            ?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: legacy
    }

    fun normalized(): OrbisAppearance = copy(
        bubbleOpacity = if (bubbleOpacity.isFinite()) bubbleOpacity.coerceIn(0f, 1f) else .92f,
        userBubbleOpacity = userBubbleOpacity?.takeIf { it.isFinite() }?.coerceIn(0f, 1f),
        assistantBubbleOpacity = assistantBubbleOpacity?.takeIf { it.isFinite() }?.coerceIn(0f, 1f),
        composerOpacity = if (composerOpacity.isFinite()) composerOpacity.coerceIn(.15f, 1f) else 1f,
        headerOpacity = if (headerOpacity.isFinite()) headerOpacity.coerceIn(0f, 1f) else .75f,
        chatTextColor = chatTextColor?.or(0xFF000000.toInt()),
        reasoningTextColor = reasoningTextColor?.or(0xFF000000.toInt()),
        reasoningTextAlpha = if (reasoningTextAlpha.isFinite()) reasoningTextAlpha.coerceIn(0.35f, 1f) else 0.72f,
        eventOpacity = if (eventOpacity.isFinite()) eventOpacity.coerceIn(0f, 1f) else .22f,
        processCardOpacity = processCardOpacity?.takeIf { it.isFinite() }?.coerceIn(0f, 1f),
        voiceTranscriptTextColor = voiceTranscriptTextColor?.or(0xFF000000.toInt()),
        voiceTranscriptCardOpacity = if (voiceTranscriptCardOpacity.isFinite()) voiceTranscriptCardOpacity.coerceIn(0f, 1f) else 0f,
        voiceTranscriptFontSizeRatio = normalizeVoiceTranscriptFontSizeRatio(voiceTranscriptFontSizeRatio),
        chatAvatarSizeDp = normalizeChatAvatarSizeDp(chatAvatarSizeDp),
    )
}

@Serializable
enum class OrbisProcessCardStyle {
    @SerialName("match_bubble") MATCH_BUBBLE,
    @SerialName("frosted") FROSTED,
    @SerialName("minimal") MINIMAL,
    @SerialName("borderless") BORDERLESS,
}

@Serializable
enum class OrbisBubbleStyle {
    @SerialName("silk") SILK,
    @SerialName("glass") GLASS,
    @SerialName("stars") STARS,
    @SerialName("book") BOOK,
}

@Serializable
enum class OrbisBackgroundStyle {
    @SerialName("paper") PAPER,
    @SerialName("blush") BLUSH,
    @SerialName("stars") STARS,
}

/** Conservative animation gate; when false, the backdrop may still draw static stars. */
fun shouldAnimateOrbisStars(
    appearance: OrbisAppearance,
    isVisible: Boolean,
    isResumed: Boolean,
    isPowerSaveMode: Boolean,
    systemAnimationsEnabled: Boolean,
): Boolean = appearance.floatingStars && !appearance.reduceMotion && isVisible &&
    isResumed && !isPowerSaveMode && systemAnimationsEnabled

internal const val ORBIS_IMAGE_MAX_BYTES: Long = 30L * 1024 * 1024

/** Bounded streaming copy; caller owns streams and removes an incomplete destination on failure. */
internal fun copyOrbisImage(input: InputStream, output: OutputStream, maxBytes: Long = ORBIS_IMAGE_MAX_BYTES): Long {
    require(maxBytes > 0) { "invalid_image_limit" }
    val buffer = ByteArray(8192)
    var count = 0L
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        if (read == 0) continue
        if (count > maxBytes - read) throw IOException("image_too_large")
        output.write(buffer, 0, read)
        count += read
    }
    if (count == 0L) throw IOException("image_empty")
    return count
}
