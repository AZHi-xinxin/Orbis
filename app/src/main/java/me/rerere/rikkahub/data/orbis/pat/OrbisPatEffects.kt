package me.rerere.rikkahub.data.orbis.pat

/**
 * Full catalog of fullscreen pat & chat effects (14583, 14586 §5, 14587, 14588).
 * Symbol/keyword mapping is exposed ONLY in AI tool documentation, never listed in human UI.
 */
data class OrbisEffectSpec(
    val id: String,
    val label: String,
    val badgeIcon: String,
    val symbols: List<String>,
    val builtInKeywords: List<String>,
    val durationMs: Int,
    val aiDescription: String,
)

data class MatchedOrbisEffect(
    val spec: OrbisEffectSpec,
    val matchedBy: String, // "symbol" | "custom_keyword" | "keyword"
    val triggerToken: String,
)

object OrbisPatEffects {
    const val MAX_NOTE_LENGTH = 30
    const val MAX_SUFFIX_LENGTH = 30
    const val MAX_CUSTOM_KEYWORDS = 50
    const val MAX_CUSTOM_KEYWORD_LENGTH = 24

    val ALL: List<OrbisEffectSpec> = listOf(
        // 20 symbol effects from 14586 §5
        OrbisEffectSpec("sparkles", "星光", "✨", listOf("✨"), emptyList(), 2200, "✨ 星光从屏幕中心散开"),
        OrbisEffectSpec("hearts", "爱心", "❤️", listOf("❤️", "❤"), listOf("我爱你", "爱你"), 2400, "❤️ 爱心从底部飘起（关键词：爱你 / 我爱你）"),
        OrbisEffectSpec("heartbeat", "心动", "💗", listOf("💗"), emptyList(), 2000, "💗 一颗大心在中央跳两下"),
        OrbisEffectSpec("bomb", "炸弹", "💣", listOf("💣"), emptyList(), 2100, "💣 炸弹落下，爆开，屏幕轻抖"),
        OrbisEffectSpec("anger", "生气", "💢", listOf("💢"), emptyList(), 1800, "💢 屏幕左右抖动，边缘泛红"),
        OrbisEffectSpec("fireworks", "烟花", "🎆", listOf("🎆"), emptyList(), 2800, "🎆 夜空烟花，屏幕先暗一下"),
        OrbisEffectSpec("confetti", "彩纸", "🎉", listOf("🎉"), emptyList(), 2500, "🎉 彩纸从顶部撒落"),
        OrbisEffectSpec("sakura", "樱花", "🌸", listOf("🌸"), emptyList(), 2700, "🌸 樱花花瓣斜飘"),
        OrbisEffectSpec("snow", "雪花", "❄️", listOf("❄️", "❄"), emptyList(), 2800, "❄️ 雪花慢落"),
        OrbisEffectSpec("rain", "雨丝", "🌧️", listOf("🌧️", "🌧"), emptyList(), 2600, "🌧️ 雨丝 + 玻璃上的水痕"),
        OrbisEffectSpec("lightning", "闪电", "⚡", listOf("⚡"), emptyList(), 1600, "⚡ 一道闪光，屏幕白一下"),
        OrbisEffectSpec("fire", "火苗", "🔥", listOf("🔥"), emptyList(), 2300, "🔥 底部升起火苗"),
        OrbisEffectSpec("moon", "月夜", "🌙", listOf("🌙"), listOf("晚安"), 2600, "🌙 屏幕调暗，右上角一弯月亮与几颗星（关键词：晚安）"),
        OrbisEffectSpec("sleep", "入睡", "💤", listOf("💤"), emptyList(), 2500, "💤 屏幕慢慢变暗，浮起 zzz"),
        OrbisEffectSpec("bubbles", "气泡", "🫧", listOf("🫧"), emptyList(), 2500, "🫧 气泡从底部升起后破掉"),
        OrbisEffectSpec("shooting_stars", "流星", "⭐", listOf("⭐"), emptyList(), 2300, "⭐ 几颗流星斜划过"),
        OrbisEffectSpec("paw_prints", "爪印", "🐾", listOf("🐾"), emptyList(), 2400, "🐾 一串爪印从一侧走到另一侧"),
        OrbisEffectSpec("wave", "挥手", "👋", listOf("👋"), emptyList(), 2000, "👋 屏幕边缘探出一只手挥两下"),
        OrbisEffectSpec("head_pat", "拍头", "🤚", listOf("🤚"), listOf("摸摸头", "拍拍"), 2000, "🤚 一只手从上方落下轻拍画面中心（关键词：拍拍 / 摸摸头）"),
        OrbisEffectSpec("leaves", "落叶", "🍃", listOf("🍃"), emptyList(), 2500, "🍃 风吹过，几片叶子掠过"),
        // 4 keyword-specific effects from 14587 §1
        OrbisEffectSpec("star_rain", "满屏星星", "🌟", listOf("🌟"), listOf("我想你了", "想你了"), 2600, "🌟 星星从上往下飘（关键词：我想你了 / 想你了）"),
        OrbisEffectSpec("morning_glow", "晨光", "🌅", listOf("🌅"), listOf("早安"), 2400, "🌅 晨光从屏幕一侧铺开（关键词：早安）"),
        OrbisEffectSpec("birthday", "生日快乐", "🎂", listOf("🎂"), listOf("生日快乐"), 2800, "🎂 彩纸 + 蛋糕（关键词：生日快乐）"),
        OrbisEffectSpec("hug", "拥抱", "🫂", listOf("🫂"), listOf("抱抱"), 2200, "🫂 屏幕两侧伸出手臂合拢一下（关键词：抱抱）"),
    )

