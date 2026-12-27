package me.rerere.rikkahub.data.orbis.workshop

import org.junit.Assert.*
import org.junit.Test

class WorkshopPromptAndResumeTest {
    private val owner = "11111111-1111-4111-8111-111111111111"
    private val model = "33333333-3333-4333-8333-333333333333"
    private val fileA = "a".repeat(64) + ".png"
    private val fileB = "b".repeat(64) + ".png"
    private val fileC = "c".repeat(64) + ".png"
    private val fileD = "d".repeat(64) + ".png"
    private val fileE = "e".repeat(64) + ".png"

    private class Disk {
        var raw: String? = null
        fun open() = WorkshopLedger({ raw }, { raw = it })
    }

    private fun kitJob(
        requestId: String = "req-kit-1",
        targetVariants: List<String> = emptyList(),
        resumeSourceJobId: String? = null,
        references: List<String> = emptyList(),
    ) = WorkshopJob(
        requestId = requestId,
        assistantId = owner,
        conversationId = null,
        byAi = false,
        modelId = model,
        maker = "test maker",
        configHash = "cfg-hash",
        prompt = "银发红瞳青年，深色长风衣",
        widgetKit = true,
        references = references,
        notifyConversation = false,
        targetVariants = targetVariants,
        resumeSourceJobId = resumeSourceJobId,
    )

    @Test fun widgetKitSpecCopyContainsAllFourteenVariantsAndAppearance() {
        val spec = formatWidgetKitSpecForCopy("黑发蓝瞳少年，穿米色针织衫")
        assertTrue(spec.contains("黑发蓝瞳少年，穿米色针织衫"))
        assertTrue(spec.contains("1024×1024"))
        WIDGET_KIT_VARIANTS.forEach { (label, desc) ->
            assertTrue("missing label $label", spec.contains(label))
            assertTrue("missing desc $desc", spec.contains(desc))
            val single = widgetKitVariantPrompt("黑发蓝瞳少年", label)
            assertNotNull(single)
            assertTrue(single!!.contains(desc))
            assertTrue(single.contains("黑发蓝瞳少年"))
        }
        assertNull(widgetKitVariantPrompt("测试", "unknown-variant"))
        assertTrue(formatWidgetKitSpecForCopy("   ").contains("【在此填写你的角色外貌描述】"))
    }

    @Test fun missingVariantsHandlesInitialAndMultiHopSubsetResume() {
        val initial = kitJob().copy(
            status = WorkshopStatus.FAILED,
            assets = WIDGET_KIT_VARIANTS.take(9).mapIndexed { i, (label, _) ->
                WorkshopAsset("${i.toString(16).repeat(64)}.png", label, "image/png", true)
            },
        )
        val missing1 = missingWidgetKitVariantsForJob(initial)
        assertEquals(5, missing1.size)
        assertEquals(WIDGET_KIT_VARIANTS.drop(9), missing1)

        // Second hop: resumed job targets only those 5, completes 2, fails again -> only 3 left
        val hop2 = kitJob(
            requestId = "resume-${initial.id}",
            targetVariants = missing1.map { it.first },
            resumeSourceJobId = initial.id,
        ).copy(
            status = WorkshopStatus.INTERRUPTED,
            assets = missing1.take(2).mapIndexed { i, (label, _) ->
                WorkshopAsset("${(i + 10).toString(16).repeat(64)}.png", label, "image/png", true)
            },
        )
        assertEquals(5, resolveWorkshopJobVariants(hop2).size)
        val missing2 = missingWidgetKitVariantsForJob(hop2)
        assertEquals(3, missing2.size)
        assertEquals(missing1.drop(2), missing2)
    }

    @Test fun resumeReferencesKeepOriginalAnchorWithinLimitWithoutStacking() {
        val job1 = kitJob(references = listOf(fileB))
        assertEquals(listOf(fileA, fileB), widgetKitResumeLooseReferences(job1, fileA))

        // Already at 4 references -> do not exceed 4
        val fullRefsJob = kitJob(references = listOf(fileB, fileC, fileD, fileE))
        assertEquals(listOf(fileB, fileC, fileD, fileE), widgetKitResumeLooseReferences(fullRefsJob, fileA))

        // Multi-hop resumed job already has original anchor in references -> keep it without stacking another
        val hop2 = kitJob(references = listOf(fileA, fileB), resumeSourceJobId = job1.id)
        assertEquals(listOf(fileA, fileB), widgetKitResumeLooseReferences(hop2, fileC))
    }

    @Test fun ledgerValidatesTargetVariantsPreservesIdempotencyAndClearsOnDelete() {
        val disk = Disk()
        val ledger = disk.open()
        val sourceId = "44444444-4444-4444-8444-444444444444"
        val subset = listOf("expression-angry", "expression-shy", "expression-sleepy")

        // Reject invalid variant name, duplicate, or targetVariants on non-widgetKit job
        assertEquals("workshop_target_variants", runCatching {
            ledger.submit(kitJob(requestId = "bad-1", targetVariants = listOf("pose-not-real")))
        }.exceptionOrNull()?.message)
        assertEquals("workshop_target_variants", runCatching {
            ledger.submit(kitJob(requestId = "bad-2", targetVariants = listOf("pose-neutral", "pose-neutral")))
        }.exceptionOrNull()?.message)
        assertEquals("workshop_target_variants", runCatching {
            ledger.submit(kitJob(requestId = "bad-3", targetVariants = subset).copy(widgetKit = false))
        }.exceptionOrNull()?.message)
        assertEquals("workshop_target_variants", runCatching {
            ledger.submit(kitJob(requestId = "bad-4", targetVariants = subset, resumeSourceJobId = "not-a-uuid"))
        }.exceptionOrNull()?.message)

        // Valid subset submission persists across restart and is idempotent
        val candidate = kitJob(requestId = "resume-$sourceId", targetVariants = subset, resumeSourceJobId = sourceId)
        val accepted = ledger.submit(candidate)
        assertEquals(subset, disk.open().get(accepted.id)?.targetVariants)
        assertEquals(sourceId, disk.open().get(accepted.id)?.resumeSourceJobId)
        assertEquals(accepted.id, ledger.submit(candidate).id)

        // Different subset under same requestId is rejected as conflict (billing protection)
        assertEquals("workshop_request_conflict", runCatching {
            ledger.submit(candidate.copy(targetVariants = listOf("expression-angry")))
        }.exceptionOrNull()?.message)

        // Deleting whole job clears targetVariants & resumeSourceJobId
        ledger.fail(accepted.id, "workshop_timeout")
        ledger.delete(accepted.id, owner, null)
        val deleted = ledger.get(accepted.id)!!
        assertTrue(deleted.deleted)
        assertTrue(deleted.targetVariants.isEmpty())
        assertNull(deleted.resumeSourceJobId)
    }
}
