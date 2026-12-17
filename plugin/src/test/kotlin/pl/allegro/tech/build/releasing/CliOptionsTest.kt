package pl.allegro.tech.build.releasing

import com.github.zafarkhaja.semver.Version
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.gradle.api.GradleException
import org.gradle.testfixtures.ProjectBuilder
import pl.allegro.tech.build.ReleaseTask
import pl.allegro.tech.build.execution.ExecutionContext
import pl.allegro.tech.build.execution.ProviderUnavailableException
import pl.allegro.tech.build.extension.Backend
import pl.allegro.tech.build.repository.Adapters

class CliOptionsTest {
    @Test
    fun `boolean CLI flags accept empty true and false and reject invalid values`() {
        assertFalse(CliOptions.parseFlag("tagline.dryRun", null))
        assertTrue(CliOptions.parseFlag("tagline.dryRun", ""))
        assertTrue(CliOptions.parseFlag("tagline.dryRun", "true"))
        assertTrue(CliOptions.parseFlag("tagline.dryRun", "TRUE"))
        assertFalse(CliOptions.parseFlag("tagline.dryRun", "false"))
        assertFalse(CliOptions.parseFlag("tagline.dryRun", "FALSE"))

        for (invalid in listOf("1", "0", "yes", "no", " ")) {
            val error = assertFailsWith<IllegalArgumentException> {
                CliOptions.parseFlag("tagline.dryRun", invalid)
            }
            assertTrue(error.message!!.contains("tagline.dryRun"), error.message)
        }
    }

    @Test
    fun `forceVersion parsing validates SemVer and oldPrefix prioritizes Gradle property including empty string`() {
        assertNull(CliOptions.parseForceVersion(null))
        assertEquals(Version.parse("1.2.3-rc.1+build.4"), CliOptions.parseForceVersion("1.2.3-rc.1+build.4"))

        for (invalid in listOf("", "v1.2.3", "1.2", "invalid")) {
            val error = assertFailsWith<IllegalArgumentException> {
                CliOptions.parseForceVersion(invalid)
            }
            assertTrue(error.message!!.contains("tagline.forceVersion"), error.message)
        }

        assertNull(CliOptions.resolveOldPrefix(propertyValue = null, envValue = null))
        assertEquals("env-", CliOptions.resolveOldPrefix(propertyValue = null, envValue = "env-"))
        assertEquals("prop-", CliOptions.resolveOldPrefix(propertyValue = "prop-", envValue = "env-"))
        assertEquals("", CliOptions.resolveOldPrefix(propertyValue = "", envValue = "env-"))
        assertEquals("", CliOptions.resolveOldPrefix(propertyValue = null, envValue = ""))
    }

    @Test
    fun `SecretRedactor scrubs CI tokens Git passwords URL encoded secrets and embedded URL credentials`() {
        val git = GitAuthConfig(
            email = "bot@example.com",
            username = "release-bot",
            password = "p@ss/word!secret",
            signing = false,
            keyPath = "/tmp/key.asc",
            keyPassword = "gpg-key-secret",
        )
        assertFalse(git.toString().contains("p@ss/word!secret"), git.toString())
        assertFalse(git.toString().contains("gpg-key-secret"), git.toString())

        val redactor = SecretRedactor.from(
            environment = mapOf(
                "GH_TOKEN" to "ghp_super_secret_token",
                "GITHUB_TOKEN" to "ghp_super",
                "GITLAB_TOKEN" to "glpat-secret-123",
                "CI_JOB_TOKEN" to "ci-job-secret",
                "GITEA_TOKEN" to "gitea-secret-token",
                "EMPTY" to "",
            ),
            git = git,
            extraSecrets = listOf("", null, "Bearer ghp_super_secret_token"),
        )

        val basicToken = Base64.getEncoder().encodeToString("release-bot:p@ss/word!secret".toByteArray(StandardCharsets.UTF_8))
        val message = """
            Header Authorization: Bearer ghp_super_secret_token
            Basic Authorization: Basic $basicToken
            Fallback token: ghp_super and glpat-secret-123 and ci-job-secret and gitea-secret-token
            Encoded password: p%40ss%2Fword%21secret and raw p@ss/word!secret and gpg-key-secret
            Remote URL: https://release-bot:inline-url-secret@github.com/example/repo.git
            Token URL: https://oauth2-token-secret@gitlab.example.com/group/repo.git
        """.trimIndent()

        val redacted = redactor.redact(message)
        for (secret in listOf(
            "ghp_super_secret_token",
            "ghp_super",
            "glpat-secret-123",
            "ci-job-secret",
            "gitea-secret-token",
            "p@ss/word!secret",
            "p%40ss%2Fword%21secret",
            basicToken,
            "gpg-key-secret",
            "inline-url-secret",
            "oauth2-token-secret",
        )) {
            assertFalse(redacted.contains(secret), "Leaked '$secret' in:\n$redacted")
        }
        assertTrue(redacted.contains("https://release-bot:[redacted]@github.com/example/repo.git"), redacted)
        assertTrue(redacted.contains("https://[redacted]@gitlab.example.com/group/repo.git"), redacted)
        assertNull(redactor.redactOrNull(null))
    }

