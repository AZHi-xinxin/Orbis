package me.rerere.rikkahub.data.files

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

class OrbisStorageBreakdownTest {
    @get:Rule val temp = TemporaryFolder()

    private fun writeBytes(dir: File, rel: String, size: Int, lastModifiedMs: Long? = null): File {
        val f = File(dir, rel)
        f.parentFile?.mkdirs()
        f.writeBytes(ByteArray(size) { 1 })
        if (lastModifiedMs != null) f.setLastModified(lastModifiedMs)
        return f
    }

    @Test
    fun `separates aged cleanable temp files from fresh cache, routes upload audio and voice json accurately`() {
        val filesDir = temp.newFolder("files")
        val cacheDir = temp.newFolder("cache")
        val noBackupDir = temp.newFolder("no_backup")
        val dbDir = temp.newFolder("databases")
        val nowMs = 1_800_000_000_000L
        val agedMs = nowMs - TimeUnit.HOURS.toMillis(30)
        val freshMs = nowMs - TimeUnit.HOURS.toMillis(12)

        // Aged recognized temp file -> green safe_cache; 12h fresh backup -> runtime_cache (NOT green!)
        writeBytes(cacheDir, "backup_20261222_010203_1.zip", 1000, agedMs)
        writeBytes(cacheDir, "backup_20261223_010203_2.zip", 1500, freshMs)
        writeBytes(filesDir, "upload/big.jpg", 5000)
        writeBytes(filesDir, "upload/small.png", 400)
        // UUID-named voice note inside upload/ identified by audioUploadRelativePaths -> voice_audio!
        writeBytes(filesDir, "upload/1234-uuid-voice", 1100)
        writeBytes(filesDir, "images/gen.png", 600)
        writeBytes(filesDir, "orbis-voice/note1.m4a", 700)
        // JSON settings inside orbis-voice-wake -> chat_db_core (NOT voice_audio!)
        writeBytes(filesDir, "orbis-voice-wake/settings.json", 250)
        writeBytes(filesDir, "orbis-stickers/st000001.png", 800)
        writeBytes(noBackupDir, "orbis-characters/char.png", 900)
        writeBytes(dbDir, "rikkahub.db", 2000)
        writeBytes(filesDir, "datastore/settings.json", 300)

        val result = scanOrbisStorageBreakdown(
            filesDir = filesDir,
            cacheDir = cacheDir,
            noBackupFilesDir = noBackupDir,
            databasesDir = dbDir,
            lockedRelativePaths = setOf("upload/big.jpg"),
            audioUploadRelativePaths = setOf("upload/1234-uuid-voice"),
            nowMs = nowMs,
        )

        val byId = result.categories.associateBy { it.id }
        assertEquals(1000L, byId.getValue("safe_cache").bytes)
        assertEquals(StorageSafetyTier.SAFE_CACHE, byId.getValue("safe_cache").tier)
        assertEquals(1500L, byId.getValue("runtime_cache").bytes)
        assertEquals(StorageSafetyTier.MANAGED_MEDIA, byId.getValue("runtime_cache").tier)

        assertEquals(6000L, byId.getValue("chat_attachments").bytes)
        assertEquals(1800L, byId.getValue("voice_audio").bytes)
        assertEquals(1700L, byId.getValue("creative_assets").bytes)
        assertEquals(2550L, byId.getValue("chat_db_core").bytes)

        val expectedTotal = 1000L + 1500L + 5000L + 400L + 1100L + 600L + 700L + 250L + 800L + 900L + 2000L + 300L
        assertEquals(expectedTotal, result.totalBytes)
        assertFalse(result.truncated)

        assertEquals(2, result.largestUploads.size)
        assertEquals("big.jpg", result.largestUploads[0].fileName)
        assertTrue(result.largestUploads[0].locked)
        assertEquals("small.png", result.largestUploads[1].fileName)
        assertFalse(result.largestUploads[1].locked)
    }

    @Test
    fun `separates aged staging dirs and orphan payloads into safe_cache while reporting valid auto backups and workspaces distinctly`() {
        val filesDir = temp.newFolder("files2")
        val cacheDir = temp.newFolder("cache2")
        val noBackupDir = temp.newFolder("no_backup2")
        val dbDir = temp.newFolder("databases2")
        val nowMs = 1_900_000_000_000L
        val agedMs = nowMs - TimeUnit.HOURS.toMillis(48)

        writeBytes(cacheDir, "orbis-version-check-12345.tmp", 1200, agedMs)
        val staging = File(cacheDir, "backup-67890").apply { mkdirs() }
        writeBytes(staging, "rikka_hub", 1800, agedMs)
        staging.setLastModified(agedMs)

        val orphanId = "26aa838e-1457-497b-96c8-d25a1279f66c"
        val validId = "049835df-6b5b-4ca8-ba97-25ab1432afb2"
        writeBytes(noBackupDir, "automatic-versions/orbis_v1_${orphanId}.payload", 2400, agedMs)
        writeBytes(noBackupDir, "automatic-versions/orbis_v1_${validId}.payload", 3000, agedMs)
        writeBytes(noBackupDir, "automatic-versions/orbis_v1_${validId}.complete.json", 100, agedMs)

        writeBytes(filesDir, "workspaces/ws1/linux/usr/bin/tool", 4500)
        writeBytes(dbDir, "rikka_hub", 2000)

        val result = scanOrbisStorageBreakdown(
            filesDir = filesDir,
            cacheDir = cacheDir,
            noBackupFilesDir = noBackupDir,
            databasesDir = dbDir,
            nowMs = nowMs,
        )
        val byId = result.categories.associateBy { it.id }

        assertEquals(1200L + 1800L + 2400L, byId.getValue("safe_cache").bytes)
        assertEquals(StorageSafetyTier.SAFE_CACHE, byId.getValue("safe_cache").tier)
        assertEquals(3100L, byId.getValue("local_auto_backups").bytes)
        assertEquals(4500L, byId.getValue("ai_workspaces").bytes)
        assertEquals(2000L, byId.getValue("chat_db_core").bytes)
        assertEquals(1200L + 1800L + 2400L + 3100L + 4500L + 2000L, result.totalBytes)
    }
}
