package me.rerere.rikkahub.ui.components.message

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class OrbisProcessLongPressWiringTest {

    private fun readSource(relative: String): String = listOf(
        File("src/main/java/$relative"),
        File("app/src/main/java/$relative"),
    ).first { it.isFile }.readText().replace("\r\n", "\n")

    @Test
    fun compactProcessStripAndChainOfThoughtForwardLongPressToMessageMenu() {
        val strip = readSource("me/rerere/rikkahub/ui/components/message/OrbisCompactProcessStrip.kt")
        assertTrue(strip.contains("onLongClick: (() -> Unit)? = null"))
        assertTrue(strip.contains("Modifier.combinedClickable("))
        assertTrue(strip.contains("onStepLongClick = onLongClick"))

        val cot = readSource("me/rerere/rikkahub/ui/components/ui/ChainOfThought.kt")
        assertTrue(cot.contains("onStepLongClick: (() -> Unit)? = null"))
        assertTrue(cot.contains("ChainOfThoughtScopeImpl(onStepLongClick)"))
        assertTrue(cot.contains("onLongClick.invoke()"))

        val chatMessage = readSource("me/rerere/rikkahub/ui/components/message/ChatMessage.kt")
        assertTrue(chatMessage.contains("onLongClick = openLongPressMenu"))
        assertTrue(chatMessage.contains("onLongClick = onMessageLongClick"))
        assertTrue(chatMessage.contains("onStepLongClick = onMessageLongClick"))

        val voiceRows = readSource("me/rerere/rikkahub/ui/components/message/OrbisVoiceNoteBubble.kt")
        assertTrue(voiceRows.contains("onLongClick = onBubbleLongClick"))

        val menu = readSource("me/rerere/rikkahub/ui/components/message/OrbisLongPressMessageMenu.kt")
        assertTrue(menu.contains("\"工具调用消息\""))
        assertTrue(menu.contains("\"思考过程消息\""))
        assertTrue(menu.contains("if (hasTextContent) {\n            add(LongPressGridAction(\"select_copy\""))
        assertTrue(menu.contains("if (hasTextContent) {\n                            PrimaryMenuButton(\n                                label = stringResource(R.string.copy)"))
        assertTrue(menu.contains("if (hasTextContent || isSpeaking)"))

        val routeActivity = readSource("me/rerere/rikkahub/RouteActivity.kt")
        assertTrue(routeActivity.contains("OrbisActiveCompanionAlarmBanner("))
        assertTrue(routeActivity.contains(".zIndex(40f)"))
    }
}
