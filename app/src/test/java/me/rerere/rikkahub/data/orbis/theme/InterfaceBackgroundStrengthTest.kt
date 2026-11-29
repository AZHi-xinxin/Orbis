package me.rerere.rikkahub.data.orbis.theme

import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class InterfaceBackgroundStrengthTest {
    private fun withStore(block: (ThemeRepository, File) -> Unit) {
        val root = Files.createTempDirectory("interface-strength").toFile()
        try { block(ThemeRepository(root.resolve("orbis-themes/owner")), root) }
        finally { root.deleteRecursively() }
    }

    private fun publish(store: ThemeRepository, body: ThemePackage): ThemeRef {
        val draft = store.write(themeJson.encodeToString(body))
        val published = store.publish(draft.id, draft.revision)
        return ThemeRef(published.id, published.revision)
    }

    @Test fun preferenceSurvivesReopenAndAiRevisionWithoutChangingAuthoredVersionsOrOtherOwners() = withStore { store, root ->
        val original = ThemePackage(name = "猫院", interfaceTheme = ThemeInterface(card = ThemeSurface(opacity = .8f)))
        val ref = publish(store, original)
        store.confirm(ref)
        store.setInterfaceBackgroundStrength(ref, .5f)
        val reopened = ThemeRepository(root.resolve("orbis-themes/owner"))
        assertEquals(.5f, reopened.snapshot().interfaceBackgroundStrength[ref.id]!!, 0f)
        assertEquals(original, reopened.snapshot().resolve(ref))
        assertEquals(.4f, reopened.snapshot().displayBody()!!.interfaceTheme!!.card!!.opacity, 0f)
        assertTrue(ThemeRepository(root.resolve("orbis-themes/other")).snapshot().interfaceBackgroundStrength.isEmpty())

        val changed = store.patch("""{"interface":{"card":{"opacity":0.6}}}""", ref.id, ref.revision)
        val next = store.publish(ref.id, changed.revision)
        val updated = ThemeRef(ref.id, next.revision)
        store.confirm(updated)
        assertEquals(.3f, store.snapshot().displayBody()!!.interfaceTheme!!.card!!.opacity, 0f)
        assertEquals(.6f, store.snapshot().resolve()!!.interfaceTheme!!.card!!.opacity, 0f)
        assertThrows(IllegalStateException::class.java) { store.setInterfaceBackgroundStrength(ref, .2f) }

        val other = publish(store, ThemePackage(name = "另一套", interfaceTheme = ThemeInterface()))
        assertNull(store.snapshot().interfaceBackgroundStrength[other.id])
        store.setInterfaceBackgroundStrength(updated, null)
        assertEquals(store.snapshot().resolve(), store.snapshot().displayBody())
        assertTrue(store.snapshot().interfaceBackgroundStrength.isEmpty())
        store.setInterfaceBackgroundStrength(updated, .2f)
        store.delete(updated.id, updated.revision)
        assertTrue(ThemeRepository(root.resolve("orbis-themes/owner")).snapshot().interfaceBackgroundStrength.isEmpty())
    }

    @Test fun displayScalesEveryInterfaceSurfaceAndInheritedNavigationOnly() {
        val asset = "a".repeat(64) + ".png"
        val frame = ThemeImageFrame(asset)
        val body = ThemePackage(name = "范围检查", assets = listOf(asset),
            background = ThemeBackground("image", asset, dim = .12f),
            chrome = ThemeChrome(surface = ThemeSurface(opacity = .9f), dockSurface = ThemeSurface(opacity = .7f)),
            interfaceTheme = ThemeInterface(
                background = ThemeBackground("image", asset, dim = .3f),
                surface = ThemeSurface(opacity = .8f),
                drawer = ThemeSurface(opacity = .6f, texture = ThemeBubbleTexture()),
                composerPanel = ThemeSurface(opacity = .4f), navigation = ThemeSurface(opacity = .2f),
                card = ThemeSurface(opacity = .5f, imageFrame = frame),
                header = ThemeSurface(opacity = .3f),
            ))
        body.validate()
        val shown = body.withInterfaceBackgroundStrength(.5f)
        assertEquals(body, shown.copy(interfaceTheme = body.interfaceTheme))
        val ui = shown.interfaceTheme!!
        assertEquals(body.interfaceTheme!!.colors, ui.colors)
        assertEquals(body.interfaceTheme.background, ui.background)
        val expected = mapOf("surface" to .4f, "drawer" to .3f, "composerPanel" to .2f,
            "navigation" to .1f, "card" to .25f, "header" to .15f, "dock" to .35f, "star" to .35f)
        expected.forEach { (role, opacity) -> assertEquals(role, opacity, ui.surfaceFor(role).opacity, 0f) }
        assertEquals(frame, ui.card!!.imageFrame)
        assertEquals(body.interfaceTheme.drawer!!.texture, ui.drawer!!.texture)
        assertSame(body, body.withInterfaceBackgroundStrength(1f))
        body.withInterfaceBackgroundStrength(0f).interfaceTheme!!.surfaces().values.filterNotNull().forEach {
            assertEquals(0f, it.opacity, 0f)
        }
        val noInterface = body.copy(interfaceTheme = null)
        assertSame(noInterface, noInterface.withInterfaceBackgroundStrength(.5f))
    }

    @Test fun defaultInterfaceSurfacesAreAdjustableAndInkOverrideStillComposes() = withStore { store, _ ->
        val ref = publish(store, ThemePackage(name = "默认背景", interfaceTheme = ThemeInterface()))
        store.confirm(ref)
        store.setInterfaceBackgroundStrength(ref, 0f)
        store.setMaterialTextColor(ref, MaterialTextTarget.USER, "#FFFFFF")
        val shown = store.snapshot().displayBody()!!
        listOf("surface", "drawer", "composerPanel", "navigation", "card", "header", "dock", "star").forEach {
            assertEquals(it, 0f, shown.interfaceTheme!!.surfaceFor(it).opacity, 0f)
        }
        assertEquals("#FFFFFF", shown.bubbles.user.text)
        assertEquals(store.snapshot().resolve()!!.chrome, shown.chrome)
        assertEquals(store.snapshot().resolve()!!.colors, shown.colors)
    }

    @Test fun invalidStrengthMissingInterfaceAndInactiveReferenceDoNotWrite() = withStore { store, root ->
        val ref = publish(store, ThemePackage(name = "面板", interfaceTheme = ThemeInterface()))
        store.confirm(ref)
        val path = root.resolve("orbis-themes/owner/themes.json")
        val before = path.readBytes()
        listOf(-.1f, 1.1f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY).forEach { value ->
            assertThrows(IllegalArgumentException::class.java) { store.setInterfaceBackgroundStrength(ref, value) }
            assertArrayEquals(before, path.readBytes())
        }
        val plain = publish(store, ThemePackage(name = "只改聊天"))
        assertThrows(IllegalStateException::class.java) { store.setInterfaceBackgroundStrength(plain, .5f) }
        store.confirm(plain)
        assertThrows(IllegalStateException::class.java) { store.setInterfaceBackgroundStrength(plain, .5f) }
        assertTrue(store.snapshot().interfaceBackgroundStrength.isEmpty())
    }

    @Test fun oldStateDefaultsAndPackageCannotChangeHumanPreference() {
        assertTrue(themeJson.decodeFromString<ThemeState>("{}").interfaceBackgroundStrength.isEmpty())
        assertThrows(Exception::class.java) { parseTheme("""{"name":"越界","interfaceBackgroundStrength":{"anything":0.1}}""") }
    }

    @Test fun diskAndBackupValidationRejectOutOfRangeAndOrphanPreferences() = withStore { store, root ->
        val ref = publish(store, ThemePackage(name = "面板", interfaceTheme = ThemeInterface()))
        store.confirm(ref)
        val original = store.snapshot()
        val file = root.resolve("orbis-themes/owner/themes.json")
        listOf(mapOf(ref.id to -1f), mapOf(ref.id to 1.01f), mapOf("missing" to .5f)).forEach { invalid ->
            val bytes = themeJson.encodeToString(original.copy(interfaceBackgroundStrength = invalid)).toByteArray()
            file.writeBytes(bytes)
            assertThrows(Exception::class.java) { ThemeRepository(file.parentFile).snapshot() }
            assertThrows(Exception::class.java) { ThemeBackup.validate("orbis-themes/owner/themes.json", bytes) }
        }
        val valid = themeJson.encodeToString(original.copy(interfaceBackgroundStrength = mapOf(ref.id to .5f))).toByteArray()
        file.writeBytes(valid)
        ThemeBackup.validate("orbis-themes/owner/themes.json", valid)
        assertEquals(.5f, ThemeRepository(file.parentFile).snapshot().interfaceBackgroundStrength[ref.id]!!, 0f)
    }
}
