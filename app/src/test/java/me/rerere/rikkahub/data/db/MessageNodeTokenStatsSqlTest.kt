package me.rerere.rikkahub.data.db

import me.rerere.rikkahub.data.db.dao.TOKEN_STATS_SQL_TEXT
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageNodeTokenStatsSqlTest {
    @Test
    fun `token stats query prefers complete self-consistent turnUsage and falls back atomically to usage`() {
        val sql = TOKEN_STATS_SQL_TEXT
        assertTrue(sql.contains("json_type(j.value, '$.turnUsage') = 'object'"))
        assertTrue(sql.contains("json_type(j.value, '$.usage') = 'object'"))
        assertTrue(sql.contains("json_type(t, '$.requestCount') = 'integer'"))
        assertTrue(sql.contains("json_type(t, '$.missingUsageRequests') = 'integer'"))
        assertTrue(sql.contains("json_type(t, '$.cachedReportedRequests') = 'integer'"))
        assertTrue(sql.contains("THEN t ELSE s END AS u"))
        assertTrue(sql.contains("COALESCE(SUM(CAST(json_extract(u, '$.promptTokens') AS INTEGER)), 0) AS promptTokens"))
        assertTrue(sql.contains("COALESCE(SUM(CAST(json_extract(u, '$.completionTokens') AS INTEGER)), 0) AS completionTokens"))
        assertTrue(sql.contains("COALESCE(SUM(CAST(json_extract(u, '$.cachedTokens') AS INTEGER)), 0) AS cachedTokens"))
    }
}
