package me.rerere.rikkahub.di

import kotlinx.serialization.json.Json
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.tools.local.LocalTools
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.orbis.cloudtools.CloudToolCredentialStore
import me.rerere.rikkahub.data.orbis.cloudtools.CloudCredentialSource
import me.rerere.rikkahub.data.orbis.cloudtools.CloudToolsEngine
import me.rerere.rikkahub.data.orbis.cloudtools.OkHttpCloudToolHttp
import me.rerere.rikkahub.data.orbis.cloudtools.SettingsCloudAssistantAccess
import me.rerere.rikkahub.data.orbis.cloudtools.CloudWriteReceipts
import me.rerere.rikkahub.data.orbis.cloudtools.AndroidCloudReceiptPersistence
import me.rerere.rikkahub.data.orbis.cloudtools.ManagedCloudOutputStore
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.service.ChatNotificationManager
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.OrbisFloatingChatTracker
import me.rerere.rikkahub.ui.floating.OrbisFloatingChatWindows
import me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceTerminalSessionManager
import me.rerere.rikkahub.utils.EmojiData
import me.rerere.rikkahub.utils.EmojiUtils
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.SoundEffectPlayer
import me.rerere.rikkahub.utils.UpdateChecker
import me.rerere.rikkahub.web.WebServerManager
import me.rerere.tts.provider.TTSManager
import org.koin.dsl.module

val appModule = module {
    single<Json> { JsonInstant }

    single {
        AppEventBus()
    }

    single {
        LocalTools(get(), get(), get(), get())
    }

    single {
        UpdateChecker(
            client = get(),
            appScope = get(),
        )
    }

    single {
        AppScope()
    }

    single<EmojiData> {
        EmojiUtils.loadEmoji(get())
    }

    single {
        TTSManager(get())
    }

    single {
        SoundEffectPlayer(get())
    }

    single {
        WorkspaceTerminalSessionManager(get(), get())
    }

    // 生成通知与业务解耦：ChatService 只发事件，通知由这里消费；
    // createdAtStart 保证进程启动即订阅，否则后台生成的事件会因无订阅者而丢失
    single(createdAtStart = true) {
        ChatNotificationManager(
            context = get(),
            appScope = get(),
            eventBus = get(),
            settingsStore = get(),
        )
    }

    single(createdAtStart = true) {
        OrbisFloatingChatTracker(
            appScope = get(),
            lazyChatService = inject<ChatService>(),
            settingsStore = get(),
        )
    }

    single(createdAtStart = true) {
        OrbisFloatingChatWindows(
            context = get(),
            appScope = get(),
            tracker = get(),
            settingsStore = get(),
            lazyChatService = inject<ChatService>(),
        )
    }

    single {
        CloudToolCredentialStore(get<android.content.Context>(), get<AppScope>())
    }

    single {
        val credentials = get<CloudToolCredentialStore>()
        CloudToolsEngine(
            credentials = CloudCredentialSource { credentials.readCredential() },
            http = OkHttpCloudToolHttp(),
            assistants = SettingsCloudAssistantAccess(get()),
            receipts = CloudWriteReceipts(AndroidCloudReceiptPersistence(get())),
            outputStore = ManagedCloudOutputStore(get()),
        )
    }

    single {
        ChatToolFactory(
            json = get(),
            memoryRepository = get(),
            conversationRepository = get(),
            localTools = get(),
            mcpManager = get(),
            skillManager = get(),
            workspaceRepository = get(),
            context = get(),
            cloudTools = get(),
            settingsStore = get(),
            orbisMemoryRepository = get(),
        )
    }

    single {
        ChatService(
            context = get(),
            appScope = get(),
            appEventBus = get(),
            settingsStore = get(),
            conversationRepo = get(),
            memoryRepository = get(),
            generationLoop = get(),
            translationHandler = get(),
            templateTransformer = get(),
            providerManager = get(),
            chatToolFactory = get(),
            mcpManager = get(),
            filesManager = get(),
            workspaceRepository = get(),
            folderRepository = get(),
            compactionRepository = get(),
            httpClient = get(),
            bodyStatus = get(),
        )
    }

    single {
        WebServerManager(
            context = get(),
            appScope = get(),
            chatService = get(),
            conversationRepo = get(),
            folderRepo = get(),
            settingsStore = get(),
            filesManager = get()
        )
    }
}
