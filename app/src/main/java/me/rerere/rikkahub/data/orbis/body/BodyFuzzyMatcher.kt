package me.rerere.rikkahub.data.orbis.body

import java.text.Normalizer
import java.util.Locale

/**
 * Local, deterministic colloquial near-synonym and gap-tolerant phrase matcher with clause-level
 * negation guards. Used ONLY when a [BodyRule] explicitly sets `fuzzyMatch = true`.
 */
internal object BodyFuzzyMatcher {
    private val CLAUSE_SPLIT_REGEX = Regex("[，,、；;：:…—~～]+")
    private val DOUBLE_NEGATION_EXCEPTIONS = listOf(
        "忍不住",
        "情不自禁",
        "不得不",
        "不能不",
        "不是不",
        "并非不",
        "没有不",
        "不会不",
        "何尝不",
        "无不",
        "莫不",
        "岂不",
    )
    private val NEGATION_MARKERS = listOf(
        "千万不要",
        "千万别",
        "不可以",
        "拒绝",
        "懒得",
        "不要",
        "不想",
        "不用",
        "不必",
        "不许",
        "不准",
        "不能",
        "不是",
        "并非",
        "没有",
        "没太",
        "不太",
        "并不",
        "毫不",
        "从不",
        "绝不",
        "才不",
        "可别",
        "别再",
        "别",
        "不",
        "没",
        "勿",
        "非",
    )
    private const val ALLOWED_INTERVENING_CHARS = "再老总太怎么很真跟和你我他她它去来就也还给让被把要会想能乱瞎一直"
    private const val VERB_OBJECT_FILLERS = "一了着过下住紧你我他的小好很真太再快点儿个"
    private val REDUPLICATION_SUFFIXES = listOf("一下", "一口", "一会儿", "一会", "住", "紧")

    private val EXPRESSION_GROUPS: List<Set<String>> = listOf(
        setOf("抱抱", "拥抱", "抱一下", "抱一抱", "抱住", "抱紧", "贴贴", "蹭蹭", "依偎"),
        setOf("摸头", "摸摸头", "揉头", "揉揉头", "拍拍头", "顺毛", "揉脑袋", "摸脑袋"),
        setOf("亲亲", "亲一下", "亲一口", "么么", "么么哒", "吻"),
        setOf("夸夸", "真棒", "好棒", "太棒了", "好厉害", "真厉害", "干得漂亮", "做得好", "优秀", "了不起"),
        setOf("安慰", "哄哄", "没事的", "陪着你", "有我在", "辛苦了"),
        setOf("想你", "好想你", "很想你", "想念", "惦记", "挂念"),
        setOf("对不起", "抱歉", "不好意思", "是我不好", "原谅我"),
        setOf("开心", "高兴", "快乐", "愉快", "欢喜", "好开心", "超开心", "美滋滋"),
        setOf("累了", "好累", "很累", "疲惫", "困了", "好困", "乏了", "精疲力尽"),
        setOf("生气", "发火", "气死了", "恼火", "不爽", "生闷气", "气呼呼"),
        setOf("难过", "伤心", "委屈", "哭了", "好难受", "心酸", "失落", "沮丧"),
        setOf("害羞", "脸红", "羞涩", "扭捏"),
        setOf("休息", "歇一会儿", "歇一歇", "歇会儿", "小憩", "打个盹", "放松一下"),
        setOf("晚安", "睡了", "去睡了", "好梦", "早点睡"),
        setOf("早安", "早上好", "起床了", "醒了"),
    )

    private fun normalized(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT)
        .replace(Regex("\\s+"), "")
        .trim('，', ',', '。', '.', '！', '!', '？', '?')

    private fun isCjk(ch: Char): Boolean = ch in '\u4E00'..'\u9FFF'

    internal fun expandCandidateTerms(triggers: List<String>): List<String> {
        val normalizedTriggers = triggers.map(::normalized).filter { it.isNotEmpty() }.distinct()
        val expanded = LinkedHashSet<String>(normalizedTriggers)
        for (term in normalizedTriggers) {
            for (group in EXPRESSION_GROUPS) {
                if (term in group) {
                    expanded.addAll(group)
                }
            }
            if (term.length == 2 && isCjk(term[0]) && term[0] == term[1]) {
                val stem = term[0]
                expanded.add("${stem}一${stem}")
                REDUPLICATION_SUFFIXES.forEach { suffix -> expanded.add("$stem$suffix") }
            }
        }
        return expanded.sortedByDescending { it.length }
    }

