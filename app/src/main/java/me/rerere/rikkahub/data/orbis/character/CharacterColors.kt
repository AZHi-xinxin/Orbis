package me.rerere.rikkahub.data.orbis.character

import kotlinx.serialization.Serializable

@Serializable data class CharacterColors(val hair: String = "deepseek", val eyes: String = "deepseek")

/** User-requested palette names, not provider detection or affiliation. */
data class CharacterPalette(val id: String, val label: String, val rgb: Int, val endRgb: Int = rgb)

val characterPalettes = listOf(
    CharacterPalette("deepseek", "DeepSeek · 蓝", 0x6D92D0),
    CharacterPalette("gpt", "GPT / Codex · 白", 0xF1F3F7),
    CharacterPalette("claude", "Claude · 橙", 0xD98C55),
    CharacterPalette("gemini", "Gemini · 蓝粉", 0x6B9DE8, 0xE8A2CE),
    CharacterPalette("grok", "Grok · 黑", 0x17191D),
    CharacterPalette("doubao", "豆包 · 紫", 0xA085D9),
    CharacterPalette("kimi", "Kimi · 灰", 0x81868D),
    CharacterPalette("minimax", "MiniMax · 水红", 0xED8095),
    CharacterPalette("glm", "GLM · 银", 0xC3CBD4),
    CharacterPalette("mimo", "MiMo · 金", 0xE1B75F),
)

fun validateCharacterColors(colors: CharacterColors) {
    require(listOf(colors.hair, colors.eyes).all { id -> characterPalettes.any { it.id == id } }) { "character_colors" }
}

fun characterEyePalette(colors: CharacterColors, emotion: String): CharacterPalette =
    if (emotion in setOf("angry", "excited")) CharacterPalette("emotion-red", "情绪深红", 0x921C35)
    else characterPalettes.first { it.id == colors.eyes }

/** Normalized registration for the built-in, front-facing blue sprite, not arbitrary imported art. */
internal fun characterColorRegion(x: Float, y: Float): Int {
    if (!x.isFinite() || !y.isFinite() || x !in 0f..1f || y !in 0f..1f) return 0
    fun ellipse(cx: Float, cy: Float, rx: Float, ry: Float): Boolean =
        ((x - cx) / rx).let { a -> ((y - cy) / ry).let { b -> a * a + b * b <= 1f } }
    if (ellipse(.411f, .374f, .047f, .023f) || ellipse(.628f, .362f, .049f, .023f)) return 2
    if (y < .49f) return 1 // Only blue chroma is colored; skin, pupils, white highlights stay unchanged.
    if (y < .625f && (x in .33f.. .45f || x in .60f.. .70f)) return 1
    return 0 // Uniform, whale badge, neck light, metallic hands and card are never tinted.
}

internal data class CharacterEyeEllipse(val cx: Float, val cy: Float, val rx: Float, val ry: Float) {
    fun contains(x: Float, y: Float): Boolean {
        val dx = (x - cx) / rx
        val dy = (y - cy) / ry
        return dx * dx + dy * dy <= 1f
    }
}

internal data class CharacterHairRect(val x0: Float, val y0: Float, val x1: Float, val y1: Float) {
    fun contains(x: Float, y: Float): Boolean = x in x0..x1 && y in y0..y1
}

internal data class CharacterTagColorRegion(
    val eyes: List<CharacterEyeEllipse>,
    val hair: List<CharacterHairRect>,
)

