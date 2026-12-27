package me.rerere.rikkahub.data.orbis.tabletop

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TabletopAbandonPendingArchiveTest {

    private fun readFile(relative: String): String = listOf(
        File("src/main/$relative"),
        File("app/src/main/$relative"),
    ).first { it.isFile }.readText().replace("\r\n", "\n")

    @Test
    fun abandonActionAndGuidanceAreWiredEndToEnd() {
        val js = readFile("assets/tabletop/game-records.js")
        assertTrue(js.contains("放弃待归档"))
        assertTrue(js.contains("确认放弃（不删原聊天）"))
        assertTrue(js.contains("abandon_game_archive"))
        assertTrue(js.contains("路径指引"))

        val page = readFile("java/me/rerere/rikkahub/ui/pages/orbis/OrbisTabletopPage.kt")
        assertTrue(page.contains("\"abandon_game_archive\" -> host.abandonPendingArchive("))
        assertTrue(page.contains("\"game_records\",\"recover_game_archive\",\"abandon_game_archive\""))

        val host = readFile("java/me/rerere/rikkahub/data/orbis/tabletop/TabletopConversationHost.kt")
        assertTrue(host.contains("suspend fun abandonPendingArchive("))
        assertTrue(host.contains("\"room_still_active\""))
        assertTrue(host.contains("remove(pendingKey)"))
    }
}
