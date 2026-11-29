package me.rerere.rikkahub.data.orbis.theme

import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.theme.CustomTheme
import me.rerere.rikkahub.ui.theme.resolveThemeForAppearance
import org.junit.Assert.*
import org.junit.Test

class ThemeNativeContractTest {
    private val owner="00000000-0000-4000-8000-000000000001"
    private val other="00000000-0000-4000-8000-000000000002"
    private val body=ThemeNativeDefinition("海盐夜航","#335577","#aaccee")
    @Test fun appendPreservesSelectionHumanThemesAndOtherAssistantAndRetryDeduplicates() {
        val human=CustomTheme(name="我的手动配色")
        val otherTheme=body.theme(other)
        val before=Settings(themeId=human.id,customThemes=listOf(human,otherTheme),dynamicColor=true)
        val theme=body.theme(owner)
        val after=appendNativeTheme(before,owner,theme)
        assertEquals(before,after.copy(customThemes=before.customThemes))
        assertEquals(listOf(human,otherTheme,theme),after.customThemes)
        assertEquals(after,appendNativeTheme(after,owner,body.copy(secondary="#AACCEE").theme(owner)))
        assertTrue(theme.isAiNativeTheme());assertTrue(theme.isNativeThemeOf(owner));assertFalse(theme.isNativeThemeOf(other))
    }
    @Test fun nextDesignDoesNotRecolorTheSelectedOneAndHumanEditsAreNeverOverwritten() {
        val original=body.theme(owner)
        val selected=Settings(themeId=original.id,customThemes=listOf(original))
        val next=body.copy(primary="#556677").theme(owner)
        val after=appendNativeTheme(selected,owner,next)
        assertEquals(original.id,after.themeId);assertEquals(original,after.customThemes.first())
        assertNotEquals(original.id,next.id)
        val edited=selected.copy(customThemes=listOf(original.copy(primaryColorArgb=0xFF112233)))
        assertThrows(IllegalStateException::class.java) {appendNativeTheme(edited,owner,original)}
        assertThrows(IllegalArgumentException::class.java) {appendNativeTheme(selected,other,original)}
    }
    @Test fun savedDefinitionUsesTheExistingNativeLightDarkSchemeAndRoundTrips() {
        val theme=body.theme(owner)
        assertEquals(theme,themeJson.decodeFromString<CustomTheme>(themeJson.encodeToString(theme)))
        val resolved=resolveThemeForAppearance(theme.id,listOf(theme),orbis=true)
        for(dark in listOf(false,true)) {
            val expected=theme.generateColorScheme(dark);val actual=resolved.getColorScheme(dark)
            assertEquals(expected.primary,actual.primary);assertEquals(expected.background,actual.background)
        }
        assertThrows(IllegalArgumentException::class.java) {body.copy(primary="https://example.com").theme(owner)}
        assertThrows(Exception::class.java) {
            themeJson.decodeFromString<ThemeNativeDefinition>("""{"name":"x","primary":"#112233","id":"human"}""")
        }
    }
    @Test fun animatedContextFramePersistsWithoutChangingSelectedDesignAndRejectsInvalidPayloads() {
        val frame=ThemeDrawing(layers=listOf(ThemeVectorLayer("M10 10 L90 10 L90 90 L10 90 Z",stroke="#774455",
            motion=ThemeMotion(frames=listOf(ThemeKeyframe(0f),ThemeKeyframe(1f,rotation=180f))))))
        val original=body.theme(owner)
        val withFrame=body.copy(contextFrame=frame).theme(owner)
        assertEquals(frame,themeJson.decodeFromString<CustomTheme>(themeJson.encodeToString(withFrame)).nativeContextFrame())
        val after=appendNativeTheme(Settings(themeId=original.id,customThemes=listOf(original)),owner,withFrame)
        assertEquals(original.id,after.themeId);assertNotEquals(original.id,withFrame.id)
        ThemePackage(name="圆环",chrome=ThemeChrome(contextFrame=frame)).validate()
        assertThrows(IllegalArgumentException::class.java) {body.copy(contextFrame=ThemeDrawing()).theme(owner)}
        assertNull(withFrame.copy(contextFrameJson="broken import").nativeContextFrame())
    }
}
