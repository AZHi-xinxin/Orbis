package me.rerere.rikkahub.data.orbis.workshop

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkshopReferenceCompressorTest {
    @Test
    fun `ledger defaults reference upload compression to original and persists updates across restarts`() {
        var raw: String? = null
        val ledger = WorkshopLedger({ raw }, { raw = it })
        assertEquals(WorkshopReferenceUploadCompression.ORIGINAL, ledger.state.value.referenceUploadCompression)

        // Old state JSON without the new field still decodes cleanly to ORIGINAL.
        val legacyJson = """{"version":1,"allowAi":true,"defaultModel":"m1"}"""
        val legacy = WorkshopLedger({ legacyJson }, {})
        assertEquals(WorkshopReferenceUploadCompression.ORIGINAL, legacy.state.value.referenceUploadCompression)

        // Updating compression preserves allowAi and defaultModel and survives reopen.
        ledger.preferences(allowAi = false, defaultModel = "model-a")
        ledger.preferences(referenceUploadCompression = WorkshopReferenceUploadCompression.COMPACT)
        val reopened = WorkshopLedger({ raw }, { raw = it })
        assertFalse(reopened.state.value.allowAi)
        assertEquals("model-a", reopened.state.value.defaultModel)
        assertEquals(WorkshopReferenceUploadCompression.COMPACT, reopened.state.value.referenceUploadCompression)
    }

    @Test
    fun `shouldCompressReference skips already small references and triggers on oversized bytes or dimensions`() {
        assertNull(compressionSpecFor(WorkshopReferenceUploadCompression.ORIGINAL))
        val compact = compressionSpecFor(WorkshopReferenceUploadCompression.COMPACT)!!
        assertEquals(240 * 1024, compact.maxBytes)

        // Already <= 240KB and <= 1024px -> skip
        assertFalse(shouldCompressReference(180 * 1024L, 800, 600, compact))
        // Exceeds byte budget (e.g. 2MB PNG or 800KB JPG) -> compress
        assertTrue(shouldCompressReference(800 * 1024L, 900, 900, compact))
        assertTrue(shouldCompressReference(2 * 1024 * 1024L, 1024, 1024, compact))
        // Exceeds resolution even if file is small -> compress
        assertTrue(shouldCompressReference(120 * 1024L, 2048, 1024, compact))
        // Invalid bounds -> never crash
        assertFalse(shouldCompressReference(0L, 100, 100, compact))
        assertFalse(shouldCompressReference(500_000L, 0, 100, compact))
    }

    @Test
    fun `computeCompressedDimensions preserves aspect ratio and never upscales`() {
        assertEquals(800 to 600, computeCompressedDimensions(800, 600, 1024))
        assertEquals(1024 to 512, computeCompressedDimensions(2048, 1024, 1024))
        assertEquals(512 to 1024, computeCompressedDimensions(1000, 2000, 1024))
        assertEquals(1024 to 1024, computeCompressedDimensions(3000, 3000, 1024))
    }

    @Test
    fun `chooseBestCompressedAttempt picks highest quality within budget and falls back cleanly`() {
        val compact = compressionSpecFor(WorkshopReferenceUploadCompression.COMPACT)!!
        val seen = mutableListOf<Pair<Int, Int>>()

        // Simulates a 2MB PNG that fits <= 240KB once quality steps down to 58 at 1024px
        val chosen = chooseBestCompressedAttempt(compact, originalBytes = 2 * 1024 * 1024L) { edge, quality ->
            seen += edge to quality
            ByteArray(edge * quality * 4)
        }
        assertTrue(chosen != null && chosen.size <= compact.maxBytes)
        // Must have tried higher quality first before stepping down.
        assertEquals(1024 to 82, seen.first())
        assertEquals(1024 to 58, seen.last())

        // Simulates a denser image that must step down resolution to 800px to fit <= 240KB
        val seenDownscale = mutableListOf<Pair<Int, Int>>()
        val downscaled = chooseBestCompressedAttempt(compact, originalBytes = 2 * 1024 * 1024L) { edge, quality ->
            seenDownscale += edge to quality
            ByteArray(edge * quality * 6)
        }
        assertTrue(downscaled != null && downscaled.size <= compact.maxBytes)
        assertEquals(800 to 50, seenDownscale.last())

        // If nothing fits budget, still returns smallest strictly smaller than original
        val fallback = chooseBestCompressedAttempt(compact, originalBytes = 1_000_000L) { edge, quality ->
            ByteArray(300_000 + edge * 10 + quality * 100)
        }
        assertTrue(fallback != null && fallback.size < 1_000_000)

        // If every attempt is larger than original, returns null so original file is kept
        val keptOriginal = chooseBestCompressedAttempt(compact, originalBytes = 250_000L) { _, _ ->
            ByteArray(300_000)
        }
        assertNull(keptOriginal)

        // Serialization round-trip smoke check
        val encoded = Json.encodeToString(WorkshopReferenceUploadCompression.serializer(), WorkshopReferenceUploadCompression.BALANCED)
        assertEquals("\"BALANCED\"", encoded)
    }
}
