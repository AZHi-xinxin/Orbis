package me.rerere.rikkahub.data.orbis.health

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** Pure discovery/selection tests. Every path is a synthetic temporary directory;
 * no Android root service, real account, SQLite database or health record is read. */
class MiFitnessSourcesTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun legacyWearableBindingStaysByteForByteCompatible() {
        val root = root("wearable")
        val file = summary(root, "123456789", "cn")

        val source = selectMiFitnessSource(discoverMiFitnessSources(listOf(root)))

        assertEquals("com.xiaomi.wearable", source.packageName)
        assertEquals("123456789", source.account)
        assertEquals("cn", source.region)
        assertEquals(file.canonicalFile, source.file.canonicalFile)
        // Existing identity format: UTF-8 com.xiaomi.wearable/<account>/<region>.
        assertEquals("f5158da13421a809162f5333325c54a31a866a11a497d295472bba587e299950", source.binding)
    }

    @Test
    fun miHealthOnlyInstallationIsDiscoveredWithItsOwnPackageIdentity() {
        val root = root("health", MI_HEALTH)
        val file = summary(root, "123456789", "cn")

        val source = selectMiFitnessSource(discoverMiFitnessSources(listOf(root)))

        assertEquals(MI_HEALTH, source.packageName)
        assertEquals(file.canonicalFile, source.file.canonicalFile)
        assertEquals("54e5979dbf8ea9b2e81731f6623a760108c1ef8ec1efd19fa0935b84320e0473", source.binding)
    }

    @Test
    fun twoPackagesAreAmbiguousUntilAnExistingBindingSelectsTheOriginal() {
        val wearable = root("wearable")
        val health = root("health", MI_HEALTH)
        val original = summary(wearable, "123456789", "cn")
        summary(health, "123456789", "cn")
        val old = selectMiFitnessSource(discoverMiFitnessSources(listOf(wearable)))
        val sources = discoverMiFitnessSources(listOf(health, wearable))

        assertEquals(2, sources.size)
        assertEquals(2, sources.map { it.binding }.distinct().size)
        assertCode("health_mi_multiple_accounts") { selectMiFitnessSource(sources) }
        assertEquals(original.canonicalFile, selectMiFitnessSource(sources, old.binding).file.canonicalFile)
        assertEquals(old.binding, selectMiFitnessSource(sources.reversed(), old.binding).binding)
    }

    @Test
    fun disappearedBoundSourceNeverSwitchesToTheRemainingPackage() {
        val wearable = root("wearable")
        val health = root("health", MI_HEALTH)
        val original = summary(wearable, "123456789", "cn")
        val old = selectMiFitnessSource(discoverMiFitnessSources(listOf(wearable)))
        summary(health, "123456789", "cn")
        assertTrue(original.delete())
        val remaining = discoverMiFitnessSources(listOf(wearable, health))

        assertEquals(MI_HEALTH, remaining.single().packageName)
        assertCode("health_mi_binding_changed") { selectMiFitnessSource(remaining, old.binding) }
        assertCode("health_mi_binding_changed") { selectMiFitnessSource(emptyList(), old.binding) }
    }

    @Test
    fun distinctAccountsAndRegionsStaySeparateAndCanBeSelectedPrecisely() {
        val root = root("wearable")
        summary(root, "1", "cn")
        summary(root, "1", "US")
        summary(root, "2", "cn")
        val sources = discoverMiFitnessSources(listOf(root))

        assertEquals(3, sources.size)
        assertEquals(setOf("1/cn", "1/US", "2/cn"), sources.map { "${it.account}/${it.region}" }.toSet())
        assertCode("health_mi_multiple_accounts") { selectMiFitnessSource(sources) }
        sources.forEach { source ->
            assertEquals(source.file.canonicalFile, selectMiFitnessSource(sources, source.binding).file.canonicalFile)
        }
    }

    @Test
    fun repeatedAndCanonicalAliasRootsProduceOneCandidate() {
        val root = root("wearable")
        val file = summary(root, "123456789", "cn")
        val alias = File(temporary.root, "wearable-alias")
        Files.createSymbolicLink(alias.toPath(), root.directory.toPath())
        val aliasRoot = MiFitnessSourceRoot(root.packageName, alias)

        val sources = discoverMiFitnessSources(listOf(root, aliasRoot, root, aliasRoot))

        assertEquals(1, sources.size)
        assertEquals(file.canonicalFile, selectMiFitnessSource(sources).file.canonicalFile)
        assertEquals("f5158da13421a809162f5333325c54a31a866a11a497d295472bba587e299950", sources.single().binding)
    }

    @Test
    fun sameLogicalBindingAtTwoDifferentPhysicalRootsIsNotSilentlyDeduplicated() {
        val first = root("first")
        val second = root("second")
        summary(first, "1", "cn")
        summary(second, "1", "cn")
        val sources = discoverMiFitnessSources(listOf(first, second))

        assertEquals(2, sources.size)
        assertEquals(1, sources.map { it.binding }.distinct().size)
        assertCode("health_mi_multiple_accounts") { selectMiFitnessSource(sources) }
        assertCode("health_mi_multiple_accounts") { selectMiFitnessSource(sources, sources.first().binding) }
    }

    @Test
    fun accountSymlinkCannotEscapeTheDeclaredRoot() {
        val root = root("wearable")
        val outside = temporary.newFolder("outside-account")
        val outsideSummary = File(outside, "cn/fitness_summary").apply {
            parentFile!!.mkdirs(); writeText("synthetic external account")
        }
        Files.createSymbolicLink(File(root.directory, "123").toPath(), outside.toPath())

        assertCode("health_mi_format") { discoverMiFitnessSources(listOf(root)) }
        assertEquals("synthetic external account", outsideSummary.readText())
    }

    @Test
    fun regionSymlinkCannotEscapeItsAccountDirectory() {
        val root = root("wearable")
        val account = File(root.directory, "123").apply { mkdirs() }
        val outside = temporary.newFolder("outside-region")
        val outsideSummary = File(outside, "fitness_summary").apply { writeText("synthetic external region") }
        Files.createSymbolicLink(File(account, "cn").toPath(), outside.toPath())

        assertCode("health_mi_format") { discoverMiFitnessSources(listOf(root)) }
        assertEquals("synthetic external region", outsideSummary.readText())
    }

    @Test
    fun summarySymlinkCannotEscapeEvenToAPrefixSimilarDirectory() {
        val root = root("wearable")
        val region = File(root.directory, "123/cn").apply { mkdirs() }
        val outside = temporary.newFolder("wearable-other")
        val outsideSummary = File(outside, "fitness_summary").apply { writeText("synthetic external file") }
        Files.createSymbolicLink(File(region, "fitness_summary").toPath(), outsideSummary.toPath())

        assertCode("health_mi_format") { discoverMiFitnessSources(listOf(root)) }
        assertEquals("synthetic external file", outsideSummary.readText())
    }

    @Test
    fun rawFitnessDataAndSummaryDirectoriesAreNotSources() {
        val root = root("wearable")
        val raw = File(root.directory, "1/cn/fitness_data").apply {
            parentFile!!.mkdirs(); writeText("synthetic raw data must not be selected")
        }
        File(root.directory, "2/cn/fitness_summary").mkdirs()

        assertTrue(discoverMiFitnessSources(listOf(root)).isEmpty())
        assertEquals("synthetic raw data must not be selected", raw.readText())
        val valid = summary(root, "3", "cn")
        assertEquals(valid.canonicalFile, selectMiFitnessSource(discoverMiFitnessSources(listOf(root))).file.canonicalFile)
    }

    @Test
    fun accountAndRegionNamesUseTheExactSupportedBoundaries() {
        val root = root("wearable")
        val longAccount = "9".repeat(24)
        val longRegion = "Ab0_-" + "x".repeat(11)
        summary(root, "0", "A")
        summary(root, longAccount, longRegion)
        summary(root, "9".repeat(25), "cn")
        summary(root, "account", "cn")
        summary(root, "-1", "cn")
        summary(root, "１２３", "cn")
        summary(root, "3", "a".repeat(17))
        summary(root, "4", "cn.cn")
        summary(root, "5", "中文")
        summary(root, "6", "cn region")

        val sources = discoverMiFitnessSources(listOf(root))

        assertEquals(setOf("0/A", "$longAccount/$longRegion"), sources.map { "${it.account}/${it.region}" }.toSet())
    }

    @Test
    fun noSourceAndMalformedBindingHaveExplicitErrors() {
        assertCode("health_mi_source_missing") { selectMiFitnessSource(emptyList()) }
        val root = root("wearable")
        summary(root, "1", "cn")
        val sources = discoverMiFitnessSources(listOf(root))
        for (invalid in listOf(" ", "a".repeat(63), "a".repeat(65), "A".repeat(64), "g".repeat(64), "0".repeat(64) + "\n")) {
            assertCode("health_mi_format") { selectMiFitnessSource(sources, invalid) }
        }
        assertCode("health_mi_binding_changed") { selectMiFitnessSource(sources, "0".repeat(64)) }
    }

    @Test
    fun unknownPackagesAndMissingRootsCannotContributeCandidates() {
        val unknown = root("unknown", "com.example.synthetic")
        summary(unknown, "123456789", "cn")
        val missing = MiFitnessSourceRoot(MI_HEALTH, File(temporary.root, "does-not-exist"))

        assertCode("health_mi_format") { discoverMiFitnessSources(listOf(unknown, missing)) }
        assertTrue(discoverMiFitnessSources(listOf(missing)).isEmpty())
        assertCode("health_mi_source_missing") { selectMiFitnessSource(discoverMiFitnessSources(listOf(missing))) }
    }

    private fun root(name: String, packageName: String = "com.xiaomi.wearable") =
        MiFitnessSourceRoot(packageName, temporary.newFolder(name))

    private fun summary(root: MiFitnessSourceRoot, account: String, region: String): File =
        File(root.directory, "$account/$region/fitness_summary").apply {
            check(parentFile!!.mkdirs() || parentFile!!.isDirectory)
            writeText("synthetic summary marker")
        }

    private fun assertCode(code: String, action: () -> Any?) {
        val error = runCatching(action).exceptionOrNull()
        assertNotNull("Expected $code", error)
        assertEquals(code, error!!.message)
    }

    private companion object { const val MI_HEALTH = "com.mi.health" }
}
