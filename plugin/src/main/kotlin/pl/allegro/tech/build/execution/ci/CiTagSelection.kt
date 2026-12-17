package pl.allegro.tech.build.execution.ci

import pl.allegro.tech.build.execution.ApiAccess
import pl.allegro.tech.build.execution.ExecutionContext
import pl.allegro.tech.build.execution.ProviderUnavailableException
import pl.allegro.tech.build.extension.TagLookup
import pl.allegro.tech.build.repository.Tags
import pl.allegro.tech.build.versioning.highestVersionTag
import pl.allegro.tech.build.versioning.versionTag

internal fun ExecutionContext.Ci.selectCiTags(
    spec: TagApiSpec,
    eventTagLabel: String,
    prefix: String,
    oldPrefix: String?,
    tagLookup: TagLookup,
    offline: Boolean,
    apiAccess: () -> ApiAccess,
): Tags {
    val eventTag = event.currentTag
    if (eventTag != null) {
        requireNotNull(versionTag(eventTag, prefix, oldPrefix)) {
            if (oldPrefix == null) {
                "${spec.providerName} $eventTagLabel '$eventTag' must match prefix '$prefix' and contain a SemVer version"
            } else {
                "${spec.providerName} $eventTagLabel '$eventTag' must match prefix '$prefix' (or oldPrefix '$oldPrefix') and contain a SemVer version"
            }
        }
        return Tags(eventTag, eventTag)
    }
    if (tagLookup != TagLookup.HIGHEST_GLOBAL) {
        throw ProviderUnavailableException("${spec.providerName} $tagLookup lookup is not supported yet")
    }
    if (offline) throw ProviderUnavailableException("Offline mode prevents CI tag API lookup")
    val tags = PaginatedTagClient(apiAccess(), spec).use { it.tags() }
    val exact = highestVersionTag(tags.filter { it.commit == metadata.revision }.map { it.name }, prefix, oldPrefix)
    val base = exact ?: highestVersionTag(tags.map { it.name }, prefix, oldPrefix)
    return Tags(exact?.name, base?.name)
}
