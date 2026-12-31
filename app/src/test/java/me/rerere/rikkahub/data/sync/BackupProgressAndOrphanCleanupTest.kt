package me.rerere.rikkahub.data.sync

import io.ktor.utils.io.readAvailable
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackupProgressAndOrphanCleanupTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun steadyProgressRenewsPastIdleTimeoutWithoutAborting() = runBlocking {
        val now = AtomicLong(0L)
        val result = withProgressTimeout(
            idleTimeoutMs = 120L,
            maxTotalMs = 1_000L,
            pollIntervalMs = 20L,
            clockMs = { now.get() },
        ) { lease ->
            // Simulate a slow transfer lasting 300ms total (> 120ms idle window),
            // touching progress every 60ms of simulated time.
            repeat(5) {
                delay(15L)
                now.addAndGet(60L)
                lease.touch()
            }
            "completed"
        }
        assertEquals("completed", result)
    }

    @Test fun stalledTransferAbortsPromptlyWithProgressTimeout() = runBlocking {
        val now = AtomicLong(0L)
        val failure = runCatching {
            withProgressTimeout(
                idleTimeoutMs = 100L,
                maxTotalMs = 1_000L,
                pollIntervalMs = 15L,
                clockMs = { now.get() },
            ) {
                now.addAndGet(150L)
                delay(2_000L)
            }
        }.exceptionOrNull()
        assertTrue("Expected BackupProgressTimeoutException, got $failure", failure is BackupProgressTimeoutException)
        assertEquals("backup_idle_timeout", failure?.message)
    }

    @Test fun outerMaxTotalCeilingStillProtectsAgainstInfiniteTransfer() = runBlocking {
        val now = AtomicLong(0L)
        val failure = runCatching {
            withProgressTimeout(
                idleTimeoutMs = 100L,
                maxTotalMs = 250L,
                pollIntervalMs = 15L,
                clockMs = { now.get() },
            ) { lease ->
                repeat(10) {
                    now.addAndGet(50L)
                    lease.touch()
                    delay(25L)
                }
            }
        }.exceptionOrNull()
        assertTrue("Expected BackupProgressTimeoutException, got $failure", failure is BackupProgressTimeoutException)
        assertEquals("backup_max_duration_exceeded", failure?.message)
    }

    @Test fun uploadReadChannelRenewsLeaseAsBytesAreRead() = runBlocking {
        val file = temporary.newFile().apply { writeBytes(ByteArray(128 * 1024) { (it % 251).toByte() }) }
        var touches = 0
        val lease = BackupProgressLease { touches++ }
        val channel = file.backupUploadReadChannel(lease)
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = channel.readAvailable(buf, 0, buf.size)
            if (n < 0) break
            total += n
        }
        assertEquals(file.length().toInt(), total)
        assertTrue("Expected progress lease to be touched while streaming upload, got $touches", touches > 0)
    }

    private class TimestampedRemote : BackupObjectStore {
        val objects = linkedMapOf<String, ByteArray>()
        val mtimes = linkedMapOf<String, Long?>()
        val deleted = mutableListOf<String>()

        override suspend fun listNames() = objects.keys.toList()
        override suspend fun listEntries() = objects.keys.map { BackupRemoteEntry(it, mtimes[it]) }
        override suspend fun upload(name: String, file: File) {
            objects[name] = file.readBytes()
            mtimes[name] = 10_000_000_000L
        }
        override suspend fun download(name: String, file: File, maxBytes: Long) {
            val bytes = objects.getValue(name)
            require(bytes.size <= maxBytes)
            file.writeBytes(bytes)
        }
        override suspend fun delete(name: String) {
            deleted += name
            objects.remove(name)
            mtimes.remove(name)
        }
    }

    @Test fun pruneAgedOrphansRemovesOnlyOldUnmarkedPayloadsAndTemps() = runBlocking {
        val remote = TimestampedRemote()
        val backup = VersionedBackup(remote, temporary.root)
        val archive = temporary.newFile().apply { writeText("synthetic-backup-archive") }
        val now = 10_000_000_000L
        val hour = 3_600_000L

        val committed = backup.publish(archive, false, now = now)
        remote.mtimes[committed.payloadName] = now - 48 * hour // committed must NEVER be deleted even if old
        remote.mtimes[committed.markerName] = now - 48 * hour

        val oldOrphanPayload = "orbis_v1_${UUID.randomUUID()}.payload"
        val freshOrphanPayload = "orbis_v1_${UUID.randomUUID()}.payload"
        val unknownTimeOrphanPayload = "orbis_v1_${UUID.randomUUID()}.payload"
        val oldOrphanTmp = OverwriteBackupNames.temporary(UUID.randomUUID().toString())
        val freshOrphanTmp = OverwriteBackupNames.temporary(UUID.randomUUID().toString())
        val unrelated = "my_personal_notes.zip"

        remote.objects[oldOrphanPayload] = byteArrayOf(1)
        remote.mtimes[oldOrphanPayload] = now - 25 * hour

        remote.objects[freshOrphanPayload] = byteArrayOf(2)
        remote.mtimes[freshOrphanPayload] = now - 2 * hour

        remote.objects[unknownTimeOrphanPayload] = byteArrayOf(3)
        remote.mtimes[unknownTimeOrphanPayload] = null

        remote.objects[oldOrphanTmp] = byteArrayOf(4)
        remote.mtimes[oldOrphanTmp] = now - 30 * hour

        remote.objects[freshOrphanTmp] = byteArrayOf(5)
        remote.mtimes[freshOrphanTmp] = now - 1 * hour

        remote.objects[OverwriteBackupNames.LATEST] = byteArrayOf(6)
        remote.mtimes[OverwriteBackupNames.LATEST] = now - 72 * hour

        remote.objects[unrelated] = byteArrayOf(7)
        remote.mtimes[unrelated] = now - 99 * hour

        val removed = backup.pruneAgedOrphansAfterPublished(committed, nowMillis = now)
        assertEquals(2, removed)
        assertEquals(setOf(oldOrphanPayload, oldOrphanTmp), remote.deleted.toSet())
        assertTrue(committed.payloadName in remote.objects)
        assertTrue(committed.markerName in remote.objects)
        assertTrue(freshOrphanPayload in remote.objects)
        assertTrue(unknownTimeOrphanPayload in remote.objects)
        assertTrue(freshOrphanTmp in remote.objects)
        assertTrue(OverwriteBackupNames.LATEST in remote.objects)
        assertTrue(unrelated in remote.objects)
    }
}
