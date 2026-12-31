package me.rerere.ai.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FileEncoderCacheTest {
    @Test
    fun `cache hits reuse encoded payload and evicts oldest beyond budget`() {
        EncodedImageFileCache.clear()
        val k1 = EncodedImageCacheKey("/tmp/a.jpg", 100L, 5000L, 10_000, 5_000_000L, 85)
        val k2 = EncodedImageCacheKey("/tmp/b.jpg", 200L, 6000L, 10_000, 5_000_000L, 85)
        EncodedImageFileCache.put(k1, "BASE64_A" to "image/jpeg")
        EncodedImageFileCache.put(k2, "BASE64_B" to "image/jpeg")

        assertEquals("BASE64_A" to "image/jpeg", EncodedImageFileCache.get(k1))
        assertEquals("BASE64_B" to "image/jpeg", EncodedImageFileCache.get(k2))
        assertEquals(2, EncodedImageFileCache.size())

        // Changing mtime produces a distinct key (cache miss)
        val k1Modified = k1.copy(lastModified = 101L)
        assertNull(EncodedImageFileCache.get(k1Modified))

        // Oversized single entry (>6MiB chars) is skipped rather than thrashing cache
        val hugeKey = EncodedImageCacheKey("/tmp/huge.jpg", 300L, 9_000_000L, 10_000, 5_000_000L, 85)
        EncodedImageFileCache.put(hugeKey, "X".repeat(6 * 1024 * 1024 + 1) to "image/jpeg")
        assertNull(EncodedImageFileCache.get(hugeKey))
        assertEquals(2, EncodedImageFileCache.size())

        EncodedImageFileCache.clear()
        assertEquals(0, EncodedImageFileCache.size())
    }

    @Test
    fun `default pixel budget preserves tall phone screenshots while downsampling 12MP camera photos`() {
        // Tall phone screenshot (1272x2800 = 3.56MP) keeps 1:1 sharpness
        assertEquals(
            1,
            calculateImageInSampleSize(
                width = 1272,
                height = 2800,
                maxDimension = DEFAULT_IMAGE_MAX_DIMENSION,
                maxPixels = DEFAULT_IMAGE_MAX_PIXELS,
            ),
        )
        // 12MP phone camera photo (3072x4096 = 12.58MP) cleanly scales 2x to 1536x2048 (3.14MP)
        assertEquals(
            2,
            calculateImageInSampleSize(
                width = 3072,
                height = 4096,
                maxDimension = DEFAULT_IMAGE_MAX_DIMENSION,
                maxPixels = DEFAULT_IMAGE_MAX_PIXELS,
            ),
        )
    }
}
