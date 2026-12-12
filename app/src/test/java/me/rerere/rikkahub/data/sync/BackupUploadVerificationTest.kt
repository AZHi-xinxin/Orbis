package me.rerere.rikkahub.data.sync

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class BackupUploadVerificationTest {
    @Test fun unknownWriteWithConfirmedBytesIsNotReplayed() = runBlocking {
        var writes = 0; var reads = 0
        verifyBackupUpload({ writes++; throw IOException("lost reply") }, { reads++ })
        assertEquals(1, writes); assertEquals(1, reads)
    }
    @Test fun unknownWriteWithoutConfirmationPreservesOriginalFailure() = runBlocking {
        val original = IOException("lost reply")
        val observed = runCatching {
            verifyBackupUpload({ throw original }, { throw IOException("not stored") })
        }.exceptionOrNull()
        assertSame(original, observed); assertEquals(1, original.suppressed.size)
    }
    @Test fun writeCancellationDoesNotStartReadback() = runBlocking {
        var reads = 0
        val observed = runCatching {
            verifyBackupUpload({ throw CancellationException("cancel") }, { reads++ })
        }.exceptionOrNull()
        assertTrue(observed is CancellationException); assertEquals(0, reads)
    }
    @Test fun successfulHttpWithoutMatchingDataStillFails() = runBlocking {
        assertTrue(runCatching {
            verifyBackupUpload({}, { throw IllegalArgumentException("checksum") })
        }.isFailure)
    }
}