    internal fun isNegatedBefore(clause: String, matchStart: Int): Boolean {
        if (matchStart <= 0 || matchStart >= clause.length) return false
        // Walk back past reduplicated verb prefix (e.g. "别摸摸我的头" / "不许揉揉头").
        var effectiveStart = matchStart
        val firstChar = clause[matchStart]
        while (effectiveStart > 0 && clause[effectiveStart - 1] == firstChar) {
            effectiveStart--
        }
        if (effectiveStart <= 0) return false
        val windowStart = (effectiveStart - 8).coerceAtLeast(0)
        val prefix = clause.substring(windowStart, effectiveStart)
        if (prefix.isEmpty()) return false

        // Double-negation / positive-idiom override (e.g. "忍不住抱抱你", "情不自禁想你").
        for (exception in DOUBLE_NEGATION_EXCEPTIONS) {
            val idx = prefix.lastIndexOf(exception)
            if (idx >= 0) {
                val tail = prefix.substring(idx + exception.length)
                if (tail.length <= 3 && tail.all { it in ALLOWED_INTERVENING_CHARS }) {
                    return false
                }
            }
        }

        for (marker in NEGATION_MARKERS) {
            var pos = prefix.lastIndexOf(marker)
            while (pos >= 0) {
                val between = prefix.substring(pos + marker.length)
                if (between.length <= 4 && between.all { it in ALLOWED_INTERVENING_CHARS }) {
                    return true
                }
                if (pos == 0) break
                pos = prefix.lastIndexOf(marker, pos - 1)
            }
        }
        return false
    }

    private fun findGapTolerantSpans(clause: String, triggers: List<String>): List<IntRange> {
        val spans = mutableListOf<IntRange>()
        for (raw in triggers) {
            val trigger = normalized(raw)
            if (trigger.length != 2 || !isCjk(trigger[0]) || !isCjk(trigger[1]) || trigger[0] == trigger[1]) {
                continue
            }
            val first = trigger[0]
            val second = trigger[1]
            var i = clause.indexOf(first)
            while (i >= 0 && i < clause.length - 1) {
                val maxEnd = (i + 5).coerceAtMost(clause.length - 1)
                for (j in (i + 2)..maxEnd) {
                    if (clause[j] == second) {
                        val gap = clause.substring(i + 1, j)
                        if (gap.isNotEmpty() && gap.all { it == first || it in VERB_OBJECT_FILLERS }) {
                            spans += i..j
                            break
                        }
                    }
                }
                i = clause.indexOf(first, i + 1)
            }
        }
        return spans
    }

    fun countMatches(sentence: String, rule: BodyRule): Int {
        val triggers = (rule.keywords + rule.synonyms).map(::normalized).filter { it.isNotEmpty() }.distinct()
        if (triggers.isEmpty()) return 0
        val terms = expandCandidateTerms(triggers)
        val clauses = sentence.split(CLAUSE_SPLIT_REGEX).filter { it.isNotBlank() }
        var total = 0
        for (clause in clauses) {
            if (total >= 30) break
            val candidates = mutableListOf<IntRange>()
            for (word in terms) {
                var start = clause.indexOf(word)
                while (start >= 0) {
                    if (!isNegatedBefore(clause, start)) {
                        candidates += start until (start + word.length)
                    }
                    start = clause.indexOf(word, start + 1)
                }
            }
            for (span in findGapTolerantSpans(clause, triggers)) {
                if (!isNegatedBefore(clause, span.first)) {
                    candidates += span
                }
            }
            if (candidates.isEmpty()) continue
            val taken = BooleanArray(clause.length)
            candidates.sortedWith(compareByDescending<IntRange> { it.last - it.first + 1 }.thenBy { it.first })
                .forEach { range ->
                    if (total >= 30) return@forEach
                    if (range.none { taken[it] }) {
                        range.forEach { taken[it] = true }
                        total++
                    }
                }
        }
        return total
    }
}
