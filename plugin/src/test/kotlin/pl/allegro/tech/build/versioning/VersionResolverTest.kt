package pl.allegro.tech.build.versioning

import com.github.zafarkhaja.semver.Version
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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
    ) = VersionResolver(metadata, initialVersion, initialVersionOverride, config)

    @Test
    fun `version contract covers exact tags initial versions increments and prereleases`() {
        data class Case(
            val exact: String?, val base: String?, val increment: Increment,
            val current: String, val next: String, val snapshot: Boolean,
        )
        val cases = listOf(
            Case("v1.2.3", "v9.0.0", Increment.PATCH, "1.2.3", "1.2.4", snapshot = false),
            Case("v2.0.0-rc.1+build.7", null, Increment.MINOR, "2.0.0-rc.1+build.7", "2.1.0", snapshot = false),
            Case(null, null, Increment.MAJOR, "0.1.0-feature-foo-SNAPSHOT", "0.1.0", snapshot = true),
            Case(null, "v1.2.3", Increment.PATCH, "1.2.4-feature-foo-SNAPSHOT", "1.2.4", snapshot = true),
            Case(null, "v1.2.3", Increment.MINOR, "1.3.0-feature-foo-SNAPSHOT", "1.3.0", snapshot = true),
            Case(null, "v1.2.3", Increment.MAJOR, "2.0.0-feature-foo-SNAPSHOT", "2.0.0", snapshot = true),
            Case(null, "v2.0.0-rc.1+build.7", Increment.PATCH, "2.0.1-feature-foo-SNAPSHOT", "2.0.1", snapshot = true),
        )
        for (case in cases) {
            val result = resolver(config.copy(increment = case.increment)).resolve(Tags(case.exact, case.base))
            assertEquals(case.current, result.currentVersion, case.toString())
            assertEquals(Version.parse(case.next), result.nextVersion, case.toString())
            assertEquals(Version.parse((case.exact ?: case.base)?.removePrefix("v") ?: "0.1.0"), result.baseVersion)
            assertEquals(case.snapshot, result.snapshot, case.toString())
            assertEquals(case.exact, result.releaseTag)
            assertEquals(metadata.revision, result.revision)
        }
        assertEquals("1.10.0", highestVersionTag(listOf("junk", "v1.9.0", "v1.10.0-rc.1", "v1.10.0"), "v")?.version.toString())
        assertEquals("v1.2.3+z", highestVersionTag(listOf("v1.2.3+z", "v1.2.3+a"), "v")?.name)
    }

    @Test
    fun `custom formatting receives position and sanitization follows snapshot decoration`() {
        val custom = config.copy(versionCreator = VersionCreator { version, position ->
            assertEquals(metadata.revision, position.revision)
            "$version/${position.branch}/${position.shortRevision}"
        })
        val tags = Tags(null, "v1.2.3")
        assertEquals("1.2.4-feature-foo-0123456-SNAPSHOT", resolver(custom).resolve(tags).currentVersion)
        assertEquals("1.2.4/feature/foo/0123456-SNAPSHOT", resolver(custom.copy(sanitize = false)).resolve(tags).currentVersion)
        val exact = config.copy(versionCreator = VersionCreator { _, _ -> error("Exact tags must bypass formatting") })
        assertEquals("1.2.3", resolver(exact).resolve(Tags("v1.2.3", null)).currentVersion)
        assertFailsWith<IllegalArgumentException> { resolver(config, initialVersion = "1.0.0.beta.1").resolve(tags) }
    }

    @Test
    fun `initial version override takes precedence and remains validated on tagged builds`() {
        val main = RepositoryMetadata("revision", "main", "main")
        fun withOverride(override: String?) = resolver(mainConfig, "0.2.0", override, main)

        assertEquals("0.2.0-SNAPSHOT", withOverride(null).resolve(Tags(null, null)).currentVersion)
        assertEquals("0.3.0-SNAPSHOT", withOverride("0.3.0").resolve(Tags(null, null)).currentVersion)
        assertFailsWith<IllegalArgumentException> {
            withOverride("invalid").resolve(Tags("v1.2.3", "v1.2.3"))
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
