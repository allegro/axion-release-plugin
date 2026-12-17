package pl.allegro.tech.build.execution.local

import java.net.URISyntaxException
import org.eclipse.jgit.transport.URIish
import org.gradle.api.GradleException
import org.gradle.api.logging.Logging
import pl.allegro.tech.build.releasing.ReleaseRequest
import pl.allegro.tech.build.releasing.SecretRedactor

internal data class TaggerIdentity(
    val name: String,
    val email: String,
)

internal object LocalReleaseSupport {
    private val logger = Logging.getLogger(LocalReleaseSupport::class.java)
    private val SSH_SCHEMES = setOf("ssh", "git+ssh", "ssh+git", "sftp")

    fun resolveTagger(
        request: ReleaseRequest,
        configName: String?,
        configEmail: String?,
        env: Map<String, String> = System.getenv(),
    ): TaggerIdentity {
        val email = sequenceOf(
            request.git.email,
            configEmail,
            env["GIT_COMMITTER_EMAIL"],
            env["GIT_AUTHOR_EMAIL"],
        ).mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }.firstOrNull()
            ?: throw GradleException(
                "Cannot create annotated Git tag '${request.tagName}': Git user email is not configured. " +
                    "Set tagline.git.email or configure Git 'user.email'."
            )

        val name = sequenceOf(
            configName,
            env["GIT_COMMITTER_NAME"],
            env["GIT_AUTHOR_NAME"],
            request.git.username,
            email.substringBefore('@'),
        ).mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }.firstOrNull() ?: "tagline"

        return TaggerIdentity(name = name, email = email)
    }

    fun isSshRemote(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return false
        val uri = try {
            URIish(trimmed)
        } catch (_: URISyntaxException) {
            return SSH_SCHEMES.any { trimmed.startsWith("$it://", ignoreCase = true) }
        }
        val scheme = uri.scheme?.lowercase()
        return when {
            scheme in SSH_SCHEMES -> true
            scheme == null && !uri.host.isNullOrBlank() -> true
            else -> false
        }
    }

    fun logDryRun(request: ReleaseRequest, originUrl: String?, redactor: SecretRedactor) {
        val message = if (request.localOnly) {
            "[dry-run] Would create local Git tag ${request.tagName} at commit ${request.expectedRevision}"
        } else {
            val remoteSuffix = originUrl?.let { " ($it)" } ?: ""
            "[dry-run] Would create and push Git tag ${request.tagName} at commit ${request.expectedRevision} to origin$remoteSuffix"
        }
        logger.lifecycle(redactor.redact(message))
    }

    fun logReleased(request: ReleaseRequest, redactor: SecretRedactor) {
        val message = if (request.localOnly) {
            "Created local Git tag ${request.tagName} at commit ${request.expectedRevision}"
        } else {
            "Created and pushed Git tag ${request.tagName} at commit ${request.expectedRevision} to origin"
        }
        logger.lifecycle(redactor.redact(message))
    }

    fun missingRepository(request: ReleaseRequest, directory: java.io.File): GradleException =
        GradleException(
            "Cannot create Git release tag '${request.tagName}': no Git repository (.git) found at ${directory.absolutePath}."
        )

    fun missingHead(request: ReleaseRequest, directory: java.io.File): GradleException =
        GradleException(
            "Cannot create Git release tag '${request.tagName}': repository at ${directory.absolutePath} has no HEAD commit."
        )

    fun headMismatch(request: ReleaseRequest, actualHead: String): GradleException =
        GradleException(
            "Cannot create Git release tag '${request.tagName}': local HEAD ($actualHead) does not match resolved revision (${request.expectedRevision})."
        )

    fun duplicateLocalTag(request: ReleaseRequest): GradleException =
        GradleException(
            "Cannot create Git release tag '${request.tagName}': tag '${request.tagName}' already exists locally."
        )

    fun duplicateRemoteTag(request: ReleaseRequest): GradleException =
        GradleException(
            "Cannot push Git release tag '${request.tagName}': tag '${request.tagName}' already exists on remote 'origin'."
        )

    fun missingOrigin(request: ReleaseRequest): GradleException =
        GradleException(
            "Cannot push Git release tag '${request.tagName}': remote 'origin' is not configured."
        )

    fun notAheadOfRemote(branch: String, localHead: String, remoteHead: String): GradleException =
        GradleException(
            "Cannot release on branch '$branch': local HEAD ($localHead) is behind or diverged from remote 'origin/$branch' ($remoteHead). " +
                "Pull or rebase the latest remote commits, or set tagline.git.requireAheadOfRemote = false."
        )

    fun unsupportedJGitSigning(): GradleException =
        GradleException(
            "Backend.JGIT does not support Git tag signing (tagline.git.signing = true). " +
                "Install the Git CLI and use Backend.AUTO or Backend.GIT."
        )

    fun unsupportedJGitKeyPath(): GradleException =
        GradleException(
            "Backend.JGIT does not support custom signing or SSH keys (tagline.git.key.path). " +
                "Install the Git CLI and use Backend.AUTO or Backend.GIT."
        )

    fun unsupportedJGitSshRemote(originUrl: String, redactor: SecretRedactor): GradleException =
        GradleException(
            "Backend.JGIT does not support SSH Git remotes ('${redactor.redact(originUrl)}'). " +
                "Use an HTTPS remote or install the Git CLI and use Backend.AUTO or Backend.GIT."
        )
}
