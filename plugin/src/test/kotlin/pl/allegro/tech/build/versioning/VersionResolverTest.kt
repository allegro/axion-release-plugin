package pl.allegro.tech.build.versioning

import com.github.zafarkhaja.semver.Version
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import pl.allegro.tech.build.extension.Increment
import pl.allegro.tech.build.extension.TagLookup
import pl.allegro.tech.build.extension.VersionCreator
import pl.allegro.tech.build.extension.VersionCreatorType
import pl.allegro.tech.build.repository.RepositoryMetadata
import pl.allegro.tech.build.repository.Tags

class VersionResolverTest {
    private val metadata = RepositoryMetadata("0123456789", "feature/foo", "main")
    private val config = BranchConfig(
        tagPrefix = "v",
        increment = Increment.PATCH,
        tagLookup = TagLookup.HIGHEST_GLOBAL,
        sanitize = true,
        snapshot = SnapshotConfig(enabled = true, suffix = "-SNAPSHOT"),
        versionCreator = VersionCreatorType.VERSION_WITH_BRANCH,
        release = false,
    )
    private val mainConfig = config.copy(versionCreator = VersionCreatorType.VERSION)

    private fun resolver(
        config: BranchConfig,
        initialVersion: String = "0.1.0",
        initialVersionOverride: String? = null,
        metadata: RepositoryMetadata = this.metadata,
        oldPrefix: String? = null,
        forceVersionOverride: String? = null,
    ) = VersionResolver(metadata, initialVersion, initialVersionOverride, config, oldPrefix, forceVersionOverride)

    @Test
    fun `version contract covers exact tags initial versions increments and prereleases`() {
        data class Case(
            val exact: String?, val base: String?, val increment: Increment,
            val current: String, val next: String, val snapshot: Boolean, val previous: String?,
        )
        val cases = listOf(
            Case("v1.2.3", "v9.0.0", Increment.PATCH, "1.2.3", "1.2.4", snapshot = false, previous = "1.2.3"),
            Case("v2.0.0-rc.1+build.7", null, Increment.MINOR, "2.0.0-rc.1+build.7", "2.1.0", snapshot = false, previous = "2.0.0-rc.1+build.7"),
            Case(null, null, Increment.MAJOR, "0.1.0-feature-foo-SNAPSHOT", "0.1.0", snapshot = true, previous = null),
            Case(null, "v1.2.3", Increment.PATCH, "1.2.4-feature-foo-SNAPSHOT", "1.2.4", snapshot = true, previous = "1.2.3"),
            Case(null, "v1.2.3", Increment.MINOR, "1.3.0-feature-foo-SNAPSHOT", "1.3.0", snapshot = true, previous = "1.2.3"),
            Case(null, "v1.2.3", Increment.MAJOR, "2.0.0-feature-foo-SNAPSHOT", "2.0.0", snapshot = true, previous = "1.2.3"),
            Case(null, "v2.0.0-rc.1+build.7", Increment.PATCH, "2.0.1-feature-foo-SNAPSHOT", "2.0.1", snapshot = true, previous = "2.0.0-rc.1+build.7"),
        )
        for (case in cases) {
            val resolved = resolver(config.copy(increment = case.increment)).resolve(Tags(case.exact, case.base))
            val result = resolved.versionInfo
            assertEquals(case.current, result.currentVersion, case.toString())
            assertEquals(Version.parse(case.next), result.nextVersion, case.toString())
            assertEquals(Version.parse((case.exact ?: case.base)?.removePrefix("v") ?: "0.1.0"), result.baseVersion)
            assertEquals(case.snapshot, result.snapshot, case.toString())
            assertEquals(case.exact, result.releaseTag)
            assertEquals(metadata.revision, result.revision)
            assertEquals(case.previous, resolved.previousVersion, case.toString())
        }
        assertEquals("1.10.0", highestVersionTag(listOf("junk", "v1.9.0", "v1.10.0-rc.1", "v1.10.0"), "v")?.version.toString())
        assertEquals("v1.2.3+z", highestVersionTag(listOf("v1.2.3+z", "v1.2.3+a"), "v")?.name)
    }

