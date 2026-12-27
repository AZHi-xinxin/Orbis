package me.rerere.rikkahub.ui.pages.orbis

import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.chatgpt.ChatGptPlanAccount
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsReadProtection
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.newlyAddedChatGptPlanAccountIds
import me.rerere.rikkahub.data.model.Assistant
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class OrbisChatGptPlanEntryTest {

    private fun account(
        id: String,
        email: String = "same@example.test",
        signedIn: Boolean = false,
        verificationPending: Boolean = false,
        removable: Boolean = !signedIn && !verificationPending,
    ) = ChatGptPlanAccount(
        id = id,
        label = "$email · ${id.take(8)}",
        signedIn = signedIn,
        planEnabled = signedIn,
        welcomeSeen = false,
        verificationPending = verificationPending,
        removable = removable,
    )

    @Test
    fun sameEmailMultipleCardsEvaluateStrictlyByFullRegistrationIdAndShowCardNumberInConfirm() {
        val idA = "12345678-0000-4000-8000-000000000001"
        val idB = "12345678-0000-4000-8000-000000000002" // Same email & same 8-char prefix
        val modelA = Model(id = Uuid.random(), modelId = "gpt-5", displayName = "GPT-5 A")
        val providerA = ProviderSetting.OpenAI(
            name = "ChatGPT 套餐 · same@example.test · 12345678 (A)",
            chatGptAccountId = idA,
            models = listOf(modelA),
        )
        val assistantUsingA = Assistant(id = Uuid.random(), name = "星海助手", chatModelId = modelA.id)
        val settings = Settings(
            init = false,
            chatModelId = Uuid.random(),
            providers = listOf(providerA),
            assistants = listOf(assistantUsingA),
        )

        // Card A has live references -> blocked with exact provider & assistant names.
        val decisionA = evaluateChatGptPlanRegistrationRemoval(settings, account(idA))
        assertTrue(decisionA is ChatGptPlanRemovalDecision.BlockedInUse)
        val blockedA = decisionA as ChatGptPlanRemovalDecision.BlockedInUse
        assertEquals(listOf("ChatGPT 套餐 · same@example.test · 12345678 (A)"), blockedA.usage.providerNames)
        assertEquals(listOf("星海助手"), blockedA.usage.assistantNames)
        assertTrue(blockedA.message.contains("先将正在使用的助手切换到其他模型"))
        assertTrue(blockedA.message.contains("系统设置 → 模型与连接 → 自定义连接与模型"))
        assertTrue(blockedA.message.contains("处理或删除旧连接"))

        // Card B shares both email and 8-char prefix, but has NO references by full ID -> ready to confirm.
        val decisionB = evaluateChatGptPlanRegistrationRemoval(settings, account(idB))
        assertTrue(decisionB is ChatGptPlanRemovalDecision.ReadyToConfirm)
        val confirmB = decisionB as ChatGptPlanRemovalDecision.ReadyToConfirm
        assertTrue(confirmB.title.contains("same@example.test · 12345678"))
        assertTrue(confirmB.message.contains("卡片编号：same@example.test · 12345678"))
        assertTrue(confirmB.message.contains("完整登记 ID：$idB"))
        assertTrue(confirmB.message.contains("其他授权登记、模型连接、角色和聊天记录都会完整保留"))
    }

    @Test
    fun stillReferencedDetectsDirectProviderModelOverwriteInheritedGlobalAssistantAndBackgroundWake() {
        val targetId = "aaaaaaaa-1111-4000-8000-000000000001"
        val directModel = Model(id = Uuid.random(), modelId = "gpt-5", displayName = "GPT-5")
        val overwriteModel = Model(
            id = Uuid.random(),
            modelId = "gpt-5-mini",
            displayName = "覆盖模型",
            providerOverwrite = ProviderSetting.OpenAI(
                name = "覆盖连接",
                chatGptAccountId = targetId,
            ),
        )
        val directProvider = ProviderSetting.OpenAI(
            name = "ChatGPT 套餐 · 旧卡",
            chatGptAccountId = targetId,
            models = listOf(directModel),
        )
        val otherProvider = ProviderSetting.OpenAI(
            name = "普通中转",
            models = listOf(overwriteModel),
        )
        val assistantInherited = Assistant(id = Uuid.random(), name = "默认窗助手", chatModelId = null)
        val assistantBgWake = Assistant(
            id = Uuid.random(),
            name = "哨兵助手",
            chatModelId = Uuid.random(),
            orbisBackgroundWakeModelId = overwriteModel.id,
        )
        val unrelatedAssistant = Assistant(id = Uuid.random(), name = "无关助手", chatModelId = Uuid.random())

        val settings = Settings(
            init = false,
            chatModelId = directModel.id,
            fastModelId = overwriteModel.id,
            providers = listOf(directProvider, otherProvider),
            assistants = listOf(assistantInherited, assistantBgWake, unrelatedAssistant),
        )

        val usage = findChatGptPlanRegistrationUsage(settings, targetId)
        assertTrue(usage.hasReferences)
        assertEquals(listOf("ChatGPT 套餐 · 旧卡", "普通中转 / 覆盖模型"), usage.providerNames)
        assertEquals(listOf("默认窗助手（跟随全局默认）", "哨兵助手（后台唤醒模型）"), usage.assistantNames)
        assertFalse(usage.assistantNames.any { it.contains("无关助手") })
        assertTrue("全局默认聊天模型" in usage.globalSlotLabels)
        assertTrue("快速/辅助模型" in usage.globalSlotLabels)
    }

    @Test
    fun activeSignedInPendingVerificationAndUninitializedSettingsBlockRemoval() {
        val targetId = "cccccccc-2222-4000-8000-000000000001"
        val readySettings = Settings(init = false, providers = emptyList(), assistants = emptyList())

        // Uninitialized settings -> fail closed.
        val uninitDecision = evaluateChatGptPlanRegistrationRemoval(
            settings = Settings(init = true),
            account = account(targetId),
        )
        assertTrue(uninitDecision is ChatGptPlanRemovalDecision.BlockedNotReady)

        // Signed-in card -> blocked.
        val signedInDecision = evaluateChatGptPlanRegistrationRemoval(
            settings = readySettings,
            account = account(targetId, signedIn = true),
        )
        assertTrue(signedInDecision is ChatGptPlanRemovalDecision.BlockedActive)

        // Pending-verification card -> blocked.
        val pendingDecision = evaluateChatGptPlanRegistrationRemoval(
            settings = readySettings,
            account = account(targetId, signedIn = false, verificationPending = true),
        )
        assertTrue(pendingDecision is ChatGptPlanRemovalDecision.BlockedActive)
    }

    @Test
    fun cancelRemovalKeepsRegistrationAndSettingsUnchangedAndReauthDuringConfirmBlocksCommit() {
        val targetId = "dddddddd-3333-4000-8000-000000000001"
        val siblingId = "eeeeeeee-4444-4000-8000-000000000002"
        val settings = Settings(init = false, providers = emptyList(), assistants = emptyList())
        val registrations = linkedMapOf(
            targetId to account(targetId, signedIn = false),
            siblingId to account(siblingId, signedIn = true),
        )

        // 1. Open confirm dialog -> ReadyToConfirm; user cancels -> nothing removed.
        val initialDecision = evaluateChatGptPlanRegistrationRemoval(settings, registrations.getValue(targetId))
        assertTrue(initialDecision is ChatGptPlanRemovalDecision.ReadyToConfirm)
        // Cancel path does not mutate storage.
        assertEquals(setOf(targetId, siblingId), registrations.keys)

        // 2. While confirmation dialog is open, target card is re-authorized -> re-evaluation blocks removal.
        registrations[targetId] = account(targetId, signedIn = true)
        val afterReauth = evaluateChatGptPlanRegistrationRemoval(settings, registrations.getValue(targetId))
        assertTrue(afterReauth is ChatGptPlanRemovalDecision.BlockedActive)
        assertEquals(setOf(targetId, siblingId), registrations.keys)
    }

    @Test
    fun providerOverwriteAttributesAssistantsAndGlobalSlotsStrictlyToEffectiveProviderAndIncludesTranslateSlot() {
        val idA = "12345678-0000-4000-8000-000000000001"
        val idB = "12345678-0000-4000-8000-000000000002"
        val modelDirect = Model(id = Uuid.random(), modelId = "gpt-5-direct", displayName = "直连模型")
        val modelOverwritten = Model(
            id = Uuid.random(),
            modelId = "gpt-5-over",
            displayName = "覆盖模型",
            providerOverwrite = ProviderSetting.OpenAI(name = "Override B", chatGptAccountId = idB),
        )
        val parentA = ProviderSetting.OpenAI(
            name = "Parent A",
            chatGptAccountId = idA,
            models = listOf(modelOverwritten),
        )
        val assistantUsingOverwritten = Assistant(
            id = Uuid.random(),
            name = "覆盖助手",
            chatModelId = modelOverwritten.id,
        )
        val settingsOver = Settings(
            init = false,
            chatModelId = modelOverwritten.id,
            translateModeId = modelOverwritten.id,
            providers = listOf(parentA),
            assistants = listOf(assistantUsingOverwritten),
        )

        // Parent A is STILL blocked structurally (providerNames = ["Parent A"]),
        // but assistant & global slots are NOT falsely listed under A because effective provider is B.
        val usageA = findChatGptPlanRegistrationUsage(settingsOver, idA)
        assertTrue(usageA.hasReferences)
        assertEquals(listOf("Parent A"), usageA.providerNames)
        assertTrue(usageA.assistantNames.isEmpty())
        assertTrue(usageA.globalSlotLabels.isEmpty())

        // Override B owns the effective route: lists provider override, assistant, chatModelId, AND translateModeId.
        val usageB = findChatGptPlanRegistrationUsage(settingsOver, idB)
        assertTrue(usageB.hasReferences)
        assertEquals(listOf("Parent A / 覆盖模型"), usageB.providerNames)
        assertEquals(listOf("覆盖助手"), usageB.assistantNames)
        assertTrue("全局默认聊天模型" in usageB.globalSlotLabels)
        assertTrue("翻译模型" in usageB.globalSlotLabels)

        // Pure translation-only global slot on direct provider A is listed and blocks removal.
        val settingsTranslateOnly = Settings(
            init = false,
            chatModelId = Uuid.random(),
            translateModeId = modelDirect.id,
            providers = listOf(ProviderSetting.OpenAI(name = "Direct A", chatGptAccountId = idA, models = listOf(modelDirect))),
            assistants = emptyList(),
        )
        val translateUsage = findChatGptPlanRegistrationUsage(settingsTranslateOnly, idA)
        assertTrue(translateUsage.hasReferences)
        assertEquals(listOf("Direct A"), translateUsage.providerNames)
        assertEquals(listOf("翻译模型"), translateUsage.globalSlotLabels)
        val decision = evaluateChatGptPlanRegistrationRemoval(settingsTranslateOnly, account(idA))
        assertTrue(decision is ChatGptPlanRemovalDecision.BlockedInUse)
        val blocked = decision as ChatGptPlanRemovalDecision.BlockedInUse
        assertTrue(blocked.message.contains("翻译模型"))
        assertTrue(blocked.message.contains(CHATGPT_PLAN_PROVIDER_SETTINGS_PATH))
        assertFalse(blocked.message.contains("设置 → 模型服务"))
    }

    @Test
    fun serializedSettingsWriteLockPreventsBothForwardAndReverseDanglingReferences() = runBlocking {
        val idA = "12345678-0000-4000-8000-000000000001"
        val idB = "12345678-0000-4000-8000-000000000002"
        val modelA = Model(id = Uuid.random(), modelId = "gpt-5", displayName = "M")
        val providerA = ProviderSetting.OpenAI(name = "Parent A", chatGptAccountId = idA, models = listOf(modelA))
        val start = Settings(init = false, providers = emptyList(), assistants = emptyList(), readRevision = 1)

        // 1. Forward race (settings update committed to disk but NOT yet published to UI StateFlow):
        //    withWriteLock MUST wait for update+publish, then see the committed reference and block removal!
        val protection = SettingsReadProtection()
        val ui = MutableStateFlow(protection.protect(flowOf(start)).first())
        val committed = CompletableDeferred<Unit>()
        val publishNow = CompletableDeferred<Unit>()
        var disk = start
        val vault = linkedSetOf(idA, idB)

        val saveJob = async {
            protection.update(
                transform = { it.copy(providers = listOf(providerA)) },
                transaction = { fn ->
                    disk = fn(disk).copy(readRevision = 2)
                    committed.complete(Unit)
                    publishNow.await()
                    disk
                },
                publish = { ui.value = it },
            )
        }
        committed.await()
        assertFalse(findChatGptPlanRegistrationUsage(ui.value, idA).hasReferences)
        assertTrue(findChatGptPlanRegistrationUsage(disk, idA).hasReferences)

        val removeJob = async {
            runCatching {
                protection.withWriteLock { latest ->
                    val liveUsage = findChatGptPlanRegistrationUsage(latest, idA)
                    if (liveUsage.hasReferences) throw ChatGptPlanRegistrationInUseException(liveUsage)
                    vault.remove(idA)
                }
            }
        }
        publishNow.complete(Unit)
        assertTrue(saveJob.await())
        val removeResult = removeJob.await()
        assertTrue(removeResult.exceptionOrNull() is ChatGptPlanRegistrationInUseException)
        assertTrue(idA in vault)
        assertTrue(idB in vault)

        // 2. Reverse race: registration A removed first -> concurrent provider upsert MUST reject with siwc_registration_missing.
        val reverseProtection = SettingsReadProtection()
        reverseProtection.protect(flowOf(start)).first()
        val reverseVault = linkedSetOf(idA, idB)
        reverseProtection.withWriteLock { latest ->
            assertFalse(findChatGptPlanRegistrationUsage(latest, idA).hasReferences)
            reverseVault.remove(idA)
        }
        val reverseErr = runCatching {
            reverseProtection.update(
                transform = { current ->
                    upsertChatGptPlanProvider(current, account(idA), listOf(modelA)) { it in reverseVault }
                },
                transaction = { fn -> fn(start).copy(readRevision = 2) },
                publish = {},
            )
        }.exceptionOrNull()
        assertEquals("siwc_registration_missing", reverseErr?.message)

        // 3. newlyAddedChatGptPlanAccountIds detects both direct provider and model overwrite additions.
        val addedDirect = newlyAddedChatGptPlanAccountIds(start, start.copy(providers = listOf(providerA)))
        assertEquals(setOf(idA), addedDirect)
        val withOverwrite = start.copy(
            providers = listOf(
                ProviderSetting.OpenAI(
                    name = "Plain",
                    models = listOf(modelA.copy(providerOverwrite = ProviderSetting.OpenAI(name = "Over", chatGptAccountId = idB))),
                )
            )
        )
        assertEquals(setOf(idB), newlyAddedChatGptPlanAccountIds(start, withOverwrite))
    }

    @Test
    fun commitStageCancelAfterDiskRemovalStillRefreshesAndReportsRemovedAndSurfacesConcurrentInUse() = runBlocking {
        val idA = "12345678-0000-4000-8000-000000000001"
        val idB = "12345678-0000-4000-8000-000000000002"
        val acctA = account(idA)
        val acctB = account(idB, signedIn = true)

        // 1. Cancel parent coroutine AFTER IO write deletes A and BEFORE returning to UI -> readback reconciles as Removed!
        val diskAccounts = mutableListOf(acctA, acctB)
        val ioCommitted = CompletableDeferred<Unit>()
        val releaseAfterCancel = CompletableDeferred<Unit>()
        var observedOutcome: ChatGptPlanRemovalCommitOutcome? = null

        val job = launch {
            observedOutcome = executeChatGptPlanRemovalCommit(
                target = acctA,
                commitRemoval = {
                    diskAccounts.removeAll { it.id == idA }
                    ioCommitted.complete(Unit)
                    releaseAfterCancel.await()
                },
                readAccounts = { diskAccounts.toList() },
            )
        }
        ioCommitted.await()
        job.cancel()
        releaseAfterCancel.complete(Unit)
        job.join()

        val removed = observedOutcome as? ChatGptPlanRemovalCommitOutcome.Removed
        assertTrue("Expected Removed reconciled from readback, got $observedOutcome", removed != null)
        assertEquals(listOf(idB), removed!!.accounts.map { it.id })
        assertTrue(removed.notice.contains("已移除本机登记"))

        // 2. Concurrent reference added during confirmation -> BlockedInUse with refreshed accounts and exact usage list.
        val usage = ChatGptPlanRegistrationUsage(
            accountId = idA,
            providerNames = listOf("Parent A"),
            assistantNames = listOf("星海助手"),
            globalSlotLabels = listOf("翻译模型"),
        )
        val inUseOutcome = executeChatGptPlanRemovalCommit(
            target = acctA,
            commitRemoval = { throw ChatGptPlanRegistrationInUseException(usage) },
            readAccounts = { listOf(acctA, acctB) },
        )
        assertTrue(inUseOutcome is ChatGptPlanRemovalCommitOutcome.BlockedInUse)
        val blocked = inUseOutcome as ChatGptPlanRemovalCommitOutcome.BlockedInUse
        assertEquals(listOf(idA, idB), blocked.accounts.map { it.id })
        assertEquals(listOf("Parent A"), blocked.decision.usage.providerNames)
        assertTrue(blocked.decision.message.contains("翻译模型"))
        assertTrue(blocked.decision.message.contains(CHATGPT_PLAN_PROVIDER_SETTINGS_PATH))

        // 3. Readback exception after removal MUST return ReadbackUnavailable (never blanking trusted list to empty!).
        val readbackOutcome = executeChatGptPlanRemovalCommit(
            target = acctA,
            commitRemoval = { /* removed on disk */ },
            readAccounts = { throw IOException("vault_readback_failed") },
        )
        assertTrue("Expected ReadbackUnavailable, got $readbackOutcome", readbackOutcome is ChatGptPlanRemovalCommitOutcome.ReadbackUnavailable)
        val unavail = readbackOutcome as ChatGptPlanRemovalCommitOutcome.ReadbackUnavailable
        assertTrue(unavail.notice.contains("重新读取登记列表"))
    }

    @Test
    fun dataStoreWriteBarrierBlocksCancelledSlowWriteRaceReadLatestIoPublishesReadOnlyAndBoundaryOverrideIsAttributed() = runBlocking {
        val idA = "12345678-0000-4000-8000-000000000001"
        val idB = "12345678-0000-4000-8000-000000000002"
        val modelA = Model(id = Uuid.random(), modelId = "gpt-5", displayName = "M")
        val providerA = ProviderSetting.OpenAI(name = "Parent A", chatGptAccountId = idA, models = listOf(modelA))
        val assistant = Assistant(id = Uuid.random(), name = "边界助手", chatModelId = Uuid.random())

        // 1. BoundaryState.modelOverride attribution surfaces assistant even when configured chatModelId differs.
        val settingsWithOverride = Settings(
            init = false,
            chatModelId = Uuid.random(),
            providers = listOf(providerA),
            assistants = listOf(assistant),
        )
        val usageWithOverride = findChatGptPlanRegistrationUsage(
            settings = settingsWithOverride,
            accountId = idA,
            assistantModelOverrides = mapOf(assistant.id to modelA.id),
        )
        assertEquals(listOf("边界助手（当前模型覆盖）"), usageWithOverride.assistantNames)

        // 2. SettingsReadProtection.withWriteLock readLatest IOException publishes read-only snapshot (init=true).
        val start = Settings(init = false, providers = emptyList(), assistants = listOf(assistant), readRevision = 1)
        val failProtect = SettingsReadProtection()
        val failUi = MutableStateFlow(failProtect.protect(flowOf(start)).first())
        assertFalse(failUi.value.init)
        val ioErr = runCatching {
            failProtect.withWriteLock(
                readLatest = { throw IOException("synthetic_datastore_read_fail") },
                publish = { failUi.value = it },
            ) { error("must_not_run") }
        }.exceptionOrNull()
        assertTrue(ioErr is IOException)
        assertTrue("UI snapshot must immediately flip to read-only (init=true)", failUi.value.init)

        // 3. Real AndroidX DataStore write-barrier (`updateData { it }`) waits for cancelled slow writeTo before removal!
        withTimeout(15_000) {
            val writerJob = SupervisorJob()
            val enteringWrite = CompletableDeferred<Unit>()
            val proceed = CompletableDeferred<Unit>()
            val tempDir = Files.createTempDirectory("orbis-ds-barrier").toFile()
            val file = tempDir.resolve("settings.preferences_pb")
            @Suppress("UNCHECKED_CAST")
            val codec = Class.forName("androidx.datastore.preferences.core.PreferencesFileSerializer")
                .getField("INSTANCE").get(null) as Serializer<Preferences>
            val slowSerializer = object : Serializer<Preferences> by codec {
                override suspend fun writeTo(t: Preferences, output: OutputStream) {
                    enteringWrite.complete(Unit)
                    proceed.await()
                    codec.writeTo(t, output)
                }
            }
            val ds = DataStoreFactory.create(
                serializer = slowSerializer,
                scope = CoroutineScope(writerJob + Dispatchers.IO),
                produceFile = { file },
            )
            val protect = SettingsReadProtection()
            val vault = linkedSetOf(idA, idB)
            try {
                val ui = MutableStateFlow(protect.protect(ds.data.map { SettingsStore.readSettings(it) }).first())
                val saving = launch {
                    protect.update(
                        transform = { it.copy(providers = listOf(providerA)) },
                        transaction = { fn ->
                            SettingsStore.updatePersistedSettings(ds, fn) { prev, next ->
                                val added = newlyAddedChatGptPlanAccountIds(prev, next)
                                check(added == setOf(idA) && idA in vault)
                            }
                        },
                        publish = { ui.value = it },
                    )
                }
                enteringWrite.await()
                saving.cancelAndJoin()
                val removal = async {
                    runCatching {
                        protect.withWriteLock(
                            readLatest = { SettingsStore.readSettings(ds.updateData { it }) },
                            publish = { ui.value = it },
                        ) { live ->
                            val liveUsage = findChatGptPlanRegistrationUsage(live, idA)
                            if (liveUsage.hasReferences) throw ChatGptPlanRegistrationInUseException(liveUsage)
                            vault.remove(idA)
                        }
                    }
                }
                proceed.complete(Unit)
                val result = removal.await()
                assertTrue("Removal must be blocked after barrier read sees committed A", result.exceptionOrNull() is ChatGptPlanRegistrationInUseException)
                assertTrue(idA in vault)
                assertTrue(idB in vault)
                assertTrue(findChatGptPlanRegistrationUsage(SettingsStore.readSettings(ds.updateData { it }), idA).hasReferences)
            } finally {
                proceed.complete(Unit)
                writerJob.cancelAndJoin()
                tempDir.deleteRecursively()
            }
        }
    }

    @Test
    fun round3VaultIoFaultInsideTransformDoesNotLockSettingsStoreReadOnly() = runBlocking {
        val idA = "12345678-0000-4000-8000-0000000000aa"
        val accountA = account(id = idA, email = "acct@example.test", signedIn = true, removable = false)
        val writerJob = SupervisorJob()
        val tempDir = Files.createTempDirectory("orbis-ds-vault-io").toFile()
        val file = tempDir.resolve("settings.preferences_pb")
        @Suppress("UNCHECKED_CAST")
        val codec = Class.forName("androidx.datastore.preferences.core.PreferencesFileSerializer")
            .getField("INSTANCE").get(null) as Serializer<Preferences>
        val ds = DataStoreFactory.create(
            serializer = codec,
            scope = CoroutineScope(writerJob + Dispatchers.IO),
            produceFile = { file },
        )
        val protect = SettingsReadProtection()
        try {
            val ui = MutableStateFlow(protect.protect(ds.data.map { SettingsStore.readSettings(it) }).first())
            assertFalse(ui.value.init)

            // Inject vault IOException during upsertChatGptPlanProvider inside protect.update transform:
            // Must wrap into IllegalStateException("siwc_vault_invalid") so SettingsReadProtection does NOT latch read-only!
            val thrown = runCatching {
                protect.update(
                    transform = { cur ->
                        upsertChatGptPlanProvider(
                            current = cur,
                            account = accountA,
                            models = listOf(Model(id = Uuid.random(), modelId = "gpt-5", displayName = "GPT-5")),
                            hasRegistration = { throw IOException("synthetic_vault_read_io") },
                        )
                    },
                    transaction = { fn -> SettingsStore.updatePersistedSettings(ds, fn) },
                    publish = { ui.value = it },
                )
            }.exceptionOrNull()
            assertTrue("Expected IllegalStateException(siwc_vault_invalid), got $thrown", thrown is IllegalStateException)
            assertEquals("siwc_vault_invalid", thrown?.message)
            assertFalse("Settings UI snapshot must NOT latch read-only on vault IOException", ui.value.init)

            // Next unrelated Settings save MUST succeed!
            val unrelatedProvider = ProviderSetting.OpenAI(name = "Regular OpenAI", models = emptyList())
            protect.update(
                transform = { cur -> cur.copy(providers = cur.providers + unrelatedProvider) },
                transaction = { fn -> SettingsStore.updatePersistedSettings(ds, fn) },
                publish = { ui.value = it },
            )
            assertFalse(ui.value.init)
            assertTrue(ui.value.providers.any { it.name == "Regular OpenAI" })
        } finally {
            writerJob.cancelAndJoin()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun round4CancelAfterPossibleVaultWriteReconcilesReadbackAndGatesOnFailure() = runBlocking {
        val written = account(id = "12345678-0000-4000-8000-0000000000bb", email = "new@example.test", signedIn = false, verificationPending = true, removable = false)

        // 1. Login/signOut cancelled AFTER vault already wrote registration -> NonCancellable readback surfaces written card!
        var reconciledOnCancel: ChatGptPlanCancelReconcileResult? = null
        val job = launch {
            try {
                kotlinx.coroutines.awaitCancellation()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                reconciledOnCancel = reconcileChatGptPlanAccountsAfterCancel(
                    refreshOnCancel = true,
                    readAccounts = { listOf(written) },
                )
                throw cancelled
            }
        }
        kotlinx.coroutines.yield()
        job.cancelAndJoin()
        val okResult = checkNotNull(reconciledOnCancel)
        assertFalse(okResult.syncFailed)
        assertEquals(listOf(written.id), okResult.accounts?.map { it.id })

        // 2. Vault readback fails during cancel -> marks syncFailed=true (disables add/remove, shows refresh button)!
        val failedReadback = reconcileChatGptPlanAccountsAfterCancel(
            refreshOnCancel = true,
            readAccounts = { throw IOException("vault_readback_io") },
        )
        assertTrue(failedReadback.syncFailed)
        org.junit.Assert.assertNull(failedReadback.accounts)
        assertTrue(failedReadback.notice.contains("重新读取登记列表"))

        // 3. Explicit refresh cancelled -> marks syncFailed=true without blindly re-calling readAccounts!
        var readCalls = 0
        val refreshCancelled = reconcileChatGptPlanAccountsAfterCancel(
            refreshOnCancel = false,
            readAccounts = { readCalls++; emptyList() },
        )
        assertTrue(refreshCancelled.syncFailed)
        org.junit.Assert.assertNull(refreshCancelled.accounts)
        assertEquals(0, readCalls)
    }
}
