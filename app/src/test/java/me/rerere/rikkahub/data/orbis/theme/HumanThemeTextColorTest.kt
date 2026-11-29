package me.rerere.rikkahub.data.orbis.theme
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class HumanThemeTextColorTest {
    @Test fun `human ink survives AI patch and reopening without rewriting original or another theme`() {
        val root=Files.createTempDirectory("theme-ink").toFile()
        try {
            val dir=root.resolve("orbis-themes/owner");val store=ThemeRepository(dir)
            val a=store.write("""{"name":"AI设计","bubbles":{"user":{"text":"#112233"},"voiceUser":{"text":"#334455"}}}""")
            val published=store.publish(a.id,a.revision);val ref=ThemeRef(a.id,published.revision)
            store.confirm(ref);store.setMaterialTextColor(ref,MaterialTextTarget.USER,"#FFFFFF")
            val s=ThemeRepository(dir).snapshot()
            assertEquals("#112233",s.resolve(ref)!!.bubbles.user.text)
            assertEquals("#FFFFFF",s.displayBody(ref)!!.bubbles.user.text)
            assertEquals("#FFFFFF",s.displayBody(ref)!!.bubbles.voiceUser!!.text)
            val changed=store.patch("""{"bubbles":{"user":{"text":"#223344"}}}""",a.id,published.revision)
            val next=store.publish(a.id,changed.revision);val updated=ThemeRef(a.id,next.revision);store.confirm(updated)
            assertEquals("#FFFFFF",store.snapshot().displayBody()!!.bubbles.user.text)
            val other=store.write("""{"name":"另一套"}""");assertEquals(1,other.revision)
            assertNull(store.snapshot().materialTextColors[other.id])
            assertThrows(IllegalStateException::class.java) {store.setMaterialTextColor(ref,MaterialTextTarget.USER,"#000000")}
            store.setMaterialTextColor(updated,MaterialTextTarget.USER,null)
            assertEquals("#223344",store.snapshot().displayBody()!!.bubbles.user.text)
            store.setMaterialTextColor(updated,MaterialTextTarget.USER,"#FFFFFF")
            store.delete(a.id,next.revision)
            assertTrue(store.snapshot().materialTextColors.isEmpty())
        } finally {root.deleteRecursively()}
    }
}
