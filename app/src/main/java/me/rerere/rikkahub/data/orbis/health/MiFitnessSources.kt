package me.rerere.rikkahub.data.orbis.health

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/** These roots are supplied only by the fixed reader, never by an AI, Binder caller or user path. */
internal data class MiFitnessSourceRoot(val packageName: String, val directory: File)

internal data class MiFitnessSource(
    val packageName: String,
    val account: String,
    val region: String,
    val file: File,
) {
    // Keep the exact legacy wearable identity; filesystem aliases are not account identities.
    val binding: String = MessageDigest.getInstance("SHA-256")
        .digest("$packageName/$account/$region".toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

internal val miFitnessPackages = listOf("com.xiaomi.wearable", "com.mi.health")

internal fun validateMiFitnessBinding(binding: String) {
    require(binding.isEmpty() || binding.matches(Regex("[0-9a-f]{64}"))) { "health_mi_format" }
}

/** Only the known account/region/fitness_summary layout is considered. No fitness_data scan. */
internal fun discoverMiFitnessSources(roots: List<MiFitnessSourceRoot>): List<MiFitnessSource> {
    val found = mutableListOf<MiFitnessSource>()
    for (entry in roots) {
        require(entry.packageName in miFitnessPackages) { "health_mi_format" }
        if (!entry.directory.isDirectory) continue
        check(entry.directory.canRead()) { "health_mi_unavailable" }
        // The root itself may be a trusted /data/data or /proc/1/root alias. Nested aliases
        // must not redirect an account, region or database to another identity or location.
        val root = entry.directory.canonicalFile
        for (account in root.listFiles() ?: error("health_mi_unavailable")) {
            if (!account.isDirectory || !account.name.matches(Regex("[0-9]{1,24}"))) continue
            check(account.canonicalFile == File(root, account.name)) { "health_mi_format" }
            for (region in account.listFiles() ?: error("health_mi_unavailable")) {
                if (!region.isDirectory || !region.name.matches(Regex("[A-Za-z0-9_-]{1,16}"))) continue
                check(region.canonicalFile == File(account, region.name)) { "health_mi_format" }
                val file = File(region, "fitness_summary")
                if (!file.isFile) continue
                check(file.canonicalFile == file) { "health_mi_format" }
                check(file.canRead()) { "health_mi_unavailable" }
                val source = MiFitnessSource(entry.packageName, account.name, region.name, file)
                // Multiple allowed mount aliases for one database are not multiple accounts.
                // Different logical identities must remain ambiguous even if hard-linked.
                if (found.none { it.binding == source.binding && Files.isSameFile(it.file.toPath(), file.toPath()) }) {
                    found += source
                }
            }
        }
    }
    return found
}

internal fun selectMiFitnessSource(sources: List<MiFitnessSource>, expectedBinding: String = ""): MiFitnessSource {
    validateMiFitnessBinding(expectedBinding)
    if (expectedBinding.isNotEmpty()) {
        val matching = sources.filter { it.binding == expectedBinding }
        check(matching.isNotEmpty()) { "health_mi_binding_changed" }
        check(matching.size == 1) { "health_mi_multiple_accounts" }
        return matching.single()
    }
    check(sources.isNotEmpty()) { "health_mi_source_missing" }
    check(sources.size == 1) { "health_mi_multiple_accounts" }
    return sources.single()
}
