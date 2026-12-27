package me.rerere.rikkahub.di

import android.content.Context
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.OrbisCompactionRepository
import me.rerere.rikkahub.data.repository.FavoriteRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.data.repository.GenMediaRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.orbis.memory.OrbisMemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.orbis.workspace.activeWorkspaceDnsServers
import me.rerere.workspace.ProotShellRunner
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceBindMount
import me.rerere.workspace.WorkspaceManager
import org.koin.dsl.module
import java.io.File

val repositoryModule = module {
    single {
        val observationSettings = get<me.rerere.rikkahub.data.datastore.SettingsStore>()
        val observationContext = get<Context>()
        ConversationRepository(get(), get(), get(), get(), get(), get(),
            me.rerere.rikkahub.data.orbis.voice.OrbisVoiceCallRepository(get<Context>()),
            onMessagesDeleted = { count ->
                if (observationSettings.settingsFlow.value.aiGlobalObservation)
                    me.rerere.rikkahub.data.orbis.observation.ObservationMeter(observationContext).delete(count)
            },
            onConversationDeleted = { assistantId, conversationId ->
                me.rerere.rikkahub.data.orbis.body.OrbisBody.pruneConversationIfExists(
                    observationContext,
                    assistantId.toString(),
                    conversationId.toString(),
                )
            },
            onMessageIdsDeleted = { assistantId, deletedIds ->
                val messageNodeDao = get<me.rerere.rikkahub.data.db.dao.MessageNodeDAO>()
                val compactionDao = get<me.rerere.rikkahub.data.db.AppDatabase>().orbisCompactionDao()
                me.rerere.rikkahub.data.orbis.theme.pruneOrphanedBubbleNotes(
                    context = observationContext,
                    assistantId = assistantId.toString(),
                    candidateMessageIds = deletedIds,
                    isStillReferenced = { msgId ->
                        val needle = me.rerere.rikkahub.utils.JsonInstant.encodeToString(msgId)
                        messageNodeDao.hasFileReference(needle) || compactionDao.hasMessageReference(needle)
                    },
                )
            })
    }

    single { OrbisCompactionRepository(get(), get()) }

    single { OrbisMemoryRepository(get()) }

    single {
        FolderRepository(get(), get())
    }

    single {
        MemoryRepository(get())
    }

    single {
        GenMediaRepository(get())
    }

    single {
        FilesRepository(get())
    }

    single {
        FavoriteRepository(get())
    }

    single {
        val context: Context = get()
        WorkspaceManager(
            baseDir = File(context.filesDir, "workspaces"),
            shellRunner = ProotShellRunner(
                nativeLibraryDir = File(context.applicationInfo.nativeLibraryDir),
                nameserversProvider = { context.activeWorkspaceDnsServers() },
            ),
            // 同一份挂载表既用于 PRoot 的 -b 参数, 也用于文件工具的路径解析, 避免两处漂移
            bindMounts = listOf(
                WorkspaceBindMount(
                    source = File(context.filesDir, FileFolders.SKILLS).apply { mkdirs() },
                    target = "/skills",
                ),
                WorkspaceBindMount(
                    source = File(context.filesDir, FileFolders.TOOL_OUTPUTS).apply { mkdirs() },
                    target = "/tool_outputs",
                ),
                WorkspaceBindMount(
                    source = File(context.filesDir, FileFolders.UPLOAD).apply { mkdirs() },
                    target = "/upload",
                ),
            ),
        )
    }

    single {
        val context: Context = get()
        RootfsInstaller(
            manager = get(),
            nameserversProvider = { context.activeWorkspaceDnsServers() },
        )
    }

    single {
        WorkspaceRepository(get(), get(), get(), get())
    }

    single {
        FilesManager(get(), get(), get(), get())
    }

    single {
        SkillManager(get(), get())
    }
}
