package me.rerere.rikkahub.ui.pages.orbis.music

import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.orbis.music.*
import me.rerere.rikkahub.testutil.createShellComposeRule
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID

/** Real repository/player and native controls; only this test's synthetic WAV/copies are touched. */
class VoiceFavoritesUiDeviceTest {
    @get:Rule val compose = createShellComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val runtime get() = MusicRuntime.get(context)
    private val token = UUID.randomUUID().toString()
    private val tracks = mutableListOf<String>()
    private val groups = mutableListOf<String>()
    private val files = mutableListOf<File>()

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun source(): File {
        val seconds = 12
        val count = 8000 * seconds
        val data = ByteBuffer.allocate(44 + count * 2).order(ByteOrder.LITTLE_ENDIAN)
        data.put("RIFF".toByteArray()).putInt(36 + count * 2).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
        data.putInt(8000).putInt(16000).putShort(2).putShort(16).put("data".toByteArray()).putInt(count * 2)
        repeat(count) { data.putShort(0) }
        val root = File(context.cacheDir, "voice-ui-synthetic-$token").also { it.mkdirs(); files += it }
        return File(root, "${UUID.randomUUID()}.wav").also { it.writeBytes(data.array()) }
    }
    private fun voice(title: String): Pair<MusicTrack, File> {
        val source = source()
        val saved = VoiceFavoriteCopy(source.parentFile!!, runtime.store).save(
            source.toURI().toString(), digest(source.name.toByteArray()), title, inspectDuration = { 12_000 },
        ).track
        tracks += saved.id
        return saved to source
    }
    private fun group(name: String): MusicPlaylist = runtime.store.voicePlaylist(name).also { groups += it.id }
    private fun row(id: String) = compose.onNodeWithTag("voice-favorite-$id")
    private fun inDialog(text: String, tag: String) = compose.onNode(hasText(text) and hasAnyAncestor(hasTestTag(tag)))
    private fun chooseVoices() {
        compose.onNodeWithTag("voice-favorites-tab").performScrollTo().performClick()
        compose.onNodeWithText("我收藏的语音条").assertIsDisplayed()
    }
    private fun show() {
        runtime.store.appearance { it.copy(style = "galaxy") }
        compose.setContent { MaterialTheme { MusicLibraryPage(runtime, "合成伙伴", {}) } }
    }
    private fun shot(name: String) {
        compose.waitForIdle()
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        File(context.getExternalFilesDir(null), "voice-favorites-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @After fun cleanOwnFixtures() {
        runBlocking {
            if (runtime.playback.value.trackId in tracks) runtime.command("pause")
            tracks.forEach { id -> if (runtime.store.state.value.tracks.any { it.id == id }) runtime.deleteTrack(id) }
        }
        groups.forEach { id -> runtime.store.state.value.playlists.firstOrNull { it.id == id }?.let { runtime.store.deleteVoicePlaylist(id, it.revision) } }
        files.forEach { it.deleteRecursively() }
        runtime.library(false)
    }

    @Test fun separateTabSupportsRenameMovePlaylistDeleteAndSafePlayingCopyDelete() {
        val (voice, original) = voice("合成语音收藏")
        val originalBytes = original.readBytes()
        // This stands for a separately exported download: it is outside the library audio directory.
        val downloaded = File(context.cacheDir, "voice-ui-download-$token.wav").also { it.writeBytes(originalBytes); files += it }
        show()
        compose.onNodeWithText("歌曲", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNodeWithText(voice.title).assertDoesNotExist()
        compose.onNodeWithText("收藏", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNodeWithText(voice.title).assertDoesNotExist()
        chooseVoices()
        compose.onNodeWithText("↓  导入本地音乐").assertDoesNotExist()
        row(voice.id).assertIsDisplayed()

        compose.onNodeWithTag("voice-favorites-new-playlist").performClick()
        compose.onNodeWithTag("voice-name-input").performTextInput("合成晚安歌单")
        compose.onNodeWithText("保存").performClick()
        compose.waitUntil(5000) { runtime.store.state.value.playlists.any { it.kind == MusicKind.VOICE && it.name == "合成晚安歌单" } }
        val created = runtime.store.state.value.playlists.single { it.name == "合成晚安歌单" }.also { groups += it.id }
        compose.onNodeWithTag("voice-group-all").performClick()
        row(voice.id).performTouchInput { longClick() }
        inDialog("重命名语音条", "voice-actions-dialog").performClick()
        compose.onNodeWithTag("voice-name-input").performTextReplacement("改名后的合成语音")
        compose.onNodeWithText("保存").performClick()
        compose.waitUntil(5000) { runtime.store.track(voice.id).title == "改名后的合成语音" }
        row(voice.id).performTouchInput { longClick() }
        inDialog("移动到语音歌单", "voice-actions-dialog").performClick()
        inDialog(created.name, "voice-move-dialog").performClick()
        inDialog("移动", "voice-move-dialog").performClick()
        compose.waitUntil(5000) { voice.id in runtime.store.state.value.playlists.single { it.id == created.id }.tracks }

        compose.onNodeWithTag("voice-playlist-${created.id}").performScrollTo().performTouchInput { longClick() }
        inDialog("重命名语音歌单", "voice-actions-dialog").performClick()
        compose.onNodeWithTag("voice-name-input").performTextReplacement("新的晚安歌单")
        compose.onNodeWithText("保存").performClick()
        compose.waitUntil(5000) { runtime.store.state.value.playlists.single { it.id == created.id }.name == "新的晚安歌单" }
        compose.onNodeWithTag("voice-playlist-${created.id}").performScrollTo().performTouchInput { longClick() }
        inDialog("删除语音歌单", "voice-actions-dialog").performClick()
        inDialog("删除语音歌单", "voice-playlist-delete-dialog").performClick()
        compose.waitUntil(5000) { runtime.store.state.value.playlists.none { it.id == created.id } }
        assertTrue(runtime.store.audio(runtime.store.track(voice.id)).isFile)

        row(voice.id).performClick()
        compose.waitUntil(15000) { runtime.playback.value.trackId == voice.id && runtime.playback.value.playing }
        shot("playing")
        row(voice.id).performTouchInput { longClick() }
        inDialog("删除收藏", "voice-actions-dialog").performClick()
        inDialog("取消", "voice-delete-dialog").performClick()
        assertTrue(runtime.store.state.value.tracks.any { it.id == voice.id })
        row(voice.id).performTouchInput { longClick() }
        inDialog("删除收藏", "voice-actions-dialog").performClick()
        inDialog("删除收藏", "voice-delete-dialog").performClick()
        compose.waitUntil(15000) { runtime.store.state.value.tracks.none { it.id == voice.id } && voice.id !in runtime.playback.value.queue }
        assertFalse(runtime.store.audio(voice).exists())
        assertArrayEquals(originalBytes, original.readBytes())
        assertArrayEquals(originalBytes, downloaded.readBytes())
        val reopened = MusicRepository(runtime.store.root)
        assertNull(reopened.loadError)
        assertTrue(reopened.state.value.tracks.none { it.id == voice.id })
    }

    @Test fun narrowLargeFontKeepsScrollableTabsVoiceActionsAndBothStarThemes() {
        val (voice, _) = voice("一条很长但仍可管理的合成语音收藏名称")
        val emptyGroup = group("空白语音歌单")
        val group = group("属于晚安和白天的长名称语音歌单")
        runtime.store.moveVoice(voice.id, group.id, voice.revision)
        val light = mutableStateOf(false)
        val height = mutableStateOf(640.dp)
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 1.6f), LocalMusicLight provides light.value) {
                MaterialTheme(colorScheme = if (light.value) lightColorScheme(primary = MusicMint, onSurface = MusicInk, surface = MusicNight)
                    else darkColorScheme(primary = MusicMint, onSurface = MusicInk, surface = MusicNight)) {
                    MusicLibraryBackdrop(Modifier.width(320.dp).height(height.value).testTag("voice-narrow-panel")) {
                        Column(Modifier.fillMaxSize().padding(horizontal = 18.dp)) {
                            MusicLibraryTabs(VOICE_FAVORITES_TAB, rememberScrollState()) { }
                            VoiceFavoritesPanel(runtime, "", false, {}, Modifier.weight(1f))
                        }
                    }
                }
            }
        }
        compose.onNodeWithTag("voice-narrow-panel").assertWidthIsEqualTo(320.dp)
        compose.onNodeWithText(VOICE_FAVORITES_TAB).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("voice-favorites-list").performScrollToNode(hasTestTag("voice-favorite-${voice.id}"))
        compose.onNodeWithContentDescription("${voice.title}的语音操作").assertIsDisplayed().performClick()
        inDialog("移动到语音歌单", "voice-actions-dialog").assertIsDisplayed()
        shot("galaxy-320-font160-menu")
        inDialog("完成", "voice-actions-dialog").performClick()
        compose.runOnIdle { light.value = true }
        row(voice.id).assertIsDisplayed()
        compose.onNodeWithText(VOICE_FAVORITES_TAB).assertIsDisplayed()
        shot("mist-320-font160")
        compose.runOnIdle { height.value = 420.dp }
        compose.onNodeWithTag("voice-narrow-panel").assertHeightIsEqualTo(420.dp)
        compose.onNodeWithTag("voice-playlist-${emptyGroup.id}").performScrollTo().performClick()
        compose.onNodeWithTag("voice-favorites-empty").assertExists()
        compose.onNodeWithText("在聊天语音条的菜单中选择「收藏」。", substring = true).assertExists()
        compose.onNodeWithTag("voice-favorites-empty-create").performScrollTo().assertIsDisplayed()
        shot("mist-320x420-font160-empty-scrolled")
        compose.onNodeWithTag("voice-favorites-empty-create").performClick()
        compose.onNodeWithTag("voice-name-input").assertIsDisplayed()
        compose.onNodeWithText("取消").assertIsDisplayed().performClick()
        compose.onNodeWithTag("voice-favorites-empty-create").assertIsDisplayed()
    }

}
