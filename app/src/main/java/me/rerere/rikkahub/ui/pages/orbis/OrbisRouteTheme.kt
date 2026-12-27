package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.runtime.Composable
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.context.LocalSettings

/** Explicit route ownership wins; a deleted owner never borrows another assistant's artwork. */
internal fun orbisRouteThemeOwner(route: Screen, settings: Settings): String? {
    val owner = when (route) {
        is Screen.AssistantDetail -> route.id
        is Screen.OrbisAssistantProfile -> route.id
        is Screen.OrbisAssistantTools -> route.id
        is Screen.AssistantBasic -> route.id
        is Screen.AssistantPrompt -> route.id
        is Screen.AssistantMemory -> route.id
        is Screen.AssistantRequest -> route.id
        is Screen.AssistantMcp -> route.id
        is Screen.AssistantLocalTool -> route.id
        is Screen.AssistantInjections -> route.id
        is Screen.OrbisConversationTools -> route.assistantId
        is Screen.OrbisConversationMcpSettings -> route.assistantId
        is Screen.OrbisToolTarget -> route.assistantId ?: settings.assistantId.toString()
        is Screen.OrbisSettingTarget -> route.ownerAssistantId ?: settings.assistantId.toString()
        is Screen.OrbisAppearance -> route.assistantId ?: settings.assistantId.toString()
        is Screen.OrbisCapabilityAtlas -> route.ownerAssistantId ?: settings.assistantId.toString()
        is Screen.OrbisWebShortcuts -> route.assistantId
        is Screen.ImageWorkshop -> route.assistantId ?: settings.assistantId.toString()
        else -> settings.assistantId.toString()
    }
    return owner.takeIf { !settings.init && settings.assistants.count { it.id.toString() == owner } == 1 }
}

/** Navigation destinations share the active assistant's opt-in interface design. Chat owns its provider. */
@Composable internal fun OrbisRouteTheme(route: Screen, content: @Composable () -> Unit) {
    val owner = orbisRouteThemeOwner(route, LocalSettings.current)
    if (owner == null) OrbisInterfaceTheme(content)
    else AssistantThemeProvider(owner) { OrbisInterfaceTheme(content) }
}
