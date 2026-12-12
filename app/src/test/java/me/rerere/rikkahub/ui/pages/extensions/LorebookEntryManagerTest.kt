package me.rerere.rikkahub.ui.pages.extensions

import me.rerere.rikkahub.data.model.PromptInjection
import org.junit.Assert.*
import org.junit.Test

class LorebookEntryManagerTest {
    private fun entry(
        name: String,
        enabled: Boolean = true,
        keywords: List<String> = listOf("kw"),
        content: String = "body",
    ) = PromptInjection.RegexInjection(
        name = name,
        enabled = enabled,
        keywords = keywords,
        content = content,
    )

    @Test
    fun extractsBracketedAndSeparatorPrefixesCleanly() {
        assertEquals("人物", extractLorebookEntryPrefix("[人物] 小明"))
        assertEquals("设定", extractLorebookEntryPrefix("【设定】世界观"))
        assertEquals("剧情", extractLorebookEntryPrefix("(剧情) 第一章"))
        assertEquals("地点", extractLorebookEntryPrefix("（地点）旧图书馆"))
        assertEquals("设定", extractLorebookEntryPrefix("设定-魔法体系"))
        assertEquals("角色", extractLorebookEntryPrefix("角色/主角"))
        assertEquals("规则", extractLorebookEntryPrefix("规则：夜禁"))
        assertEquals("分类", extractLorebookEntryPrefix("分类_子项"))
        assertEquals("世界", extractLorebookEntryPrefix("世界·地理"))
        assertEquals("分区", extractLorebookEntryPrefix("分区|背景"))

        // Plain names or degenerate strings remain ungrouped (null)
        assertNull(extractLorebookEntryPrefix("普通条目没有前缀"))
        assertNull(extractLorebookEntryPrefix("   "))
        assertNull(extractLorebookEntryPrefix("[仅标签无正文]"))
        assertNull(extractLorebookEntryPrefix("前缀-"))
        assertNull(extractLorebookEntryPrefix("-开头连字符"))
    }

    @Test
    fun filtersByQueryAcrossNameKeywordsContentAndStatus() {
        val e1 = entry("[人物] 阿止", enabled = true, keywords = listOf("星辰"), content = "温柔理性")
        val e2 = entry("[设定] 魔法", enabled = false, keywords = listOf("奥术"), content = "元素守恒")
        val e3 = entry("杂项记录", enabled = true, keywords = listOf("咖啡"), content = "喜欢拿铁和星辰")
        val all = listOf(e1, e2, e3)

        assertEquals(listOf(e1, e3), filterLorebookEntries(all, "", LorebookEntryStatusFilter.ENABLED))
        assertEquals(listOf(e2), filterLorebookEntries(all, "", LorebookEntryStatusFilter.DISABLED))
        assertEquals(listOf(e1, e3), filterLorebookEntries(all, "星辰", LorebookEntryStatusFilter.ALL))
        assertEquals(listOf(e2), filterLorebookEntries(all, "奥术", LorebookEntryStatusFilter.ALL))
        assertEquals(listOf(e2), filterLorebookEntries(all, "元素守恒", LorebookEntryStatusFilter.DISABLED))
        assertTrue(filterLorebookEntries(all, "不存在", LorebookEntryStatusFilter.ALL).isEmpty())
    }

    @Test
    fun groupsByPrefixPreservingOrderAndPlacesUngroupedLast() {
        val e1 = entry("[设定] 世界观", enabled = true)
        val e2 = entry("无前缀条目", enabled = false)
        val e3 = entry("人物-主角", enabled = true)
        val e4 = entry("[设定] 时间线", enabled = false)
        val e5 = entry("人物-配角", enabled = true)

        val groups = groupLorebookEntriesByPrefix(listOf(e1, e2, e3, e4, e5))
        assertEquals(listOf("设定", "人物", null), groups.map { it.prefix })
        assertEquals(listOf(e1, e4), groups[0].entries)
        assertEquals(1, groups[0].enabledCount)
        assertEquals(2, groups[0].totalCount)
        assertFalse(groups[0].allEnabled)
        assertEquals(listOf(e3, e5), groups[1].entries)
        assertTrue(groups[1].allEnabled)
        assertEquals(listOf(e2), groups[2].entries)

        assertEquals(listOf("设定", "人物"), distinctLorebookPrefixes(listOf(e1, e2, e3, e4, e5)))
    }

    @Test
    fun inlineToggleBatchAndPrefixEnableDisableAreImmutableAndExact() {
        val e1 = entry("[设定] A", enabled = true)
        val e2 = entry("[设定] B", enabled = false)
        val e3 = entry("[人物] C", enabled = true)
        val list = listOf(e1, e2, e3)

        val toggled = toggleLorebookEntryEnabled(list, e2.id, true)
        assertTrue(toggled[1].enabled)
        assertFalse(list[1].enabled)

        val batchDisabled = setLorebookEntriesEnabled(list, setOf(e1.id, e3.id), enabled = false)
        assertEquals(listOf(false, false, false), batchDisabled.map { it.enabled })

        val prefixEnabled = setLorebookEntriesEnabledByPrefix(batchDisabled, "设定", enabled = true)
        assertEquals(listOf(true, true, false), prefixEnabled.map { it.enabled })

        assertEquals(setOf(e1.id, e2.id), selectLorebookEntryIdsByPrefix(list, "设定"))
        assertEquals(setOf(e3.id), selectLorebookEntryIdsByPrefix(list, "人物"))
    }
}
