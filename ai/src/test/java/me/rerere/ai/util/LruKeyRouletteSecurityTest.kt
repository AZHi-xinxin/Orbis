package me.rerere.ai.util

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LruKeyRouletteSecurityTest {
    @Test fun persistsOnlySaltedDigestsAndPurgesLegacyPlaintextCache() {
        val root = Files.createTempDirectory("lru-key-roulette-test").toFile()
        try {
            val cacheDir = File(root, "cache").apply { mkdirs() }
            val noBackupDir = File(root, "no_backup").apply { mkdirs() }
            val legacyFile = File(cacheDir, "lru_key_roulette.json")
            legacyFile.writeText("""{"openai-1":{"sk-legacy-secret-1234567890":1700000000000}}""")
            assertTrue(legacyFile.exists())

            var now = 1_700_000_000_000L
            val roulette = createLruKeyRouletteForDirectories(cacheDir, noBackupDir) { now }
            // Constructor alone must purge legacy plaintext file immediately.
            assertFalse("Legacy plaintext cache must be purged on init", legacyFile.exists())

            val keys = "sk-alpha-secret-111, sk-beta-secret-222, sk-gamma-secret-333"
            assertEquals("sk-alpha-secret-111", roulette.next(keys, "provider-a"))
            now += 1_000L
            assertEquals("sk-beta-secret-222", roulette.next(keys, "provider-a"))
            now += 1_000L
            assertEquals("sk-gamma-secret-333", roulette.next(keys, "provider-a"))
            now += 1_000L
            // Least recently used wraps back to alpha.
            assertEquals("sk-alpha-secret-111", roulette.next(keys, "provider-a"))

            val hashedFile = File(cacheDir, "lru_key_roulette_v2.json")
            assertTrue("Hashed v2 cache should exist", hashedFile.isFile)
            val persisted = hashedFile.readText(Charsets.UTF_8)
            for (secret in listOf("sk-alpha-secret-111", "sk-beta-secret-222", "sk-gamma-secret-333", "sk-alpha", "sk-beta", "sk-gamma", "secret", "sk-legacy")) {
                assertFalse("Persisted cache must never contain secret fragment '$secret'", persisted.contains(secret))
            }
            val parsed = kotlinx.serialization.json.Json.parseToJsonElement(persisted) as kotlinx.serialization.json.JsonObject
            val providerEntries = parsed["provider-a"] as kotlinx.serialization.json.JsonObject
            assertEquals(3, providerEntries.size)
            assertTrue(providerEntries.keys.all { it.matches(Regex("[a-f0-9]{64}")) })
            assertFalse("Legacy file must never be recreated", legacyFile.exists())

            // Salt lives strictly under noBackupDir, never cacheDir.
            val saltFile = File(noBackupDir, "lru_key_roulette_v2.salt")
            assertTrue("Salt file should exist in noBackupDir", saltFile.isFile)
            assertEquals(64, saltFile.readText(Charsets.UTF_8).trim().length)
            assertFalse(File(cacheDir, "lru_key_roulette_v2.salt").exists())

            // Recreating a fresh instance against the same dirs preserves LRU order.
            now += 1_000L
            val reloaded = createLruKeyRouletteForDirectories(cacheDir, noBackupDir) { now }
            assertEquals("sk-beta-secret-222", reloaded.next(keys, "provider-a"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun fallsBackToMemoryOnlyWhenNoBackupDirUnavailableWithoutWritingPlaintext() {
        val root = Files.createTempDirectory("lru-key-roulette-mem").toFile()
        try {
            val cacheDir = File(root, "cache").apply { mkdirs() }
            var now = 1_700_000_000_000L
            val roulette = createLruKeyRouletteForDirectories(cacheDir, noBackupDir = null) { now }
            val keys = "sk-one-secret, sk-two-secret"
            assertEquals("sk-one-secret", roulette.next(keys, "p1"))
            now += 100L
            assertEquals("sk-two-secret", roulette.next(keys, "p1"))
            now += 100L
            assertEquals("sk-one-secret", roulette.next(keys, "p1"))
            assertFalse(File(cacheDir, "lru_key_roulette.json").exists())
            assertFalse(File(cacheDir, "lru_key_roulette_v2.json").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun expiresOldEntriesAfter24HoursAndPrunesInactiveProviders() {
        val root = Files.createTempDirectory("lru-key-roulette-exp").toFile()
        try {
            val cacheDir = File(root, "cache").apply { mkdirs() }
            val noBackupDir = File(root, "no_backup").apply { mkdirs() }
            var now = 1_700_000_000_000L
            val roulette = createLruKeyRouletteForDirectories(cacheDir, noBackupDir) { now }

            assertEquals("sk-old-1", roulette.next("sk-old-1, sk-old-2", "old-provider"))
            assertEquals("sk-a", roulette.next("sk-a, sk-b", "active-provider"))

            // Advance 25 hours so old-provider and active-provider's old entry both expire.
            now += 25L * 60 * 60 * 1000L
            assertEquals("sk-a", roulette.next("sk-a, sk-b", "active-provider"))
            val text = File(cacheDir, "lru_key_roulette_v2.json").readText(Charsets.UTF_8)
            assertFalse("Expired inactive provider should be pruned", text.contains("old-provider"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun continuesRotatingInMemoryWhenCacheWriteFailsAndFlushesOnceWritable() {
        val root = Files.createTempDirectory("lru-key-roulette-fail").toFile()
        try {
            // Create a regular file at cacheDir path so writing cache files fails while noBackupDir works.
            val blockedCacheDir = File(root, "cache-blocked").apply { writeText("not-a-dir") }
            val noBackupDir = File(root, "no_backup").apply { mkdirs() }
            var now = 1_700_000_000_000L
            val roulette = createLruKeyRouletteForDirectories(blockedCacheDir, noBackupDir) { now }
            val keys = "sk-rot-a, sk-rot-b, sk-rot-c"

            assertEquals("sk-rot-a", roulette.next(keys, "p-write-fail"))
            now += 100L
            assertEquals("sk-rot-b", roulette.next(keys, "p-write-fail"))
            now += 100L
            assertEquals("sk-rot-c", roulette.next(keys, "p-write-fail"))
            now += 100L
            assertEquals("sk-rot-a", roulette.next(keys, "p-write-fail"))

            // Now make cacheDir writable again; next call persists progress so a fresh instance continues cleanly.
            assertTrue(blockedCacheDir.delete())
            assertTrue(blockedCacheDir.mkdirs())
            now += 100L
            assertEquals("sk-rot-b", roulette.next(keys, "p-write-fail"))
            assertTrue(File(blockedCacheDir, "lru_key_roulette_v2.json").isFile)

            now += 100L
            val reloaded = createLruKeyRouletteForDirectories(blockedCacheDir, noBackupDir) { now }
            assertEquals("sk-rot-c", reloaded.next(keys, "p-write-fail"))
        } finally {
            root.deleteRecursively()
        }
    }
}