    @Test
    fun `ReleaseTask preflight enforces branch policy existing tag protection and offline rules`() {
        val tempDir = java.nio.file.Files.createTempDirectory("tagline-preflight-").toFile()
        try {
            val project = ProjectBuilder.builder().withProjectDir(tempDir).build()
            val baseConfig = ReleaseConfig(
                backend = Backend.JGIT,
                tagName = "v1.0.0",
                targetVersion = "1.0.0",
                isPrerelease = false,
                revision = "0123456789abcdef0123456789abcdef01234567",
                branch = "feature/foo",
                existingReleaseTag = null,
                releaseAllowed = false,
                forcedVersion = false,
                dryRun = false,
                localOnly = false,
                offline = false,
                annotationMessage = "Released version 1.0.0",
                requireAheadOfRemote = true,
                git = GitAuthConfig(null, null, null, signing = false, keyPath = null, keyPassword = null),
                environment = emptyMap(),
                repositoryDirectory = project.projectDir,
            )

            fun runPreflight(name: String, config: ReleaseConfig): GradleException {
                val task = project.tasks.register(name, ReleaseTask::class.java) {
                    configureFrom(config)
                }.get()
                return assertFailsWith<GradleException> { task.release() }
            }

            val branchDenied = runPreflight("releaseBranchDenied", baseConfig)
            assertTrue(branchDenied.message!!.contains("branch 'feature/foo'"), branchDenied.message)

            val detachedDenied = runPreflight("releaseDetachedDenied", baseConfig.copy(branch = null))
            assertTrue(detachedDenied.message!!.contains("detached HEAD or tag/release event"), detachedDenied.message)

            val existingDenied = runPreflight(
                "releaseExistingTag",
                baseConfig.copy(branch = "main", releaseAllowed = true, existingReleaseTag = "v0.9.0"),
            )
            assertTrue(existingDenied.message!!.contains("already has release tag 'v0.9.0'"), existingDenied.message)

            val sameForcedDenied = runPreflight(
                "releaseSameForcedTag",
                baseConfig.copy(
                    branch = "main",
                    releaseAllowed = true,
                    existingReleaseTag = "v1.0.0",
                    forcedVersion = true,
                ),
            )
            assertTrue(sameForcedDenied.message!!.contains("already has release tag 'v1.0.0'"), sameForcedDenied.message)

            val offlineDenied = runPreflight(
                "releaseOfflineDenied",
                baseConfig.copy(branch = "main", releaseAllowed = true, offline = true),
            )
            assertTrue(offlineDenied.message!!.contains("--offline"), offlineDenied.message)

            // With distinct forced version + offline + dryRun/localOnly, preflight passes and reaches the writer
            val passedPreflight = runPreflight(
                "releasePreflightPasses",
                baseConfig.copy(
                    branch = "main",
                    releaseAllowed = true,
                    existingReleaseTag = "v1.0.0-rc.1",
                    forcedVersion = true,
                    offline = true,
                    dryRun = true,
                ),
            )
            assertTrue(passedPreflight.message!!.contains("no Git repository (.git) found"), passedPreflight.message)

            // Strict CI fail-fast when ExecutionContext.Local carries fallbackFailure under Backend.AUTO && !localOnly
            val ciFailure = ProviderUnavailableException("GitHub event payload could not be parsed")
            val strictCiError = assertFailsWith<GradleException> {
                Adapters.releaseWriter(
                    backend = Backend.AUTO,
                    context = ExecutionContext.Local(executablePath = null, fallbackFailure = ciFailure),
                    directory = File(project.projectDir, "missing"),
                    localOnly = false,
                )
            }
            assertTrue(strictCiError.message!!.contains("GitHub event payload could not be parsed"), strictCiError.message)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
