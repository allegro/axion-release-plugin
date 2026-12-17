package pl.allegro.tech.build.execution.local

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.revwalk.RevTag
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.transport.URIish
import org.gradle.api.GradleException
import pl.allegro.tech.build.releasing.GitAuthConfig
import pl.allegro.tech.build.releasing.ReleaseRequest
import pl.allegro.tech.build.releasing.SecretRedactor

class LocalReleaseWriterTest {
    private val noAuth = GitAuthConfig(
        email = "release-bot@example.com",
        username = null,
        password = null,
        signing = false,
        keyPath = null,
        keyPassword = null,
    )

    @Test
    fun `resolveTagger prioritizes explicit git email falls back to config or env and fails when missing`() {
        val baseRequest = sampleRequest(expectedRevision = "a".repeat(40), git = noAuth.copy(email = null, username = "ci-user"))

        val explicit = LocalReleaseSupport.resolveTagger(
            request = baseRequest.copy(git = baseRequest.git.copy(email = "explicit@example.com")),
            configName = "Config Name",
            configEmail = "config@example.com",
            env = mapOf("GIT_COMMITTER_EMAIL" to "env@example.com"),
        )
        assertEquals(TaggerIdentity("Config Name", "explicit@example.com"), explicit)

        val fromEnv = LocalReleaseSupport.resolveTagger(
            request = baseRequest,
            configName = null,
            configEmail = "  ",
            env = mapOf("GIT_AUTHOR_EMAIL" to "author@example.com"),
        )
        assertEquals(TaggerIdentity("ci-user", "author@example.com"), fromEnv)

        val missing = assertFailsWith<GradleException> {
            LocalReleaseSupport.resolveTagger(
                request = baseRequest,
                configName = null,
                configEmail = null,
                env = emptyMap(),
            )
        }
        assertTrue(missing.message!!.contains("tagline.git.email"), missing.message)
    }

    @Test
    fun `isSshRemote distinguishes SSH SCP URLs from HTTP git daemon and local file paths`() {
        assertTrue(LocalReleaseSupport.isSshRemote("git@github.com:example/library.git"))
        assertTrue(LocalReleaseSupport.isSshRemote("ssh://git@github.com/example/library.git"))
        assertTrue(LocalReleaseSupport.isSshRemote("git+ssh://git@example.com/repo.git"))

        assertFalse(LocalReleaseSupport.isSshRemote("https://github.com/example/library.git"))
        assertFalse(LocalReleaseSupport.isSshRemote("http://127.0.0.1:8080/library.git"))
        assertFalse(LocalReleaseSupport.isSshRemote("git://127.0.0.1:9418/library.git"))
        assertFalse(LocalReleaseSupport.isSshRemote("file:///tmp/library.git"))
        assertFalse(LocalReleaseSupport.isSshRemote("/tmp/library.git"))
        assertFalse(LocalReleaseSupport.isSshRemote("../library.git"))
    }

