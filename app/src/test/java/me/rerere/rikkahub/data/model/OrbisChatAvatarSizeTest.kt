package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.Json
import me.rerere.rikkahub.ui.components.message.computeOrbisAvatarFrameBoxSizeDp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbisChatAvatarSizeTest {

    @Test
    fun normalizeClampsWithinBubbleSafeBoundsAndLegacyJsonDefaultsTo27Dp() {
        assertEquals(MIN_CHAT_AVATAR_SIZE_DP, normalizeChatAvatarSizeDp(10))
        assertEquals(MIN_CHAT_AVATAR_SIZE_DP, normalizeChatAvatarSizeDp(24))
        assertEquals(27, normalizeChatAvatarSizeDp(27))
        assertEquals(40, normalizeChatAvatarSizeDp(40))
        assertEquals(MAX_CHAT_AVATAR_SIZE_DP, normalizeChatAvatarSizeDp(48))
        assertEquals(MAX_CHAT_AVATAR_SIZE_DP, normalizeChatAvatarSizeDp(120))

        val decoded = Json { ignoreUnknownKeys = true }.decodeFromString(
            OrbisAppearance.serializer(),
            """{"bubbleOpacity":0.9}""",
        )
        assertEquals(DEFAULT_CHAT_AVATAR_SIZE_DP, decoded.chatAvatarSizeDp)
        assertEquals(MAX_CHAT_AVATAR_SIZE_DP, decoded.copy(chatAvatarSizeDp = 999).normalized().chatAvatarSizeDp)
    }

    @Test
    fun outerBoxAndGutterKeepTouchTargetAndNeverCrowdNarrow360DpBubbles() {
        // Default 27dp matches legacy 32dp (no frame) / 34dp (with frame)
        assertEquals(32, computeOrbisSideAvatarOuterSizeDp(27, hasFrame = false))
        assertEquals(34, computeOrbisSideAvatarOuterSizeDp(27, hasFrame = true))
        assertEquals(41, computeOrbisSideAvatarGutterDp(27, hasFrame = false))

        // Minimum 24dp still preserves comfortable >=32dp pat touch target
        assertTrue(computeOrbisSideAvatarOuterSizeDp(MIN_CHAT_AVATAR_SIZE_DP, hasFrame = false) >= 32)
        assertTrue(computeOrbisSideAvatarOuterSizeDp(MIN_CHAT_AVATAR_SIZE_DP, hasFrame = true) >= 32)

        // Maximum 48dp with frame leaves > 270dp (~80%+) bubble width on a 360dp narrow screen (336dp usable row)
        val maxGutter = computeOrbisSideAvatarGutterDp(MAX_CHAT_AVATAR_SIZE_DP, hasFrame = true)
        assertTrue("Max gutter=$maxGutter should preserve >=270dp bubble width", 336 - maxGutter >= 270)

        // Avatar frame scales proportionally so enlarged avatars make frames visibly clearer
        val frameAtDefault = computeOrbisAvatarFrameBoxSizeDp(27f, 1.35f)
        val frameAt44 = computeOrbisAvatarFrameBoxSizeDp(44f, 1.35f)
        assertTrue(frameAt44 > frameAtDefault * 1.5f)
    }
}
