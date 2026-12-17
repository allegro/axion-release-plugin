package pl.allegro.tech.build.execution.local

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import org.gradle.api.GradleException
import pl.allegro.tech.build.extension.TagLookup
import pl.allegro.tech.build.releasing.GitAuthConfig
import pl.allegro.tech.build.releasing.ReleaseRequest
import pl.allegro.tech.build.releasing.SecretRedactor
import pl.allegro.tech.build.repository.RepositoryMetadata
import pl.allegro.tech.build.repository.Tags
import pl.allegro.tech.build.versioning.VersionTag
import pl.allegro.tech.build.versioning.highestVersionTag
import pl.allegro.tech.build.versioning.versionTags

internal class LocalGitEnvironment(
    private val directory: File,
    private val executablePath: String? = System.getenv("PATH"),
) : LocalRepository {
    companion object {
        private val GIT_NAMES = listOf("git", "git.exe", "git.cmd", "git.bat")
        private val IS_WINDOWS = File.separatorChar == '\\'

        fun findExecutable(path: String?, baseName: String = "git"): File? {
            if (path == null) return null
            val names = if (baseName == "git") {
                GIT_NAMES
            } else {
                listOf(baseName, "$baseName.exe", "$baseName.cmd", "$baseName.bat")
            }
            return path.split(File.pathSeparatorChar)
                .asSequence()
                .filter(String::isNotBlank)
                .flatMap { dir -> names.asSequence().map { name -> File(dir, name) } }
                .firstOrNull { it.isFile && it.canExecute() }
        }

        fun isAvailable(path: String?): Boolean = findExecutable(path) != null
    }

    private val gitCommand: String = findExecutable(executablePath)?.absolutePath ?: "git"

    override fun readMetadata(): RepositoryMetadata = RepositoryMetadata(
        revision = runGit("rev-parse", "HEAD"),
        branch = runGit("branch", "--show-current").takeIf(String::isNotBlank),
        defaultBranch = runGit("symbolic-ref", "--short", "refs/remotes/origin/HEAD", allowFailure = true)
            .removePrefix("origin/").takeIf(String::isNotBlank),
    )

    override fun resolveTags(prefix: String, oldPrefix: String?, tagLookup: TagLookup): Tags {
        val exact = highestVersionTag(runGit("tag", "--points-at", "HEAD").lines(), prefix, oldPrefix)
        val base = exact ?: when (tagLookup) {
            TagLookup.NEAREST_REACHABLE -> nearestVersionTag(prefix, oldPrefix)
            TagLookup.HIGHEST_REACHABLE -> highestReachableVersionTag(prefix, oldPrefix)
            TagLookup.HIGHEST_GLOBAL -> highestVersionTag(prefix, oldPrefix)
        }
        return Tags(exact?.name, base?.name)
    }

    override fun release(request: ReleaseRequest) {
        val redactor = SecretRedactor.from(git = request.git)
        val sourceKeyFile = request.git.keyPath?.takeIf(String::isNotBlank)?.let { raw ->
            val candidate = File(raw).let { if (it.isAbsolute) it else File(directory, raw) }
            if (!candidate.isFile) {
                throw GradleException("Configured Git key file does not exist: ${candidate.path}")
            }
            candidate
        }

        if (executeGit(listOf("rev-parse", "--git-dir")).exitCode != 0) {
            throw LocalReleaseSupport.missingRepository(request, directory)
        }
        val headResult = executeGit(listOf("rev-parse", "--verify", "HEAD^{commit}"))
        if (headResult.exitCode != 0 || headResult.output.isBlank()) {
            throw LocalReleaseSupport.missingHead(request, directory)
        }
        val head = headResult.output.lineSequence().first().trim()
        if (!head.equals(request.expectedRevision, ignoreCase = true)) {
            throw LocalReleaseSupport.headMismatch(request, head)
        }

        val tagRef = "refs/tags/${request.tagName}"
        if (executeGit(listOf("show-ref", "--verify", "--quiet", tagRef)).exitCode == 0) {
            throw LocalReleaseSupport.duplicateLocalTag(request)
        }

        val configName = runGit("config", "--get", "user.name", allowFailure = true).ifBlank { null }
        val configEmail = runGit("config", "--get", "user.email", allowFailure = true).ifBlank { null }
        val tagger = LocalReleaseSupport.resolveTagger(request, configName, configEmail)

        val originUrl = if (!request.localOnly) {
            runGit("remote", "get-url", "--push", "origin", allowFailure = true)
                .ifBlank { runGit("remote", "get-url", "origin", allowFailure = true) }
                .takeIf(String::isNotBlank)
                ?: throw LocalReleaseSupport.missingOrigin(request)
        } else {
            null
        }

        GitCliSession(request.git, sourceKeyFile, executablePath).use { session ->
            if (!request.localOnly && !request.offline) {
                val remoteArgs = session.remoteGitConfigArgs() + listOf("ls-remote", "--refs", "origin")
                val remoteEnv = session.remoteEnv(originUrl!!)
                val lsRemote = executeGit(remoteArgs, remoteEnv)
                if (lsRemote.exitCode != 0) {
                    val detail = redactor.redact(lsRemote.output).ifBlank { "exit code ${lsRemote.exitCode}" }
                    throw GradleException(
                        "Failed to query remote 'origin' (${redactor.redact(originUrl)}): $detail"
                    )
                }
                val remoteRefs = parseLsRemote(lsRemote.output)
                if (remoteRefs.containsKey(tagRef)) {
                    throw LocalReleaseSupport.duplicateRemoteTag(request)
                }
                val branch = request.branch
                if (request.requireAheadOfRemote && branch != null) {
                    val remoteSha = remoteRefs["refs/heads/$branch"]
                    if (remoteSha != null && !remoteSha.equals(head, ignoreCase = true)) {
                        if (!isLocalAncestor(remoteSha, head)) {
                            throw LocalReleaseSupport.notAheadOfRemote(branch, head, remoteSha)
                        }
                    }
                }
            }

            if (request.dryRun) {
                LocalReleaseSupport.logDryRun(request, originUrl, redactor)
                return
            }

            val messageFile = session.writeMessageFile(request.message)
            val signingSetup = if (request.git.signing) {
                session.prepareSigning(
                    configuredFormat = runGit("config", "--get", "gpg.format", allowFailure = true).trim(),
                    configuredProgram = runGit("config", "--get", "gpg.program", allowFailure = true).trim(),
                    redactor = redactor,
                )
            } else {
                SigningSetup.NONE
            }

            val tagArgs = buildList {
                add("-c")
                add("user.name=${tagger.name}")
                add("-c")
                add("user.email=${tagger.email}")
                addAll(signingSetup.gitConfigArgs)
                add("tag")
                add(if (request.git.signing) "-s" else "-a")
                add("--cleanup=verbatim")
                add("-F")
                add(messageFile.absolutePath)
                add("--")
                add(request.tagName)
                add(head)
            }
            val tagEnv = mapOf(
                "GIT_COMMITTER_NAME" to tagger.name,
                "GIT_COMMITTER_EMAIL" to tagger.email,
                "GIT_AUTHOR_NAME" to tagger.name,
                "GIT_AUTHOR_EMAIL" to tagger.email,
            ) + signingSetup.env
            val createTag = executeGit(tagArgs, tagEnv)
            if (createTag.exitCode != 0) {
                val detail = redactor.redact(createTag.output).ifBlank { "exit code ${createTag.exitCode}" }
                throw GradleException("Failed to create Git tag '${request.tagName}': $detail")
            }

            if (!request.localOnly) {
                val pushArgs = session.remoteGitConfigArgs() + listOf("push", "origin", "$tagRef:$tagRef")
                val pushResult = executeGit(pushArgs, session.remoteEnv(originUrl!!))
                if (pushResult.exitCode != 0) {
                    val rollbackResult = executeGit(listOf("tag", "-d", request.tagName))
                    val detail = redactor.redact(pushResult.output).ifBlank { "exit code ${pushResult.exitCode}" }
                    val exception = GradleException(
                        "Failed to push Git tag '${request.tagName}' to remote 'origin': $detail"
                    )
                    if (rollbackResult.exitCode != 0) {
                        exception.addSuppressed(
                            IllegalStateException(
                                "Rollback failed while deleting local tag '${request.tagName}': ${redactor.redact(rollbackResult.output)}"
                            )
                        )
                    }
                    throw exception
                }
            }

            LocalReleaseSupport.logReleased(request, redactor)
        }
    }

    private fun isLocalAncestor(ancestorSha: String, descendantSha: String): Boolean {
        if (executeGit(listOf("cat-file", "-e", "$ancestorSha^{commit}")).exitCode != 0) {
            return false
        }
        return executeGit(listOf("merge-base", "--is-ancestor", ancestorSha, descendantSha)).exitCode == 0
    }

    private fun parseLsRemote(output: String): Map<String, String> {
        val refs = LinkedHashMap<String, String>()
        for (line in output.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val separator = trimmed.indexOfFirst { it == '\t' || it == ' ' }
            if (separator <= 0) continue
            val sha = trimmed.substring(0, separator).trim()
            val ref = trimmed.substring(separator + 1).trim()
            if (sha.isNotEmpty() && ref.isNotEmpty() && !ref.endsWith("^{}")) {
                refs[ref] = sha
            }
        }
        return refs
    }

    private fun highestVersionTag(prefix: String, oldPrefix: String?): VersionTag? {
        val tags = runGit("tag", "--list").lineSequence().filter(String::isNotBlank).toList()
        return highestVersionTag(tags, prefix, oldPrefix)
    }

    private fun highestReachableVersionTag(prefix: String, oldPrefix: String?): VersionTag? =
        highestVersionTag(runGit("tag", "--merged", "HEAD", "--list").lines(), prefix, oldPrefix)

    private fun nearestVersionTag(prefix: String, oldPrefix: String?): VersionTag? {
        val reachableTags = runGit("tag", "--merged", "HEAD", "--list")
            .lineSequence()
            .filter(String::isNotBlank)
            .toList()
        val matchingTags = versionTags(reachableTags, prefix, oldPrefix)
        if (matchingTags.isEmpty()) return null

        val arguments = buildList {
            addAll(listOf("describe", "--tags", "--abbrev=0"))
            matchingTags.forEach { tag ->
                add("--match")
                add(tag.name)
            }
        }
        val name = runGit(*arguments.toTypedArray())
        val nearestTags = runGit("tag", "--points-at", "$name^{commit}").lines()
        return highestVersionTag(nearestTags, prefix, oldPrefix)
    }

    private fun runGit(vararg arguments: String, allowFailure: Boolean = false): String {
        val result = executeGit(arguments.toList())
        if (result.exitCode != 0) {
            if (allowFailure) return ""
            throw IllegalStateException("git ${arguments.joinToString(" ")} failed (${result.exitCode}): ${result.output}")
        }
        return result.output
    }

    private fun executeGit(arguments: List<String>, extraEnv: Map<String, String> = emptyMap()): ProcessResult {
        val builder = ProcessBuilder(listOf(gitCommand) + arguments)
            .directory(directory)
            .redirectErrorStream(true)
        val env = builder.environment()
        if (executablePath != null) {
            env["PATH"] = executablePath
        }
        env["GIT_TERMINAL_PROMPT"] = "0"
        env["GCM_INTERACTIVE"] = "never"
        env.putAll(extraEnv)
        val process = builder.start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
        val exitCode = process.waitFor()
        return ProcessResult(exitCode, output)
    }

    private data class ProcessResult(
        val exitCode: Int,
        val output: String,
    )

    private data class SigningSetup(
        val gitConfigArgs: List<String>,
        val env: Map<String, String>,
    ) {
        companion object {
            val NONE = SigningSetup(emptyList(), emptyMap())
        }
    }

    private class GitCliSession(
        private val auth: GitAuthConfig,
        sourceKeyFile: File?,
        private val executablePath: String?,
    ) : AutoCloseable {
        private var tempDir: Path? = null
        private val privateKeyCopy: File? = sourceKeyFile?.let { copyKeyWithRestrictedPermissions(it) }
        private var httpAskpassScript: File? = null
        private var sshAskpassScript: File? = null

        fun remoteGitConfigArgs(): List<String> =
            if (auth.username != null || auth.password != null) {
                listOf("-c", "credential.helper=")
            } else {
                emptyList()
            }

        fun remoteEnv(originUrl: String): Map<String, String> {
            val env = LinkedHashMap<String, String>()
            if (auth.username != null || auth.password != null) {
                val script = ensureHttpAskpassScript()
                env["GIT_ASKPASS"] = script.absolutePath
                env["TAGLINE_ASKPASS_USERNAME"] = auth.username.orEmpty()
                env["TAGLINE_ASKPASS_PASSWORD"] = auth.password.orEmpty()
            }
            val isSsh = LocalReleaseSupport.isSshRemote(originUrl)
            if (privateKeyCopy != null) {
                val quotedKey = quoteForSsh(privateKeyCopy.absolutePath)
                if (auth.keyPassword != null) {
                    env.putAll(sshAskpassEnv(auth.keyPassword))
                    env["GIT_SSH_COMMAND"] = "ssh -i $quotedKey -o IdentitiesOnly=yes -o NumberOfPasswordPrompts=1"
                } else {
                    env["GIT_SSH_COMMAND"] = "ssh -i $quotedKey -o IdentitiesOnly=yes -o BatchMode=yes"
                }
            } else if (isSsh && auth.keyPassword != null) {
                env.putAll(sshAskpassEnv(auth.keyPassword))
            } else if (isSsh && System.getenv("GIT_SSH_COMMAND").isNullOrBlank()) {
                env["GIT_SSH_COMMAND"] = "ssh -o BatchMode=yes"
            }
            return env
        }

        fun writeMessageFile(message: String): File {
            val file = ensureTempDir().resolve("tag-message.txt").toFile()
            file.writeText(message, StandardCharsets.UTF_8)
            setPermissions(file.toPath(), "rw-------")
            return file
        }

        fun prepareSigning(
            configuredFormat: String,
            configuredProgram: String,
            redactor: SecretRedactor,
        ): SigningSetup {
            if (privateKeyCopy != null) {
                return if (looksLikeSshKey(privateKeyCopy)) {
                    val env = if (auth.keyPassword != null) sshAskpassEnv(auth.keyPassword) else emptyMap()
                    SigningSetup(
                        gitConfigArgs = listOf(
                            "-c", "gpg.format=ssh",
                            "-c", "user.signingkey=${privateKeyCopy.absolutePath}",
                        ),
                        env = env,
                    )
                } else {
                    prepareGpgKeyFileSigning(privateKeyCopy, redactor)
                }
            }
            if (auth.keyPassword != null) {
                if (configuredFormat.equals("ssh", ignoreCase = true)) {
                    return SigningSetup(emptyList(), sshAskpassEnv(auth.keyPassword))
                }
                if (configuredProgram.isBlank()) {
                    val gpgExecutable = findExecutable(executablePath, "gpg")?.absolutePath ?: "gpg"
                    val wrapper = createGpgLoopbackWrapper(gpgExecutable, auth.keyPassword)
                    return SigningSetup(
                        gitConfigArgs = listOf("-c", "gpg.program=${wrapper.absolutePath}"),
                        env = emptyMap(),
                    )
                }
            }
            return SigningSetup.NONE
        }

        private fun prepareGpgKeyFileSigning(keyFile: File, redactor: SecretRedactor): SigningSetup {
            val gpgExecutable = findExecutable(executablePath, "gpg")?.absolutePath ?: "gpg"
            val gnupgHome = Files.createDirectory(ensureTempDir().resolve("gnupghome")).apply {
                setPermissions(this, "rwx------")
            }.toFile()
            val wrapper = createGpgLoopbackWrapper(gpgExecutable, auth.keyPassword)

            val importCommand = buildList {
                add(wrapper.absolutePath)
                add("--homedir")
                add(gnupgHome.absolutePath)
                add("--import")
                add(keyFile.absolutePath)
            }
            val importResult = runCommand(importCommand, mapOf("GNUPGHOME" to gnupgHome.absolutePath))
            if (importResult.exitCode != 0) {
                throw GradleException(
                    "Failed to import GPG signing key from '${keyFile.path}': ${redactor.redact(importResult.output)}"
                )
            }

            val listResult = runCommand(
                listOf(gpgExecutable, "--homedir", gnupgHome.absolutePath, "--batch", "--with-colons", "--list-secret-keys"),
                mapOf("GNUPGHOME" to gnupgHome.absolutePath),
            )
            val fingerprint = listResult.output.lineSequence()
                .firstOrNull { it.startsWith("fpr:") }
                ?.split(':')
                ?.getOrNull(9)
                ?.takeIf(String::isNotBlank)
                ?: throw GradleException("No secret GPG signing key found in '${keyFile.path}'.")

            return SigningSetup(
                gitConfigArgs = listOf(
                    "-c", "gpg.format=openpgp",
                    "-c", "gpg.program=${wrapper.absolutePath}",
                    "-c", "user.signingkey=$fingerprint",
                ),
                env = mapOf("GNUPGHOME" to gnupgHome.absolutePath),
            )
        }

        private fun createGpgLoopbackWrapper(gpgExecutable: String, passphrase: String?): File {
            val dir = ensureTempDir()
            val passphraseArg = if (passphrase != null) {
                val passFile = dir.resolve("gpg-passphrase.txt").toFile()
                passFile.writeText(passphrase, StandardCharsets.UTF_8)
                setPermissions(passFile.toPath(), "rw-------")
                passFile
            } else {
                null
            }
            return if (IS_WINDOWS) {
                val script = dir.resolve("gpg-wrapper.cmd").toFile()
                val passPart = passphraseArg?.let { "--pinentry-mode loopback --passphrase-file \"${it.absolutePath}\" " }.orEmpty()
                script.writeText("@echo off\r\n\"$gpgExecutable\" --batch --yes $passPart%*\r\n", StandardCharsets.UTF_8)
                script
            } else {
                val script = dir.resolve("gpg-wrapper.sh").toFile()
                val passPart = passphraseArg?.let {
                    "--pinentry-mode loopback --passphrase-file ${quoteForSh(it.absolutePath)} "
                }.orEmpty()
                script.writeText(
                    "#!/bin/sh\nexec ${quoteForSh(gpgExecutable)} --batch --yes $passPart\"$@\"\n",
                    StandardCharsets.UTF_8,
                )
                setPermissions(script.toPath(), "rwx------")
                script
            }
        }

        private fun runCommand(command: List<String>, extraEnv: Map<String, String>): ProcessResult {
            val builder = ProcessBuilder(command).redirectErrorStream(true)
            val env = builder.environment()
            if (executablePath != null) {
                env["PATH"] = executablePath
            }
            env.putAll(extraEnv)
            val process = builder.start()
            process.outputStream.close()
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            return ProcessResult(process.waitFor(), output)
        }

        private fun sshAskpassEnv(passphrase: String): Map<String, String> = mapOf(
            "SSH_ASKPASS" to ensureSshAskpassScript().absolutePath,
            "SSH_ASKPASS_REQUIRE" to "force",
            "DISPLAY" to "tagline:0",
            "TAGLINE_SSH_KEY_PASSWORD" to passphrase,
        )

        private fun ensureHttpAskpassScript(): File {
            httpAskpassScript?.let { return it }
            val dir = ensureTempDir()
            val script = if (IS_WINDOWS) {
                dir.resolve("git-askpass.cmd").toFile().apply {
                    writeText(
                        "@echo off\r\n" +
                            "setlocal EnableDelayedExpansion\r\n" +
                            "echo(%~1| findstr /i /b \"username\" >nul\r\n" +
                            "if errorlevel 1 (\r\n" +
                            "  echo(!TAGLINE_ASKPASS_PASSWORD!\r\n" +
                            ") else (\r\n" +
                            "  echo(!TAGLINE_ASKPASS_USERNAME!\r\n" +
                            ")\r\n",
                        StandardCharsets.UTF_8,
                    )
                }
            } else {
                dir.resolve("git-askpass.sh").toFile().apply {
                    writeText(
                        "#!/bin/sh\n" +
                            "case \"\$1\" in\n" +
                            "  [Pp]assword*) printf '%s\\n' \"\$TAGLINE_ASKPASS_PASSWORD\" ;;\n" +
                            "  [Uu]sername*) printf '%s\\n' \"\$TAGLINE_ASKPASS_USERNAME\" ;;\n" +
                            "  *) printf '%s\\n' \"\$TAGLINE_ASKPASS_PASSWORD\" ;;\n" +
                            "esac\n",
                        StandardCharsets.UTF_8,
                    )
                    setPermissions(toPath(), "rwx------")
                }
            }
            httpAskpassScript = script
            return script
        }

        private fun ensureSshAskpassScript(): File {
            sshAskpassScript?.let { return it }
            val dir = ensureTempDir()
            val script = if (IS_WINDOWS) {
                dir.resolve("ssh-askpass.cmd").toFile().apply {
                    writeText(
                        "@echo off\r\nsetlocal EnableDelayedExpansion\r\necho(!TAGLINE_SSH_KEY_PASSWORD!\r\n",
                        StandardCharsets.UTF_8,
                    )
                }
            } else {
                dir.resolve("ssh-askpass.sh").toFile().apply {
                    writeText("#!/bin/sh\nprintf '%s\\n' \"\$TAGLINE_SSH_KEY_PASSWORD\"\n", StandardCharsets.UTF_8)
                    setPermissions(toPath(), "rwx------")
                }
            }
            sshAskpassScript = script
            return script
        }

        private fun copyKeyWithRestrictedPermissions(source: File): File {
            val target = ensureTempDir().resolve("identity_key").toFile()
            source.inputStream().use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            setPermissions(target.toPath(), "rw-------")
            return target
        }

        private fun looksLikeSshKey(file: File): Boolean {
            val head = ByteArray(256)
            val count = file.inputStream().use { it.read(head) }
            if (count <= 0) return false
            val text = String(head, 0, count, StandardCharsets.ISO_8859_1).trimStart()
            return text.contains("BEGIN OPENSSH PRIVATE KEY") ||
                text.startsWith("ssh-") ||
                text.startsWith("ecdsa-") ||
                text.startsWith("sk-ssh-") ||
                text.startsWith("sk-ecdsa-")
        }

        private fun ensureTempDir(): Path {
            tempDir?.let { return it }
            val created = Files.createTempDirectory("tagline-git-")
            setPermissions(created, "rwx------")
            tempDir = created
            return created
        }

        private fun setPermissions(path: Path, posixSpec: String) {
            val view = Files.getFileAttributeView(path, PosixFileAttributeView::class.java)
            if (view != null) {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(posixSpec))
            }
        }

        private fun quoteForSh(value: String): String = "'${value.replace("'", "'\\''")}'"

        private fun quoteForSsh(value: String): String =
            if (IS_WINDOWS) "\"${value.replace("\"", "\\\"")}\"" else quoteForSh(value)

        override fun close() {
            tempDir?.toFile()?.deleteRecursively()
        }
    }
}