    @Test
    fun `both local writers validate missing git missing HEAD HEAD mismatch duplicate local tag and missing origin`() {
        for (backendName in listOf("GIT", "JGIT")) {
            val dir = Files.createTempDirectory("tagline-writer-$backendName-").toFile()
            try {
                fun writer(target: File): LocalRepository =
                    if (backendName == "GIT") LocalGitEnvironment(target) else JGitEnvironment(target)

                // 1. Missing .git directory
                val missingRepo = assertFailsWith<GradleException> {
                    writer(dir).release(sampleRequest("a".repeat(40), localOnly = true))
                }
                assertTrue(missingRepo.message!!.contains("no Git repository (.git) found"), "$backendName: ${missingRepo.message}")

                Git.init().setDirectory(dir).setInitialBranch("main").call().use { git ->
                    // 2. Empty repository with no HEAD commit
                    val missingHead = assertFailsWith<GradleException> {
                        writer(dir).release(sampleRequest("a".repeat(40), localOnly = true))
                    }
                    assertTrue(missingHead.message!!.contains("has no HEAD commit"), "$backendName: ${missingHead.message}")

                    // 3. HEAD != expectedRevision
                    val head = commit(git)
                    val wrongRevision = "b".repeat(40)
                    val mismatch = assertFailsWith<GradleException> {
                        writer(dir).release(sampleRequest(wrongRevision, localOnly = true))
                    }
                    assertTrue(mismatch.message!!.contains("does not match resolved revision"), "$backendName: ${mismatch.message}")

                    // 4. Missing origin when !localOnly
                    val missingOrigin = assertFailsWith<GradleException> {
                        writer(dir).release(sampleRequest(head, localOnly = false))
                    }
                    assertTrue(missingOrigin.message!!.contains("remote 'origin' is not configured"), "$backendName: ${missingOrigin.message}")

                    // 5. Dry-run localOnly leaves no tag, then real localOnly creates annotated tag, then duplicate fails
                    writer(dir).release(sampleRequest(head, localOnly = true, dryRun = true))
                    assertTrue(git.tagList().call().isEmpty(), "$backendName dryRun must not create tag")

                    val multilineMessage = "# Release 1.0.0\n\n- Line 1\n- Line 2"
                    writer(dir).release(sampleRequest(head, localOnly = true, message = multilineMessage))
                    val ref = git.repository.findRef("${Constants.R_TAGS}v1.0.0")
                    assertNotNull(ref, "$backendName must create refs/tags/v1.0.0")
                    RevWalk(git.repository).use { walk ->
                        val revTag = walk.parseTag(ref.objectId) as RevTag
                        assertEquals("v1.0.0", revTag.tagName)
                        assertEquals(multilineMessage, revTag.fullMessage.trimEnd('\n'))
                        assertEquals("release-bot@example.com", revTag.taggerIdent.emailAddress)
                        assertEquals(head, revTag.`object`.name)
                    }

                    val duplicate = assertFailsWith<GradleException> {
                        writer(dir).release(sampleRequest(head, localOnly = true))
                    }
                    assertTrue(duplicate.message!!.contains("already exists locally"), "$backendName: ${duplicate.message}")
                }
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `JGit writer fails fast with clear capability errors for signing keyPath and SSH remotes`() {
        val dir = Files.createTempDirectory("tagline-jgit-caps-").toFile()
        try {
            Git.init().setDirectory(dir).setInitialBranch("main").call().use { git ->
                val head = commit(git)
                git.remoteAdd().setName("origin").setUri(URIish("ssh://git:ssh-inline-secret@github.com/example/repo.git")).call()
                val writer = JGitEnvironment(dir)

                val signingErr = assertFailsWith<GradleException> {
                    writer.release(sampleRequest(head, localOnly = true, git = noAuth.copy(signing = true)))
                }
                assertTrue(signingErr.message!!.contains("Backend.JGIT does not support Git tag signing"), signingErr.message)

                val keyErr = assertFailsWith<GradleException> {
                    writer.release(sampleRequest(head, localOnly = true, git = noAuth.copy(keyPath = "/tmp/id_ed25519")))
                }
                assertTrue(keyErr.message!!.contains("Backend.JGIT does not support custom signing or SSH keys"), keyErr.message)

                val sshErr = assertFailsWith<GradleException> {
                    writer.release(sampleRequest(head, localOnly = false))
                }
                assertTrue(sshErr.message!!.contains("Backend.JGIT does not support SSH Git remotes"), sshErr.message)
                assertFalse(sshErr.message!!.contains("ssh-inline-secret"), sshErr.message)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `LocalGitEnvironment signs annotated tags with encrypted SSH keys and redacts passphrase on failure`() {
        val dir = Files.createTempDirectory("tagline-git-sign-").toFile()
        try {
            val keyFile = File(dir, "test_signing_key")
            val passphrase = "key-passphrase-secret!"
            val keygen = ProcessBuilder(
                "ssh-keygen", "-q", "-t", "ed25519", "-N", passphrase, "-f", keyFile.absolutePath,
            ).redirectErrorStream(true).start()
            val keygenOut = keygen.inputStream.bufferedReader().readText()
            assertEquals(0, keygen.waitFor(), keygenOut)

            val repoDir = File(dir, "repo").apply { mkdirs() }
            Git.init().setDirectory(repoDir).setInitialBranch("main").call().use { git ->
                val head = commit(git)
                val writer = LocalGitEnvironment(repoDir)

                // Missing key file fails fast
                val missingKey = assertFailsWith<GradleException> {
                    writer.release(
                        sampleRequest(
                            head,
                            localOnly = true,
                            git = noAuth.copy(signing = true, keyPath = File(dir, "nonexistent").absolutePath),
                        )
                    )
                }
                assertTrue(missingKey.message!!.contains("does not exist"), missingKey.message)

                // Wrong passphrase fails without leaking secret or creating tag
                val wrongSecret = "wrong-passphrase-999!"
                val redactor = SecretRedactor.from(git = noAuth.copy(keyPassword = wrongSecret))
                val wrongPass = assertFailsWith<GradleException> {
                    try {
                        writer.release(
                            sampleRequest(
                                head,
                                localOnly = true,
                                git = noAuth.copy(signing = true, keyPath = keyFile.absolutePath, keyPassword = wrongSecret),
                            )
                        )
                    } catch (e: RuntimeException) {
                        throw redactor.sanitize(e)
                    }
                }
                assertFalse(wrongPass.message!!.contains(wrongSecret), wrongPass.message)
                assertTrue(git.tagList().call().isEmpty())

                // Correct passphrase creates SSH-signed annotated tag
                writer.release(
                    sampleRequest(
                        head,
                        localOnly = true,
                        message = "Signed release 1.0.0",
                        git = noAuth.copy(signing = true, keyPath = keyFile.absolutePath, keyPassword = passphrase),
                    )
                )
                val catTag = ProcessBuilder("git", "cat-file", "tag", "v1.0.0")
                    .directory(repoDir)
                    .redirectErrorStream(true)
                    .start()
                val rawTag = catTag.inputStream.bufferedReader().readText()
                assertEquals(0, catTag.waitFor(), rawTag)
                assertTrue(rawTag.contains("Signed release 1.0.0"), rawTag)
                assertTrue(rawTag.contains("-----BEGIN SSH SIGNATURE-----"), rawTag)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun commit(git: Git): String {
        val rev = git.commit()
            .setAllowEmpty(true)
            .setSign(false)
            .setMessage("Commit")
            .setAuthor(PersonIdent("Test", "test@example.com"))
            .setCommitter(PersonIdent("Test", "test@example.com"))
            .call()
        return rev.name
    }

    private fun sampleRequest(
        expectedRevision: String,
        localOnly: Boolean = false,
        dryRun: Boolean = false,
        message: String = "Released version 1.0.0",
        git: GitAuthConfig = noAuth,
    ): ReleaseRequest = ReleaseRequest(
        tagName = "v1.0.0",
        targetVersion = "1.0.0",
        isPrerelease = false,
        message = message,
        expectedRevision = expectedRevision,
        branch = "main",
        dryRun = dryRun,
        localOnly = localOnly,
        requireAheadOfRemote = true,
        git = git,
    )
}