    @Test
    fun `custom formatting receives position and sanitization follows snapshot decoration`() {
        val custom = config.copy(versionCreator = VersionCreator { version, position ->
            assertEquals(metadata.revision, position.revision)
            assertFalse(position.onTag)
            "$version/${position.branch}/${position.shortRevision}"
        })
        val tags = Tags(null, "v1.2.3")
        assertEquals("1.2.4-feature-foo-0123456-SNAPSHOT", resolver(custom).resolve(tags).versionInfo.currentVersion)
        assertEquals("1.2.4/feature/foo/0123456-SNAPSHOT", resolver(custom.copy(sanitize = false)).resolve(tags).versionInfo.currentVersion)
        val exact = config.copy(versionCreator = VersionCreator { _, _ -> error("Exact tags must bypass formatting") })
        assertEquals("1.2.3", resolver(exact).resolve(Tags("v1.2.3", null)).versionInfo.currentVersion)
        assertFailsWith<IllegalArgumentException> { resolver(config, initialVersion = "1.0.0.beta.1").resolve(tags) }
    }

    @Test
    fun `initial version override takes precedence and remains validated on tagged builds`() {
        val main = RepositoryMetadata("revision", "main", "main")
        fun withOverride(override: String?) = resolver(mainConfig, "0.2.0", override, main)

        assertEquals("0.2.0-SNAPSHOT", withOverride(null).resolve(Tags(null, null)).versionInfo.currentVersion)
        assertEquals("0.3.0-SNAPSHOT", withOverride("0.3.0").resolve(Tags(null, null)).versionInfo.currentVersion)
        assertFailsWith<IllegalArgumentException> {
            withOverride("invalid").resolve(Tags("v1.2.3", "v1.2.3"))
        }
    }

    @Test
    fun `oldPrefix matches custom and bare SemVer tags while preferring primary tagPrefix on ties`() {
        // Primary prefix 'v' wins over lexicographically higher 'xyz-' when SemVer is equal
        assertEquals(
            "v1.2.3",
            highestVersionTag(listOf("xyz-1.2.3", "v1.2.3"), prefix = "v", oldPrefix = "xyz-")?.name,
        )
        assertEquals(
            "v1.2.3",
            highestVersionTag(listOf("v1.2.3", "xyz-1.2.3"), prefix = "v", oldPrefix = "xyz-")?.name,
        )
        // Higher SemVer under oldPrefix still wins over lower SemVer under primary prefix
        assertEquals(
            "xyz-1.3.0",
            highestVersionTag(listOf("v1.2.3", "xyz-1.3.0"), prefix = "v", oldPrefix = "xyz-")?.name,
        )
        // Bare SemVer oldPrefix = "" (migrating 1.2.3 -> v1.2.4) and reverse (prefix = "", oldPrefix = "v")
        assertEquals(
            "1.2.3",
            highestVersionTag(listOf("junk", "1.2.3", "v1.1.0"), prefix = "v", oldPrefix = "")?.name,
        )
        assertEquals(
            "v1.2.3",
            highestVersionTag(listOf("1.2.3", "v1.2.3"), prefix = "v", oldPrefix = "")?.name,
        )
        assertEquals(
            "1.2.3",
            highestVersionTag(listOf("1.2.3", "v1.2.3"), prefix = "", oldPrefix = "v")?.name,
        )

        val releaseMain = mainConfig.copy(snapshot = SnapshotConfig(enabled = false, suffix = "-SNAPSHOT"), release = true)
        val mainMeta = RepositoryMetadata("abcdef123456", "main", "main")
        val migratedFromCustom = resolver(releaseMain, metadata = mainMeta, oldPrefix = "xyz-")
            .resolve(Tags(null, "xyz-1.2.3"))
        assertEquals("1.2.4", migratedFromCustom.versionInfo.currentVersion)
        assertEquals(Version.parse("1.2.4"), migratedFromCustom.versionInfo.nextVersion)
        assertEquals(Version.parse("1.2.3"), migratedFromCustom.versionInfo.baseVersion)
        assertNull(migratedFromCustom.versionInfo.releaseTag)
        assertEquals("1.2.3", migratedFromCustom.previousVersion)

        val migratedFromBare = resolver(releaseMain, metadata = mainMeta, oldPrefix = "")
            .resolve(Tags(null, "1.2.3"))
        assertEquals("1.2.4", migratedFromBare.versionInfo.currentVersion)
        assertEquals("1.2.3", migratedFromBare.previousVersion)
    }