/** Calibrated per-pose normalized hair & eye regions for `orbis-axu-v1` (16 full-body pet poses). */
internal val axuColorRegions: Map<String, CharacterTagColorRegion> = mapOf(
    "pose-stand" to CharacterTagColorRegion(
        eyes = listOf(
            CharacterEyeEllipse(0.4375f, 0.3984375f, 0.0390625f, 0.03125f),
            CharacterEyeEllipse(0.58984375f, 0.390625f, 0.0390625f, 0.03125f),
        ),
        hair = listOf(
            CharacterHairRect(0f, 0f, 1f, 0.515625f),
            CharacterHairRect(0.3671875f, 0.5078125f, 0.4765625f, 0.546875f),
            CharacterHairRect(0.5546875f, 0.5078125f, 0.64453125f, 0.546875f),
        ),
    ),
    "pose-pet-wave" to CharacterTagColorRegion(
        eyes = listOf(
            CharacterEyeEllipse(0.43359375f, 0.3984375f, 0.0390625f, 0.03125f),
            CharacterEyeEllipse(0.5859375f, 0.390625f, 0.0390625f, 0.03125f),
        ),
        hair = listOf(
            CharacterHairRect(0f, 0f, 1f, 0.51171875f),
            CharacterHairRect(0.37109375f, 0.5078125f, 0.47265625f, 0.5390625f),
            CharacterHairRect(0.55078125f, 0.5078125f, 0.640625f, 0.54296875f),
        ),
    ),
    "pose-lift-a" to CharacterTagColorRegion(
        eyes = listOf(
            CharacterEyeEllipse(0.42578125f, 0.4375f, 0.0390625f, 0.03125f),
            CharacterEyeEllipse(0.57421875f, 0.39453125f, 0.0390625f, 0.03125f),
        ),
        hair = listOf(
            CharacterHairRect(0f, 0f, 0.7578125f, 0.46875f),
            CharacterHairRect(0f, 0.46484375f, 0.5390625f, 0.515625f),
            CharacterHairRect(0.5703125f, 0.45703125f, 0.671875f, 0.49609375f),
        ),
    ),
    "pose-rest" to CharacterTagColorRegion(
        eyes = listOf(
            CharacterEyeEllipse(0.41015625f, 0.66015625f, 0.05859375f, 0.04296875f),
            CharacterEyeEllipse(0.65625f, 0.62109375f, 0.05859375f, 0.04296875f),
        ),
        hair = listOf(
            CharacterHairRect(0f, 0f, 1f, 0.72265625f),
            CharacterHairRect(0.12890625f, 0.7109375f, 0.3828125f, 0.7578125f),
            CharacterHairRect(0.703125f, 0.70703125f, 0.80078125f, 0.75390625f),
        ),
    ),
    "pose-side" to CharacterTagColorRegion(
        eyes = listOf(
            CharacterEyeEllipse(0.109375f, 0.51953125f, 0.05078125f, 0.04296875f),
            CharacterEyeEllipse(0.3046875f, 0.609375f, 0.05078125f, 0.04296875f),
        ),
        hair = listOf(
            CharacterHairRect(0f, 0f, 1f, 0.6640625f),
            CharacterHairRect(0.33984375f, 0.65234375f, 0.5078125f, 0.74609375f),
        ),
    ),
    "pose-top" to CharacterTagColorRegion(
        eyes = listOf(
            CharacterEyeEllipse(0.40234375f, 0.3046875f, 0.03125f, 0.02734375f),
            CharacterEyeEllipse(0.52734375f, 0.34765625f, 0.03125f, 0.02734375f),
        ),
        hair = listOf(
            CharacterHairRect(0.3359375f, 0f, 0.70703125f, 0.31640625f),
            CharacterHairRect(0.546875f, 0.28515625f, 0.6328125f, 0.41796875f),
        ),
    ),
    "pose-top-wave" to CharacterTagColorRegion(
        eyes = listOf(
            CharacterEyeEllipse(0.40625f, 0.3046875f, 0.03125f, 0.02734375f),
            CharacterEyeEllipse(0.52734375f, 0.35546875f, 0.03125f, 0.02734375f),
        ),
        hair = listOf(
            CharacterHairRect(0.328125f, 0f, 0.7734375f, 0.328125f),
            CharacterHairRect(0.55859375f, 0.3203125f, 0.7265625f, 0.4453125f),
        ),
    ),
    "pose-pet-mug" to CharacterTagColorRegion(
        eyes = listOf(
            CharacterEyeEllipse(0.4453125f, 0.359375f, 0.03515625f, 0.02734375f),
            CharacterEyeEllipse(0.58203125f, 0.34765625f, 0.03515625f, 0.02734375f),
        ),
        hair = listOf(
            CharacterHairRect(0f, 0f, 1f, 0.45703125f),
        ),
    ),
    "pose-doze" to CharacterTagColorRegion(
        eyes = emptyList(),
        hair = listOf(
            CharacterHairRect(0f, 0f, 1f, 0.71875f),
            CharacterHairRect(0.08203125f, 0.671875f, 0.34765625f, 0.78515625f),
            CharacterHairRect(0.7421875f, 0.70703125f, 0.859375f, 0.76953125f),
        ),
    ),
    "pose-pet-smile" to CharacterTagColorRegion(
        eyes = emptyList(),
        hair = listOf(
            CharacterHairRect(0f, 0f, 1f, 0.3984375f),
            CharacterHairRect(0.265625f, 0.39453125f, 0.42578125f, 0.4296875f),
            CharacterHairRect(0.62890625f, 0.390625f, 0.7109375f, 0.4375f),
        ),
    ),
    "pose-stand-blink" to CharacterTagColorRegion(
        eyes = emptyList(),
        hair = listOf(
            CharacterHairRect(0f, 0f, 1f, 0.515625f),
            CharacterHairRect(0.3671875f, 0.5078125f, 0.4765625f, 0.546875f),
            CharacterHairRect(0.5546875f, 0.5078125f, 0.64453125f, 0.546875f),
        ),
    ),
    "pose-side-blink" to CharacterTagColorRegion(
        eyes = emptyList(),
        hair = listOf(
            CharacterHairRect(0f, 0f, 1f, 0.6640625f),
            CharacterHairRect(0.33984375f, 0.65234375f, 0.5078125f, 0.74609375f),
        ),
    ),
    "pose-rest-blink" to CharacterTagColorRegion(
        eyes = emptyList(),
        hair = listOf(
            CharacterHairRect(0f, 0f, 1f, 0.72265625f),
            CharacterHairRect(0.12890625f, 0.7109375f, 0.3828125f, 0.7578125f),
            CharacterHairRect(0.703125f, 0.70703125f, 0.80078125f, 0.75390625f),
        ),
    ),
    "pose-pet-neutral" to CharacterTagColorRegion(
        eyes = listOf(
            CharacterEyeEllipse(0.4375f, 0.3984375f, 0.0390625f, 0.03125f),
            CharacterEyeEllipse(0.58984375f, 0.390625f, 0.0390625f, 0.03125f),
        ),
        hair = listOf(
            CharacterHairRect(0f, 0f, 1f, 0.515625f),
            CharacterHairRect(0.3671875f, 0.5078125f, 0.4765625f, 0.546875f),
            CharacterHairRect(0.5546875f, 0.5078125f, 0.64453125f, 0.546875f),
        ),
    ),
    "pose-lift-b" to CharacterTagColorRegion(
        eyes = listOf(
            CharacterEyeEllipse(0.42578125f, 0.4375f, 0.0390625f, 0.03125f),
            CharacterEyeEllipse(0.57421875f, 0.39453125f, 0.0390625f, 0.03125f),
        ),
        hair = listOf(
            CharacterHairRect(0f, 0f, 0.7578125f, 0.46875f),
            CharacterHairRect(0f, 0.46484375f, 0.5390625f, 0.515625f),
            CharacterHairRect(0.5703125f, 0.45703125f, 0.671875f, 0.49609375f),
        ),
    ),
    "pose-lift-c" to CharacterTagColorRegion(
        eyes = listOf(
            CharacterEyeEllipse(0.42578125f, 0.4375f, 0.0390625f, 0.03125f),
            CharacterEyeEllipse(0.57421875f, 0.39453125f, 0.0390625f, 0.03125f),
        ),
        hair = listOf(
            CharacterHairRect(0f, 0f, 0.7578125f, 0.46875f),
            CharacterHairRect(0f, 0.46484375f, 0.5390625f, 0.515625f),
            CharacterHairRect(0.5703125f, 0.45703125f, 0.671875f, 0.49609375f),
        ),
    ),
)

/** Eye ellipses always take precedence over hair rects; returns 2 for eyes, 1 for hair, 0 for untouched. */
internal fun axuCharacterColorRegion(tag: String, x: Float, y: Float): Int {
    if (!x.isFinite() || !y.isFinite() || x !in 0f..1f || y !in 0f..1f) return 0
    val entry = axuColorRegions[tag] ?: return 0
    if (entry.eyes.any { it.contains(x, y) }) return 2
    if (entry.hair.any { it.contains(x, y) }) return 1
    return 0
}

/** `orbis-axu-v1` matches blue chroma only so warm skin tones near eye ellipses are never tinted. */
internal fun isAxuRecolorableBlue(hue: Float, sat: Float): Boolean =
    hue in 198f..249f && sat >= 0.14f

/** Pose-independent chroma key for `orbis-chroma-v1`: blue hair (1), emerald-green eyes (2). */
internal fun chromaColorRegion(hue: Float, sat: Float): Int = when {
    hue in 195f..248f && sat >= 0.14f -> 1
    hue in 110f..175f && sat >= 0.22f -> 2
    else -> 0
}
