package me.rerere.rikkahub.data.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AfdianSponsorParserTest {

    @Test
    fun parseAfdianSponsorsPage_parsesAvatarsNamesAndPagination() {
        val page1Json = """
            {
              "ec": 200,
              "em": "",
              "data": {
                "has_more": 1,
                "list": [
                  {"user_id": "u1", "name": "诺", "avatar": "https://pic1.afdiancdn.com/u1.jpeg"},
                  {"user_id": "u2", "name": "Cc", "avatar": "https://pic1.afdiancdn.com/default/avatar/avatar-blue.png"},
                  {"user_id": "u3", "name": "", "avatar": "https://pic1.afdiancdn.com/default/avatar/avatar-purple.png"}
                ]
              }
            }
        """.trimIndent()
        val page2Json = """
            {
              "ec": 200,
              "em": "",
              "data": {
                "has_more": 0,
                "list": [
                  {"user_id": "u2", "name": "Cc", "avatar": "https://pic1.afdiancdn.com/default/avatar/avatar-blue.png"},
                  {"user_id": "u4", "name": "栢.", "avatar": "https://pic1.afdiancdn.com/u4.jpeg"}
                ]
              }
            }
        """.trimIndent()

        val p1 = parseAfdianSponsorsPage(page1Json)
        assertTrue(p1.hasMore)
        assertEquals(3, p1.sponsors.size)
        assertEquals("诺", p1.sponsors[0].userName)
        assertEquals("爱发电用户", p1.sponsors[2].userName)

        val p2 = parseAfdianSponsorsPage(page2Json)
        assertFalse(p2.hasMore)

        val merged = mergeAfdianSponsorPages(listOf(p1, p2))
        assertEquals(listOf("诺", "Cc", "爱发电用户", "栢."), merged.map { it.userName })
        assertEquals("https://afdian.com/a/azhi1", ORBIS_AFDIAN_URL)
    }

    @Test
    fun parseAfdianSponsorsPage_throwsOnNon200ErrorCode() {
        val err = runCatching {
            parseAfdianSponsorsPage("""{"ec":400,"em":"bad param","data":{}}""")
        }.exceptionOrNull()
        assertTrue(err is IOException)
        assertEquals("bad param", err?.message)
    }
}
