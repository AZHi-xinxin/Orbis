package me.rerere.rikkahub.data.orbis.agentwork

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Uses real AtomicFile persistence, isolated from every normal assistant grant file. */
@RunWith(AndroidJUnit4::class)
class PhoneGrantsSelectionDeviceTest {
    private lateinit var testRoot: File
    private lateinit var context: Context

    @Before
    fun createIsolatedStorage() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        check(target.packageName == "org.orbis.agent.bodylab")
        check(
            android.os.Build.FINGERPRINT.startsWith("google/sdk_gphone") ||
                android.os.Build.FINGERPRINT.startsWith("Android/sdk")
        )
        testRoot = File(target.noBackupFilesDir, "phone-grants-selection-test-${UUID.randomUUID()}")
        check(testRoot.mkdir())
        context = object : ContextWrapper(target) {
            override fun getNoBackupFilesDir(): File = testRoot
        }
    }

    @After
    fun removeOnlyThisTestStorage() {
        if (::testRoot.isInitialized) {
            assertTrue("Synthetic grant directory must be removed", testRoot.deleteRecursively())
        }
    }

    @Test
    fun moreThanFiftySelectionsPersistAcrossStoreRecreation() {
        val expected = packages("many", 120)
        PhoneGrants(context, "synthetic-owner").set(expected)

        assertEquals(expected, PhoneGrants(context, "synthetic-owner").read())
        val stored = Json.decodeFromString<List<String>>(grantFile("synthetic-owner").readText())
        assertEquals(expected.sorted(), stored)
        assertEquals(120, stored.size)
    }

    @Test
    fun legacyArrayRemainsReadableAndOtherAssistantIsUnchanged() {
        val legacyPackages = listOf("com.example.legacy.one", "com.example.legacy.two")
        val legacy = grantFile("legacy-owner")
        check(legacy.parentFile!!.mkdirs())
        legacy.writeText(Json.encodeToString(legacyPackages))
        val before = legacy.readBytes()

        assertEquals(legacyPackages.toSet(), PhoneGrants(context, "legacy-owner").read())
        PhoneGrants(context, "new-owner").updateSelection(packages("new", 120), selected = true)

        assertArrayEquals(before, legacy.readBytes())
        assertEquals(legacyPackages.toSet(), PhoneGrants(context, "legacy-owner").read())
        assertEquals(packages("new", 120), PhoneGrants(context, "new-owner").read())
    }

    @Test
    fun selectingAndClearingVisibleBatchPreservesHiddenGrants() {
        val hidden = setOf("com.example.hidden.retained", "com.example.unlisted.retained")
        val visible = packages("visible", 120)
        val store = PhoneGrants(context, "batch-owner")
        store.set(hidden + visible.first())

        assertEquals(hidden + visible, store.updateSelection(visible, selected = true))
        assertEquals(hidden + visible, PhoneGrants(context, "batch-owner").read())
        assertEquals(hidden, store.updateSelection(visible, selected = false))
        assertEquals(hidden, PhoneGrants(context, "batch-owner").read())
        assertEquals(hidden, store.updateSelection(emptySet(), selected = false))
    }

    @Test
    fun staleStoreUsesCurrentSelectionWithoutRevivingRevokedGrants() {
        val owner = "stale-owner"
        val revoked = "com.example.revoked"
        val visible = "com.example.visible"
        val hidden = "com.example.hidden"
        val newlyAdded = "com.example.otherwindow"
        val firstWindow = PhoneGrants(context, owner)
        val secondWindow = PhoneGrants(context, owner)
        firstWindow.set(setOf(revoked, visible, hidden))
        val oldView = firstWindow.read()
        assertTrue(revoked in oldView)

        secondWindow.updateSelection(setOf(revoked), selected = false)
        secondWindow.updateSelection(setOf(newlyAdded), selected = true)
        assertEquals(
            setOf(hidden, newlyAdded),
            firstWindow.updateSelection(setOf(visible), selected = false)
        )

        val persisted = PhoneGrants(context, owner).read()
        assertEquals(setOf(hidden, newlyAdded), persisted)
        assertFalse(revoked in persisted)
        assertFalse(visible in persisted)
    }

    @Test
    fun concurrentStoresRetainBothDisjointSelectionBatches() {
        val owner = "concurrent-owner"
        val firstBatch = packages("first", 60)
        val secondBatch = packages("second", 60)
        val original = setOf("com.example.original")
        val first = PhoneGrants(context, owner)
        val second = PhoneGrants(context, owner)
        first.set(original)
        assertEquals(original, first.read())
        assertEquals(original, second.read())
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val futures = listOf(first to firstBatch, second to secondBatch).map { (store, batch) ->
                executor.submit(Callable {
                    ready.countDown()
                    check(start.await(5, TimeUnit.SECONDS))
                    store.updateSelection(batch, selected = true)
                })
            }
            assertTrue("Both workers must be ready", ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            futures.forEach { it.get(10, TimeUnit.SECONDS) }

            assertEquals(original + firstBatch + secondBatch, PhoneGrants(context, owner).read())
        } finally {
            start.countDown()
            executor.shutdownNow()
            assertTrue("Grant workers must stop before cleanup", executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    private fun grantFile(owner: String): File = File(testRoot, "phone-control/$owner.json")

    private fun packages(group: String, count: Int): Set<String> =
        (1..count).mapTo(linkedSetOf()) { "com.example.$group.app$it" }
}
