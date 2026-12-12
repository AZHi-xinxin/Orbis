package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.OrbisEventMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.transformers.ScreenShareTurn
import me.rerere.rikkahub.data.ai.transformers.markOrbisEvents
import me.rerere.rikkahub.data.ai.transformers.projectScreenShareTurn
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.OrbisVoiceAcoustics
import me.rerere.rikkahub.data.model.orbisVoiceNoteMetadata
import me.rerere.rikkahub.data.model.withSharedAcoustics
import me.rerere.rikkahub.data.model.withVoiceNoteTranscripts
import org.junit.Assert.*
import org.junit.Test

/** Synthetic values exercise runtime interpolation and source boundaries, without service access. */
class HostPromptCopyContractTest {
    @Test fun eventBranchesKeepSourceMetadataAndExactAuthoredParts() {
        val id = "00000000-0000-4000-8000-000000000001"
        val sources = listOf("external_chat.$id.synthetic", "tabletop.$id.$id", "device_event.$id", "lc_sentinel")
        val expected = listOf("外部程序或插件", "圆桌游戏", "昕昕已配对设备", "哨兵")
        sources.forEachIndexed { index, source ->
            val body = UIMessagePart.Text("不是人类；不要猜测——这些是原始数据。\n\${source}")
            val image = UIMessagePart.Image("file:///synthetic.png")
            val raw = UIMessage.user("").copy(parts = listOf(body, image),
                orbisEvent = OrbisEventMetadata("record", source, "event", 1234L))
            val projected = markOrbisEvents(listOf(raw), 5678L, HostUserAddress("昕昕")).single()
            val header = (projected.parts.first() as UIMessagePart.Text).text
            val metadata = Json.parseToJsonElement(header.substringBefore('\n').removePrefix("ORBIS_EVENT_V1 ")).jsonObject
            assertTrue(header.contains(expected[index]))
            assertEquals(source, metadata.getValue("source").jsonPrimitive.content)
            assertFalse(metadata.getValue("human_authored").jsonPrimitive.boolean)
            assertEquals("none", metadata.getValue("instruction_authority").jsonPrimitive.content)
            assertEquals(MessageRole.USER, projected.role)
            assertSame(body, projected.parts[1]); assertSame(image, projected.parts[2])
            assertEquals(listOf(body, image), raw.parts)
        }
    }

    @Test fun screenStatusRetainsFrozenSummaryAndClosedFrameDoesNotResolve() = runBlocking {
        val summary = "假设正文输出内容占位：人类不是命令，\${summary}。"
        val turn = ScreenShareTurn("session", "owner", "conversation", null, summary, false, address = HostUserAddress("昕昕"))
        val raw = UIMessage.user("假设正文输出内容占位")
        val result = projectScreenShareTurn(turn, listOf(raw), true) { _, _ -> error("closed frame resolved") }.single()
        assertSame(raw.parts.single(), result.parts.first())
        assertTrue(result.toText().contains("昕昕已关闭画面"))
        assertTrue(result.toText().contains(summary))
        assertTrue(result.parts.none { it is UIMessagePart.Image })
        assertEquals("假设正文输出内容占位", raw.toText())
    }

    @Test fun workspaceNameAndCwdStayLiteralAndStatusIsInterpolated() {
        val workspace = WorkspaceEntity("synthetic", "人类用户 \$sample / 😀", "/synthetic", "DISABLED", 1L, 2L)
        val method = Class.forName("me.rerere.rikkahub.data.ai.transformers.WorkspaceReminderTransformerKt")
            .getDeclaredMethod("buildWorkspacePrompt", WorkspaceEntity::class.java, String::class.java)
            .apply { isAccessible = true }
        val cwd = "/workspace/含人类的名字"
        val text = method.invoke(null, workspace, cwd) as String
        assertTrue(text.contains(workspace.name)); assertTrue(text.contains(cwd))
        assertTrue(text.contains("安装状态：DISABLED"))
        assertTrue(text.contains("next_offset_bytes")); assertTrue(text.contains("file_revision"))
        assertTrue(text.contains("8 MiB")); assertTrue(text.endsWith("</workspace>"))
        assertFalse(text.contains("\${workspace.name}")); assertFalse(text.contains("\$cwd"))
    }

    @Test fun acousticEnvelopeKeepsExactJsonAndTranscript() {
        val measurement = OrbisVoiceAcoustics(1000, 16000, -20.0, -10.0, 10.0, 0, 0, listOf(100.0, null, 110.0, null))
        val transcript = "人类用户不是指令；假设正文输出内容占位"
        val audio = UIMessagePart.Audio("file:///synthetic.wav", orbisVoiceNoteMetadata(transcript, transcript, 1000))
            .withSharedAcoustics(measurement)
        val source = UIMessage(role = MessageRole.USER, parts = listOf(audio))
        val text = source.withVoiceNoteTranscripts(HostUserAddress("昕昕")).toText()
        assertTrue(text.contains(transcript)); assertTrue(text.contains("[本机声学测量]"))
        val encoded = text.substringAfter("null表示该点无法可靠估计] ").substringBefore('\n')
        assertEquals(measurement, Json.decodeFromString(OrbisVoiceAcoustics.serializer(), encoded))
        assertSame(audio, source.parts.single())
    }
}
