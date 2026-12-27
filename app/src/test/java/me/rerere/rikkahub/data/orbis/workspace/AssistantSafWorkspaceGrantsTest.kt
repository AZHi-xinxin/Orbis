package me.rerere.rikkahub.data.orbis.workspace

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.createWorkspaceSafTool
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AssistantSafWorkspaceGrantsTest {
    @get:Rule val temp = TemporaryFolder()

    private val treeA = "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FNotes"
    private val treeB = "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FDiary"
    private val hostPkg = "org.orbis.agent.dev"

    private fun decode(parts: List<UIMessagePart>): JsonObject =
        Json.parseToJsonElement((parts.single() as UIMessagePart.Text).text).jsonObject

    private class InMemorySafTreeAccess(
        var onMidEditRead: (() -> Unit)? = null,
    ) : SafTreeAccess {
        val readPerm = mutableSetOf<String>()
        val writePerm = mutableSetOf<String>()
        val files = mutableMapOf<Pair<String, String>, String>()

        override fun verifyPermission(treeUri: String, requireWrite: Boolean): Boolean =
            treeUri in readPerm && (!requireWrite || treeUri in writePerm)

        override fun list(treeUri: String, segments: List<String>): Pair<List<SafEntryInfo>, Boolean> {
            check(verifyPermission(treeUri, false)) { "saf_permission_revoked" }
            val prefix = if (segments.isEmpty()) "" else segments.joinToString("/") + "/"
            val entries = files.entries
                .filter { it.key.first == treeUri && it.key.second.startsWith(prefix) }
                .mapNotNull { (k, v) ->
                    val rest = k.second.removePrefix(prefix)
                    val firstSeg = rest.substringBefore('/')
                    if (firstSeg.isEmpty()) null else {
                        val isDir = rest.contains('/')
                        SafEntryInfo(
                            name = firstSeg,
                            relativePath = prefix + firstSeg,
                            isDirectory = isDir,
                            sizeBytes = if (isDir) null else v.toByteArray().size.toLong(),
                            mimeType = if (isDir) "vnd.android.document/directory" else "text/plain",
                            lastModified = 1000L,
                        )
                    }
                }
                .distinctBy { it.relativePath }
            return entries to false
        }

        override fun readTextChunk(treeUri: String, segments: List<String>, offsetBytes: Long, maxBytes: Int): SafReadChunk {
            check(verifyPermission(treeUri, false)) { "saf_permission_revoked" }
            val rel = segments.joinToString("/")
            val bytes = (files[treeUri to rel] ?: error("saf_not_found")).toByteArray(Charsets.UTF_8)
            val start = offsetBytes.toInt()
            val end = trimUtf8ContinuationEnd(bytes, start, minOf(bytes.size, start + maxBytes))
            val slice = bytes.copyOfRange(start, end)
            return SafReadChunk(rel, slice.toString(Charsets.UTF_8), offsetBytes, slice.size, end.toLong(), bytes.size.toLong(), end >= bytes.size)
        }

        override fun writeText(
            treeUri: String,
            segments: List<String>,
            text: String,
            overwrite: Boolean,
            executeMutation: (() -> SafWriteReceipt) -> SafWriteReceipt,
        ): SafWriteReceipt {
            check(verifyPermission(treeUri, true)) { "saf_write_permission_missing" }
            val rel = segments.joinToString("/")
            return executeMutation {
                val existed = (treeUri to rel) in files
                check(!existed || overwrite) { "saf_file_exists" }
                files[treeUri to rel] = text
                SafWriteReceipt(rel, text.toByteArray(Charsets.UTF_8).size.toLong(), !existed)
            }
        }

        override fun editText(
            treeUri: String,
            segments: List<String>,
            oldText: String,
            newText: String,
            replaceAll: Boolean,
            executeMutation: (() -> SafWriteReceipt) -> SafWriteReceipt,
            replacer: (String, String, String, Boolean) -> Pair<String, Int>,
        ): Pair<SafWriteReceipt, Int> {
            check(verifyPermission(treeUri, true)) { "saf_write_permission_missing" }
            val rel = segments.joinToString("/")
            val orig = files[treeUri to rel] ?: error("saf_not_found")
            onMidEditRead?.invoke()
            val (updated, count) = replacer(orig, oldText, newText, replaceAll)
            val receipt = executeMutation {
                files[treeUri to rel] = updated
                SafWriteReceipt(rel, updated.toByteArray(Charsets.UTF_8).size.toLong(), false)
            }
            return receipt to count
        }
    }

    @Test fun policyRejectsTraversalDangerousRootsAndSelfDocumentsProvider() {
        assertEquals(emptyList<String>(), SafWorkspacePolicy.normalizeRelativePath("", allowRoot = true))
        assertEquals(listOf("sub", "note.md"), SafWorkspacePolicy.normalizeRelativePath("sub/note.md", allowRoot = false))
        listOf("/etc/passwd", "../secret", "a/../b", "a\\b", "a\u0000b", ".", "a/./b", "bad\nname").forEach { bad ->
            assertThrows("Expected rejection for $bad", IllegalArgumentException::class.java) {
                SafWorkspacePolicy.normalizeRelativePath(bad, allowRoot = true)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            SafWorkspacePolicy.validateTreeUriForGrant("content://$hostPkg.documents/tree/ws", hostPkg, "ws")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SafWorkspacePolicy.validateTreeUriForGrant("content://com.android.externalstorage.documents/tree/primary%3A", hostPkg, "primary:")
        }
        assertThrows(IllegalStateException::class.java) {
            SafWorkspacePolicy.validateTreeUriForGrant("content://com.android.externalstorage.documents/tree/1234-5678%3A", hostPkg, "1234-5678:")
        }
        SafWorkspacePolicy.validateTreeUriForGrant(treeA, hostPkg, "primary:Documents/Notes")
    }

    @Test fun grantsAreIsolatedPerAssistantAndReleasePermissionsOnRevokeOrDowngrade() {
        val dir = File(temp.root, "saf-grants")
        val released = mutableListOf<Triple<String, Boolean, Boolean>>()
        val grantsA = AssistantSafWorkspaceGrants(dir, "assistant_a") { uri, r, w -> released += Triple(uri, r, w) }
        val grantsB = AssistantSafWorkspaceGrants(dir, "assistant_b") { uri, r, w -> released += Triple(uri, r, w) }

        val gA = grantsA.grant(treeA, "Notes", hostPkg, "primary:Documents/Notes")
        assertEquals(SafGrantLevel.L1_READ_ONLY, gA.level)
        assertTrue(grantsB.list().isEmpty())
        assertNull(grantsB.find(gA.id))

        // Upgrade A to L2, also grant B read-only on same treeA.
        grantsA.setLevel(gA.id, SafGrantLevel.L2_READ_WRITE)
        val gB = grantsB.grant(treeA, "Notes", hostPkg, "primary:Documents/Notes")
        assertEquals(SafGrantLevel.L1_READ_ONLY, gB.level)

        // Downgrading A to L1 releases write permission because B only has L1!
        grantsA.setLevel(gA.id, SafGrantLevel.L1_READ_ONLY)
        assertEquals(listOf(Triple(treeA, false, true)), released)
        released.clear()

        // Revoking A must NOT release read permission yet because B still holds treeA.
        assertTrue(grantsA.revoke(gA.id))
        assertEquals(listOf(Triple(treeA, false, true)), released)
        released.clear()

        // Revoking B (last holder) releases BOTH read and write!
        assertTrue(grantsB.revoke(gB.id))
        assertEquals(listOf(Triple(treeA, true, true)), released)
    }

    @Test fun bridgeEnforcesL1ReadOnlyL2WriteApprovalInstantRevokeAndZeroUriLeak() = runTest {
        val dir = File(temp.root, "saf-tool")
        val access = InMemorySafTreeAccess().apply {
            readPerm += treeA
            writePerm += treeA
            files[treeA to "todo.md"] = "第一行\n第二行"
        }
        val grants = AssistantSafWorkspaceGrants(dir, "assistant_a") { uri, r, w ->
            if (r) access.readPerm -= uri
            if (w) access.writePerm -= uri
        }
        val grant = grants.grant(treeA, "我的笔记", hostPkg, "primary:Documents/Notes")
        val tool = createWorkspaceSafTool("assistant_a", grants, access, assistantStillValid = { true })

        // Write/edit require approval; list_grants/list/read do not.
        assertFalse(tool.needsApproval(buildJsonObject { put("action", "list_grants") }))
        assertFalse(tool.needsApproval(buildJsonObject { put("action", "read") }))
        assertTrue(tool.needsApproval(buildJsonObject { put("action", "write") }))
        assertTrue(tool.needsApproval(buildJsonObject { put("action", "edit") }))

        // list_grants never leaks raw content:// URI.
        val listed = decode(tool.execute(buildJsonObject { put("action", "list_grants") }))
        assertTrue(listed["ok"]!!.jsonPrimitive.boolean)
        assertFalse(listed.toString().contains("content://"))
        assertEquals("L1_read_only", listed["data"]!!.jsonObject["grants"]!!.jsonArray.single().jsonObject["level"]!!.jsonPrimitive.content)

        // L1 allows read...
        val readOk = decode(tool.execute(buildJsonObject {
            put("action", "read"); put("grant_id", grant.id); put("path", "todo.md")
        }))
        assertTrue(readOk["ok"]!!.jsonPrimitive.boolean)
        assertEquals("第一行\n第二行", readOk["data"]!!.jsonObject["text"]!!.jsonPrimitive.content)

        // ...and blocks write under L1!
        val writeBlocked = decode(tool.execute(buildJsonObject {
            put("action", "write"); put("grant_id", grant.id); put("path", "todo.md"); put("text", "改写")
        }))
        assertFalse(writeBlocked["ok"]!!.jsonPrimitive.boolean)
        assertEquals("saf_write_requires_l2", writeBlocked["code"]!!.jsonPrimitive.content)

        // Upgrade to L2 -> prior tool's approval immediately invalidates on grant revision change!
        assertTrue(tool.isApprovalCurrent())
        grants.setLevel(grant.id, SafGrantLevel.L2_READ_WRITE)
        assertFalse(tool.isApprovalCurrent())
        val staleEdit = decode(tool.execute(buildJsonObject {
            put("action", "edit")
            put("grant_id", grant.id)
            put("path", "todo.md")
            put("old_text", "第二行")
            put("new_text", "不能通过旧轮次")
        }))
        assertFalse(staleEdit["ok"]!!.jsonPrimitive.boolean)
        assertEquals("saf_grant_revision_changed", staleEdit["code"]!!.jsonPrimitive.content)

        // Fresh turn tool sees L2 revision -> edit succeeds!
        val toolV2 = createWorkspaceSafTool("assistant_a", grants, access, assistantStillValid = { true })
        assertTrue(toolV2.isApprovalCurrent())
        val editOk = decode(toolV2.execute(buildJsonObject {
            put("action", "edit")
            put("grant_id", grant.id)
            put("path", "todo.md")
            put("old_text", "第二行")
            put("new_text", "已完成")
        }))
        assertTrue(editOk.toString(), editOk["ok"]!!.jsonPrimitive.boolean)
        assertEquals("第一行\n已完成", access.files[treeA to "todo.md"])

        // Instant revoke invalidates toolV2 AND blocks fresh toolV3 AND releases OS URI permission!
        assertTrue(grants.revoke(grant.id))
        assertFalse(toolV2.isApprovalCurrent())
        val staleAfterRevoke = decode(toolV2.execute(buildJsonObject {
            put("action", "read"); put("grant_id", grant.id); put("path", "todo.md")
        }))
        assertFalse(staleAfterRevoke["ok"]!!.jsonPrimitive.boolean)
        assertEquals("saf_grant_revision_changed", staleAfterRevoke["code"]!!.jsonPrimitive.content)

        val toolV3 = createWorkspaceSafTool("assistant_a", grants, access, assistantStillValid = { true })
        val afterRevoke = decode(toolV3.execute(buildJsonObject {
            put("action", "read"); put("grant_id", grant.id); put("path", "todo.md")
        }))
        assertFalse(afterRevoke["ok"]!!.jsonPrimitive.boolean)
        assertEquals("saf_grant_not_found", afterRevoke["code"]!!.jsonPrimitive.content)
        assertFalse(treeA in access.readPerm)
        assertFalse(afterRevoke.toString().contains("content://"))
    }

    @Test fun externalUriProtectionKeepsSharedAutoBackupOsPermissionOnDowngradeAndRevoke() {
        val dir = File(temp.root, "saf-shared-backup")
        val released = mutableListOf<Triple<String, Boolean, Boolean>>()
        val grants = AssistantSafWorkspaceGrants(
            rootDir = dir,
            owner = "assistant_a",
            externalUriNeedsPermission = { uri -> if (uri == treeA) (true to true) else (false to false) },
            releaseUriPermission = { uri, r, w -> released += Triple(uri, r, w) },
        )
        val gA = grants.grant(treeA, "BackupFolder", hostPkg, "primary:Documents/Notes")
        val gB = grants.grant(treeB, "Diary", hostPkg, "primary:Documents/Diary")
        grants.setLevel(gA.id, SafGrantLevel.L2_READ_WRITE)
        grants.setLevel(gA.id, SafGrantLevel.L1_READ_ONLY)
        assertTrue(grants.revoke(gA.id))
        // Assistant grant is revoked immediately, yet shared AutoBackup OS URI permission is NOT released!
        assertNull(grants.find(gA.id))
        assertTrue(released.isEmpty())

        // Non-shared treeB still releases OS URI permission normally upon revoke.
        val bReceipt = grants.revokeWithReceipt(gB.id)
        assertTrue(bReceipt.revoked)
        assertTrue(bReceipt.releasedOsRead && bReceipt.releasedOsWrite)
        assertFalse(bReceipt.retainedForOtherUsage)
        assertEquals(listOf(Triple(treeB, true, true)), released)
    }

    @Test fun revokeDuringSlowReadWithSharedAutoBackupUriBlocksWriteBackAndReportsRetained() = runTest {
        val dir = File(temp.root, "saf-mid-read-revoke")
        val access = InMemorySafTreeAccess().apply {
            readPerm += treeA
            writePerm += treeA
            files[treeA to "todo.md"] = "原文内容"
        }
        val grants = AssistantSafWorkspaceGrants(
            rootDir = dir,
            owner = "assistant_a",
            externalUriNeedsPermission = { uri -> if (uri == treeA) (true to true) else (false to false) },
            releaseUriPermission = { uri, r, w ->
                if (r) access.readPerm -= uri
                if (w) access.writePerm -= uri
            },
        )
        val grant = grants.grant(treeA, "SharedBackupFolder", hostPkg, "primary:Documents/Notes")
        grants.setLevel(grant.id, SafGrantLevel.L2_READ_WRITE)
        val tool = createWorkspaceSafTool("assistant_a", grants, access, assistantStillValid = { true })

        var revokeReceipt: SafRevokeResult? = null
        // Simulate human revoking the grant right in the middle of a slow read, while AutoBackup keeps OS write perm!
        access.onMidEditRead = {
            revokeReceipt = grants.revokeWithReceipt(grant.id)
        }
        val res = decode(tool.execute(buildJsonObject {
            put("action", "edit")
            put("grant_id", grant.id)
            put("path", "todo.md")
            put("old_text", "原文内容")
            put("new_text", "撤权后不应写入")
        }))
        assertFalse(res["ok"]!!.jsonPrimitive.boolean)
        assertEquals("saf_grant_revision_changed", res["code"]!!.jsonPrimitive.content)
        // File MUST remain untouched even though OS write permission is still retained for AutoBackup!
        assertEquals("原文内容", access.files[treeA to "todo.md"])
        assertTrue(treeA in access.writePerm)
        assertNotNull(revokeReceipt)
        assertTrue(revokeReceipt!!.revoked)
        assertTrue(revokeReceipt!!.retainedForOtherUsage)
        assertFalse(revokeReceipt!!.releasedOsRead)
        assertFalse(revokeReceipt!!.releasedOsWrite)
    }
}
