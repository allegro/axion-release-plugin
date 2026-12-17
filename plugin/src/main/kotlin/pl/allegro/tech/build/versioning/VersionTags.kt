package pl.allegro.tech.build.versioning

import com.github.zafarkhaja.semver.Version

internal fun versionTag(tag: String?, prefix: String, oldPrefix: String? = null): VersionTag? =
    tag?.let { parseVersionTag(it, prefixes(prefix, oldPrefix))?.tag }

internal fun versionTags(tags: Iterable<String>, prefix: String, oldPrefix: String? = null): List<VersionTag> {
    val allowedPrefixes = prefixes(prefix, oldPrefix)
    return tags.mapNotNull { parseVersionTag(it, allowedPrefixes)?.tag }
}

internal fun highestVersionTag(tags: Iterable<String>, prefix: String, oldPrefix: String? = null): VersionTag? {
    val allowedPrefixes = prefixes(prefix, oldPrefix)
    return tags.asSequence()
        .mapNotNull { parseVersionTag(it, allowedPrefixes) }
        .maxWithOrNull(
            Comparator<MatchedVersionTag> { left, right ->
                left.tag.version.compareToIgnoreBuildMetadata(right.tag.version)
            }
                .thenBy { if (it.primaryPrefix) 1 else 0 }
                .thenBy { it.tag.name }
        )
        ?.tag
}

private data class MatchedVersionTag(
    val tag: VersionTag,
    val primaryPrefix: Boolean,
)

private fun prefixes(prefix: String, oldPrefix: String?): List<String> =
    listOfNotNull(prefix, oldPrefix).distinct()

private fun parseVersionTag(tag: String, prefixes: List<String>): MatchedVersionTag? {
    for ((index, candidatePrefix) in prefixes.withIndex()) {
        if (!tag.startsWith(candidatePrefix)) continue
        val version = Version.tryParse(tag.removePrefix(candidatePrefix)).orElse(null) ?: continue
        return MatchedVersionTag(VersionTag(tag, version), primaryPrefix = index == 0)
    }
    return null
}