    @Test
    fun `forceVersion sets candidate and nextVersion promotes tagged commits and validates SemVer`() {
        val releaseMain = mainConfig.copy(snapshot = SnapshotConfig(enabled = false, suffix = "-SNAPSHOT"), release = true)
        val mainMeta = RepositoryMetadata("abcdef123456", "main", "main")

        // Untagged commit forced to prerelease
        val prerelease = resolver(releaseMain, metadata = mainMeta, forceVersionOverride = "2.0.0-rc.1")
            .resolve(Tags(null, "v1.2.3"))
        assertEquals("2.0.0-rc.1", prerelease.versionInfo.currentVersion)
        assertEquals(Version.parse("2.0.0-rc.1"), prerelease.versionInfo.nextVersion)
        assertEquals(Version.parse("1.2.3"), prerelease.versionInfo.baseVersion)
        assertNull(prerelease.versionInfo.releaseTag)
        assertEquals("1.2.3", prerelease.previousVersion)

        // Tagged rc.1 commit promoted to 2.0.0
        var observedOnTag = false
        val trackingConfig = releaseMain.copy(versionCreator = VersionCreator { version, position ->
            observedOnTag = position.onTag
            version
        })
        val promoted = resolver(trackingConfig, metadata = mainMeta, forceVersionOverride = "2.0.0")
            .resolve(Tags("v2.0.0-rc.1", "v2.0.0-rc.1"))
        assertTrue(observedOnTag)
        assertEquals("2.0.0", promoted.versionInfo.currentVersion)
        assertEquals(Version.parse("2.0.0"), promoted.versionInfo.nextVersion)
        assertEquals(Version.parse("2.0.0-rc.1"), promoted.versionInfo.baseVersion)
        assertEquals("v2.0.0-rc.1", promoted.versionInfo.releaseTag)
        assertEquals("2.0.0-rc.1", promoted.previousVersion)
        assertFalse(promoted.versionInfo.snapshot)

        // Invalid SemVer fails even on tagged builds
        for (invalid in listOf("", "v2.0.0", "not-semver")) {
            assertFailsWith<IllegalArgumentException> {
                resolver(releaseMain, metadata = mainMeta, forceVersionOverride = invalid)
                    .resolve(Tags("v1.2.3", "v1.2.3"))
            }
        }
    }

    @Test
    fun `default branch detection prefers configuration then detected branch then main or master fallback`() {
        fun metadata(branch: String?, defaultBranch: String?) = RepositoryMetadata("revision", branch, defaultBranch)

        assertTrue(metadata("develop", "main").isDefaultBranch("develop"))
        assertFalse(metadata("main", "main").isDefaultBranch("develop"))
        assertTrue(metadata("trunk", "trunk").isDefaultBranch(null))
        assertFalse(metadata("main", "trunk").isDefaultBranch(null))
        assertTrue(metadata("main", null).isDefaultBranch(null))
        assertTrue(metadata("master", null).isDefaultBranch(null))
        assertFalse(metadata("feature/foo", null).isDefaultBranch(null))
        assertFalse(metadata(null, "main").isDefaultBranch("main"))
        assertFalse(metadata(null, null).isDefaultBranch(null))
    }

    @Test
    fun `enabled snapshot requires nonblank suffix`() {
        assertFailsWith<IllegalArgumentException> { config.copy(snapshot = SnapshotConfig(enabled = true, suffix = " ")) }
        config.copy(snapshot = SnapshotConfig(enabled = false, suffix = ""))
    }
}
