package me.rerere.rikkahub.ui.pages.orbis

import me.rerere.rikkahub.data.orbis.theme.*
import org.junit.Assert.*
import org.junit.Test

class ThemeLauncherSectionsTest {
    @Test fun everyExistingShortcutKeepsExactlyOneEstablishedSection() {
        val ids=orbisLauncherSections.flatMap {it.ids}
        assertEquals(themeLauncherCatalog.keys,ids.toSet())
        assertEquals(ids.size,ids.toSet().size)
        assertEquals("work",launcherSectionFor("WORKSPACE"));assertEquals("play",launcherSectionFor("BODY"))
        assertEquals(listOf("ENCOUNTER","TOPIC_REMINDER","AGENT_WORK","CONNECTIONS","CALLS"),
            orbisLauncherSections.filter {it.fullWidth}.flatMap {it.ids})
    }
    @Test fun existingSavedOrderAndHiddenEntriesSurviveSectionPresentation() {
        val layout=ThemeLauncherLayout(order=listOf("BODY","WORKSPACE","GAMES"),hidden=setOf("GAMES"))
        val shown=orbisLauncherSections.flatMap {section -> layout.visible().filter {it in section.ids}}
        assertEquals(layout.visible().toSet(),shown.toSet());assertFalse("GAMES" in shown)
        assertTrue(shown.indexOf("WORKSPACE")<shown.indexOf("BODY"))
        assertEquals(listOf("BODY","WORKSPACE","GAMES"),layout.order)
    }
}
