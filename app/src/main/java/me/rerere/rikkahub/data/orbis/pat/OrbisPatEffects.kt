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
        OrbisEffectSpec("fireworks", "烟花", "🎆", listOf("🎆"), listOf("放烟花", "烟花"), 2800, "🎆 升空夜空烟花，双层菊花焰火绽放（关键词：放烟花 / 烟花）"),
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
        // 6 Spring Festival effects
        OrbisEffectSpec("firecracker", "鞭炮", "🧨", listOf("🧨"), listOf("放鞭炮", "鞭炮", "爆竹"), 2600, "🧨 整串红鞭炮劈里啪啦连环炸响、漫天红纸屑（关键词：放鞭炮 / 鞭炮 / 爆竹）"),
        OrbisEffectSpec("double_bang", "二踢脚", "💥", listOf("💥"), listOf("二踢脚", "双响炮", "双响"), 2700, "💥 二踢脚两段式爆响：贴地第一响起飞、高空第二响炸开金红大焰火（关键词：二踢脚 / 双响炮 / 双响）"),
        OrbisEffectSpec("sky_rocket", "窜天猴", "🚀", listOf("🚀"), listOf("窜天猴", "冲天炮"), 2600, "🚀 三支窜天猴歪扭着金火星弧线接连蹿上高空炸开星花（关键词：窜天猴 / 冲天炮）"),
        OrbisEffectSpec("red_packet", "红包雨", "🧧", listOf("🧧"), listOf("恭喜发财", "发红包", "压岁钱", "红包"), 2800, "🧧 漫天红金大红包与旋转铜钱雨（关键词：恭喜发财 / 发红包 / 压岁钱 / 红包）"),
        OrbisEffectSpec("lantern_fest", "新春灯笼", "🏮", listOf("🏮"), listOf("新年快乐", "新春快乐", "除夕快乐", "大吉大利", "过年好"), 2800, "🏮 夜色中暖红金穗灯笼缓缓升空（关键词：新年快乐 / 过年好 / 新春快乐 / 除夕快乐 / 大吉大利）"),
        OrbisEffectSpec("sparkler", "仙女棒", "🎇", listOf("🎇"), listOf("仙女棒", "烟花棒", "呲花"), 2700, "🎇 手持仙女棒在夜幕划出金色星轨并喷射针状火星（关键词：仙女棒 / 烟花棒 / 呲花）"),
    )

    private data class BuiltInKeywordEntry(
        val spec: OrbisEffectSpec,
        val keyword: String,
        val ignoreCase: Boolean,
    )

    private fun hasAsciiLetter(value: String): Boolean {
        for (i in value.indices) {
            val ch = value[i]
            if (ch in 'A'..'Z' || ch in 'a'..'z') return true
        }
        return false
    }

    private val byId: Map<String, OrbisEffectSpec> = ALL.associateBy { it.id }

    private val builtInKeywordEntries: List<BuiltInKeywordEntry> = ALL.flatMap { spec ->
        spec.builtInKeywords.map { kw -> BuiltInKeywordEntry(spec, kw, hasAsciiLetter(kw)) }
    }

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

        // 2. AI custom private keywords (case-insensitive only when keyword contains ASCII letters)
        if (customKeywords.isNotEmpty()) {
            var bestIdx = Int.MAX_VALUE
            var bestLen = -1
            var bestSpec: OrbisEffectSpec? = null
            var bestToken = ""
            for ((kw, effectId) in customKeywords) {
                val trimmed = kw.trim()
                if (trimmed.isEmpty()) continue
                val spec = byId[effectId] ?: continue
                val idx = source.indexOf(trimmed, ignoreCase = hasAsciiLetter(trimmed))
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

        // 3. Built-in keywords (exact indexOf for pure CJK avoids per-char Unicode case folding)
        var bestKwIdx = Int.MAX_VALUE
        var bestKwLen = -1
        var bestKwSpec: OrbisEffectSpec? = null
        var bestKwToken = ""
        for (entry in builtInKeywordEntries) {
            val kw = entry.keyword
            val idx = if (entry.ignoreCase) source.indexOf(kw, ignoreCase = true) else source.indexOf(kw)
            if (idx >= 0 && (idx < bestKwIdx || (idx == bestKwIdx && kw.length > bestKwLen))) {
                bestKwIdx = idx
                bestKwLen = kw.length
                bestKwSpec = entry.spec
                bestKwToken = kw
            }
        }
        return bestKwSpec?.let { MatchedOrbisEffect(it, "keyword", bestKwToken) }
    }

    internal data class EffectScanItem(
        val timestampMs: Long,
        val precomputedEffectId: String? = null,
        val needsTextMatch: Boolean = false,
        val readText: () -> String = { "" },
    )

    internal data class WatermarkEffectEvaluation(
        val newWatermarkMs: Long?,
        val effectIdToPlay: String?,
    )

    /**
     * Evaluates the single latest fullscreen effect strictly newer than [savedWatermark].
     * - When [savedWatermark] is null (first open), only seeds the watermark from max timestamp
     *   and never invokes [EffectScanItem.readText] or [match].
     * - When [savedWatermark] is present, skips [EffectScanItem.readText] and [match] for all
     *   historical items at or before [savedWatermark].
     */
    internal fun evaluatePendingWatermarkEffect(
        items: List<EffectScanItem>,
        savedWatermark: Long?,
        effectsEnabled: Boolean,
        reducedMotion: Boolean,
        customKeywords: Map<String, String>,
        nowMs: Long = System.currentTimeMillis(),
    ): WatermarkEffectEvaluation {
        if (savedWatermark == null) {
            val latest = items.maxOfOrNull { it.timestampMs } ?: nowMs
            return WatermarkEffectEvaluation(newWatermarkMs = latest, effectIdToPlay = null)
        }
        var newMax: Long? = null
        var latestEffect: String? = null
        for (item in items) {
            if (item.timestampMs <= savedWatermark) continue
            if (newMax == null || item.timestampMs > newMax) {
                newMax = item.timestampMs
            }
            if (effectsEnabled && !reducedMotion) {
                val matchedId = if (item.needsTextMatch) {
                    match(item.readText(), customKeywords)?.spec?.id
                } else {
                    item.precomputedEffectId
                }
                if (matchedId != null) {
                    latestEffect = matchedId
                }
            }
        }
        return WatermarkEffectEvaluation(newWatermarkMs = newMax, effectIdToPlay = latestEffect)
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
