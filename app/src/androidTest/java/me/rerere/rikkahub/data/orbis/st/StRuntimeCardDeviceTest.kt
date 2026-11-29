package me.rerere.rikkahub.data.orbis.st

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.pages.extensions.workspace.StRuntimeCard
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlin.uuid.Uuid

class StRuntimeCardDeviceTest {
    @get:Rule val compose = createShellComposeRule()

    @Test fun fixedFailureStageIsVisibleAndUnknownStageNeverAppears() {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(inst is IsolatedGenerationLoopRunner)
        val context = inst.targetContext
        check(context.packageName == "org.orbis.agent.bodylab")
        val root = "st-stage-fixture-${Uuid.random()}"
        val host = StRuntimeHost.get(context)
        val publish = StRuntimeHost::class.java.getDeclaredMethod("publish", String::class.java, StRuntimeState::class.java)
            .apply { isAccessible = true }
        host.setEnabled(root, false)
        try {
            publish.invoke(host, root, StRuntimeState("failed", "st_start_failed", failureStage = "load_config"))
            compose.setContent { MaterialTheme {
                StRuntimeCard(WorkspaceEntity(root, "Synthetic workspace", root, "READY", 0L, 0L))
            } }
            compose.onNodeWithText("未正常运行 · st_start_failed").assertIsDisplayed()
            compose.onNodeWithText("读取或校验私有配置时失败", substring = true).assertIsDisplayed()
            compose.waitForIdle()
            val bitmap = checkNotNull(inst.uiAutomation.takeScreenshot())
            try { File(context.cacheDir, "st-stage-ui.png").outputStream().use {
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            } } finally { bitmap.recycle() }

            publish.invoke(host, root, StRuntimeState("failed", "st_start_failed", failureStage = "synthetic-private-secret"))
            compose.onNodeWithText("synthetic-private-secret", substring = true).assertDoesNotExist()
            compose.onNodeWithText("读取或校验私有配置时失败", substring = true).assertDoesNotExist()
            publish.invoke(host, root, StRuntimeState("ready", gatewayPort = 18861, mcpPort = 18862, failureStage = "load_config"))
            compose.onNodeWithText("正在运行 · 本地健康检查通过").assertIsDisplayed()
            compose.onNodeWithText("读取或校验私有配置时失败", substring = true).assertDoesNotExist()
            assertNull(host.saved(root).spec)
            assertFalse(host.hasRuns())
        } finally {
            host.setEnabled(root, false)
            File(context.noBackupFilesDir, "st-host/$root.json").delete()
        }
    }

    @Test fun firstStartExplainsRegistrationInsteadOfSendingHumanToDisabledButton() {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(inst is IsolatedGenerationLoopRunner)
        val context = inst.targetContext
        check(context.packageName.endsWith(".bodylab"))
        val root = "st-card-fixture-${Uuid.random()}"
        val host = StRuntimeHost.get(context)
        host.setEnabled(root, false)
        try {
            compose.setContent { MaterialTheme {
                StRuntimeCard(WorkspaceEntity(root, "Synthetic workspace", root, "READY", 0L, 0L))
            } }
            compose.onNodeWithText("等待 AI 登记实例").assertIsDisplayed()
            compose.onNodeWithText("启动已配置实例").assertIsNotEnabled()
            compose.onNode(isToggleable()).performClick()
            compose.waitUntil(5000) { host.enabled(root) }
            compose.onNodeWithText("开关已开启。回原聊天另发一条新消息", substring = true).assertIsDisplayed()
            compose.onNodeWithText("启动已配置实例").assertIsNotEnabled()
            assertNull(host.saved(root).spec)
            assertFalse(host.current(root).active)
        } finally {
            host.setEnabled(root, false)
            File(context.noBackupFilesDir, "st-host/$root.json").delete()
        }
    }
}