    private val byId: Map<String, OrbisEffectSpec> = ALL.associateBy { it.id }

    fun findById(id: String?): OrbisEffectSpec? = id?.let(byId::get)

    /**
     * Scans [text] (e.g. pat note + suffix, or ordinary chat message prose) and returns at most ONE
     * matched effect with strict priority:
     * 1. First occurring recognized symbol in [text] (left-to-right scan).
     * 2. AI's custom private keywords (longest/earliest match).
     * 3. Built-in keywords (earliest/longest match).
     */
    fun match(
        text: String?,
        customKeywords: Map<String, String> = emptyMap(),
    ): MatchedOrbisEffect? {
        val source = text?.takeIf { it.isNotBlank() } ?: return null

        // 1. Symbols take strict top priority; earliest position in text wins (tie-break: longer symbol)
        var bestSymbolIdx = Int.MAX_VALUE
        var bestSymbolLen = -1
        var bestSymbolSpec: OrbisEffectSpec? = null
        var bestSymbolToken = ""
        for (spec in ALL) {
            for (sym in spec.symbols) {
                val idx = source.indexOf(sym)
                if (idx >= 0 && (idx < bestSymbolIdx || (idx == bestSymbolIdx && sym.length > bestSymbolLen))) {
                    bestSymbolIdx = idx
                    bestSymbolLen = sym.length
                    bestSymbolSpec = spec
                    bestSymbolToken = sym
                }
            }
        }
        if (bestSymbolSpec != null) {
            return MatchedOrbisEffect(bestSymbolSpec, "symbol", bestSymbolToken)
        }

        // 2. AI custom private keywords (case-insensitive)
        if (customKeywords.isNotEmpty()) {
            var bestIdx = Int.MAX_VALUE
            var bestLen = -1
            var bestSpec: OrbisEffectSpec? = null
            var bestToken = ""
            for ((kw, effectId) in customKeywords) {
                val trimmed = kw.trim()
                if (trimmed.isEmpty()) continue
                val spec = byId[effectId] ?: continue
                val idx = source.indexOf(trimmed, ignoreCase = true)
                if (idx >= 0 && (idx < bestIdx || (idx == bestIdx && trimmed.length > bestLen))) {
                    bestIdx = idx
                    bestLen = trimmed.length
                    bestSpec = spec
                    bestToken = trimmed
                }
            }
            if (bestSpec != null) {
                return MatchedOrbisEffect(bestSpec, "custom_keyword", bestToken)
            }
        }

        // 3. Built-in keywords (earliest index, tie-break longest)
        var bestKwIdx = Int.MAX_VALUE
        var bestKwLen = -1
        var bestKwSpec: OrbisEffectSpec? = null
        var bestKwToken = ""
        for (spec in ALL) {
            for (kw in spec.builtInKeywords) {
                val idx = source.indexOf(kw, ignoreCase = true)
                if (idx >= 0 && (idx < bestKwIdx || (idx == bestKwIdx && kw.length > bestKwLen))) {
                    bestKwIdx = idx
                    bestKwLen = kw.length
                    bestKwSpec = spec
                    bestKwToken = kw
                }
            }
        }
        return bestKwSpec?.let { MatchedOrbisEffect(it, "keyword", bestKwToken) }
    }

    /** AI-only effect catalog string (never shown in human UI). */
    val AI_EFFECT_CATALOG_GUIDE: String = buildString {
        appendLine("【拍一拍与聊天全屏特效对照表（仅 AI 可见，符号优先于关键词，单条只播一个）】")
        ALL.forEach { spec ->
            appendLine("- ${spec.id}：${spec.aiDescription}")
        }
        append("你也可以通过 orbis_pat(action=\"config\", custom_keyword_set={keyword, effect_id}) 添加只属于你们俩的私房触发词。")
    }
}
