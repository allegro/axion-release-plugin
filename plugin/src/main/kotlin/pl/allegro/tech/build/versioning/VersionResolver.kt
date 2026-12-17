package pl.allegro.tech.build.versioning

import com.github.zafarkhaja.semver.Version
import pl.allegro.tech.build.VersionInfo
import pl.allegro.tech.build.extension.Increment
import pl.allegro.tech.build.extension.Position
import pl.allegro.tech.build.repository.RepositoryMetadata
import pl.allegro.tech.build.repository.Tags

internal data class ResolvedVersion(
    val versionInfo: VersionInfo,
    val previousVersion: String?,
)

internal class VersionResolver(
    private val metadata: RepositoryMetadata,
    initialVersion: String,
    initialVersionOverride: String?,
    private val branchConfig: BranchConfig,
    private val oldPrefix: String? = null,
    private val forceVersionOverride: String? = null,
) {
    private val initialVersion = initialVersionOverride ?: initialVersion

    fun resolve(tags: Tags): ResolvedVersion {
        val initial = Version.tryParse(initialVersion).orElseThrow {
            IllegalArgumentException("tagline.initialVersion must be a SemVer version: $initialVersion")
        }
        val forced = forceVersionOverride?.let { raw ->
            Version.tryParse(raw).orElseThrow {
                IllegalArgumentException("tagline.forceVersion must be a SemVer version: $raw")
            }
        }
        val exact = parse(tags.exactTag, branchConfig.tagPrefix, oldPrefix)
        val base = exact ?: parse(tags.baseTag, branchConfig.tagPrefix, oldPrefix)
        val previousVersion = base?.version?.toString()
        val candidate = forced ?: if (base == null) initial else increment(base.version, branchConfig.increment)
        if (exact != null && forced == null) {
            return ResolvedVersion(
                versionInfo = VersionInfo(
                    currentVersion = exact.version.toString(),
                    nextVersion = candidate,
                    baseVersion = exact.version,
                    releaseTag = exact.name,
                    revision = metadata.revision,
                    branch = metadata.branch,
                    snapshot = false,
                ),
                previousVersion = previousVersion,
            )
        }
        val position = Position(metadata.revision, metadata.branch, onTag = exact != null)
        val decorated = branchConfig.versionCreator.create(candidate.toString(), position)
        require(decorated.isNotBlank()) { "tagline versionCreator must return a nonempty version" }
        val version = decorated + if (branchConfig.snapshot.enabled) branchConfig.snapshot.suffix else ""
        val current = if (branchConfig.sanitize) version.replace(SANITIZE_PATTERN, "-") else version
        return ResolvedVersion(
            versionInfo = VersionInfo(
                currentVersion = current,
                nextVersion = candidate,
                baseVersion = base?.version ?: initial,
                releaseTag = exact?.name,
                revision = metadata.revision,
                branch = metadata.branch,
                snapshot = branchConfig.snapshot.enabled,
            ),
            previousVersion = previousVersion,
        )
    }

    private fun parse(name: String?, prefix: String, oldPrefix: String?): VersionTag? {
        if (name == null) return null
        return requireNotNull(versionTag(name, prefix, oldPrefix)) {
            if (oldPrefix == null) "Tag $name does not match prefix '$prefix' and SemVer"
            else "Tag $name does not match prefix '$prefix' (or oldPrefix '$oldPrefix') and SemVer"
        }
    }

    private fun increment(version: Version, increment: Increment): Version = when (increment) {
        Increment.PATCH -> version.nextPatchVersion()
        Increment.MINOR -> version.nextMinorVersion()
        Increment.MAJOR -> version.nextMajorVersion()
    }

    private companion object {
        val SANITIZE_PATTERN = Regex("[^A-Za-z0-9._-]")
    }
}
