package pl.allegro.tech.build.execution.local

import java.io.File
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.TransportCommand
import org.eclipse.jgit.errors.MissingObjectException
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.lib.Ref
import org.eclipse.jgit.revwalk.RevCommit
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.storage.file.FileRepositoryBuilder
import org.eclipse.jgit.transport.RefSpec
import org.eclipse.jgit.transport.RemoteConfig
import org.eclipse.jgit.transport.RemoteRefUpdate
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider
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

internal class JGitEnvironment(
    private val directory: File,
) : LocalRepository {
    private fun <T> withGit(operation: (Git) -> T): T =
        FileRepositoryBuilder().findGitDir(directory).build().use { repository ->
            operation(Git.wrap(repository))
        }

    override fun readMetadata(): RepositoryMetadata = withGit { git ->
        val head = git.repository.resolve("HEAD")?.name ?: error("HEAD commit not found")
        RepositoryMetadata(
            revision = head,
            branch = git.repository.fullBranch?.removePrefix("refs/heads/")?.takeUnless { it == head },
            defaultBranch = git.repository.findRef("refs/remotes/origin/HEAD")
                ?.target?.name?.removePrefix("refs/remotes/origin/"),
        )
    }

    override fun resolveTags(prefix: String, oldPrefix: String?, tagLookup: TagLookup): Tags = withGit { git ->
        val head = git.repository.resolve("HEAD") ?: error("HEAD commit not found")
        val tagRefs = git.tagList().call()
        val names = tagRefs.filter { ref ->
            val peeled = git.repository.refDatabase.peel(ref)
            (peeled.peeledObjectId ?: peeled.objectId) == head
        }.map { it.name.removePrefix(Constants.R_TAGS) }
        val exact = highestVersionTag(names, prefix, oldPrefix)
        val base = exact ?: when (tagLookup) {
            TagLookup.NEAREST_REACHABLE -> nearestVersionTag(git, tagRefs, prefix, oldPrefix)
            TagLookup.HIGHEST_REACHABLE -> highestReachableVersionTag(git, head, tagRefs, prefix, oldPrefix)
            TagLookup.HIGHEST_GLOBAL -> highestVersionTag(tagRefs, prefix, oldPrefix)
        }
        Tags(exact?.name, base?.name)
    }

    override fun release(request: ReleaseRequest) {
        val redactor = SecretRedactor.from(git = request.git)
        if (request.git.signing) {
            throw LocalReleaseSupport.unsupportedJGitSigning()
        }
        if (!request.git.keyPath.isNullOrBlank()) {
            throw LocalReleaseSupport.unsupportedJGitKeyPath()
        }

        val builder = FileRepositoryBuilder().findGitDir(directory)
        if (builder.gitDir == null) {
            throw LocalReleaseSupport.missingRepository(request, directory)
        }

        builder.build().use { repository ->
            val git = Git.wrap(repository)
            val headId = repository.resolve("${Constants.HEAD}^{commit}")
                ?: throw LocalReleaseSupport.missingHead(request, directory)
            if (!headId.name.equals(request.expectedRevision, ignoreCase = true)) {
                throw LocalReleaseSupport.headMismatch(request, headId.name)
            }

            val tagRefName = "${Constants.R_TAGS}${request.tagName}"
            if (repository.findRef(tagRefName) != null) {
                throw LocalReleaseSupport.duplicateLocalTag(request)
            }

            val config = repository.config
            val tagger = LocalReleaseSupport.resolveTagger(
                request = request,
                configName = config.getString("user", null, "name"),
                configEmail = config.getString("user", null, "email"),
            )

            val originUrl = if (!request.localOnly) {
                val remoteConfig = RemoteConfig(config, Constants.DEFAULT_REMOTE_NAME)
                val resolvedOrigin = (remoteConfig.pushURIs.firstOrNull() ?: remoteConfig.urIs.firstOrNull())?.toString()
                    ?: config.getString("remote", Constants.DEFAULT_REMOTE_NAME, "pushurl")
                    ?: config.getString("remote", Constants.DEFAULT_REMOTE_NAME, "url")
                if (resolvedOrigin.isNullOrBlank()) {
                    throw LocalReleaseSupport.missingOrigin(request)
                }
                if (LocalReleaseSupport.isSshRemote(resolvedOrigin)) {
                    throw LocalReleaseSupport.unsupportedJGitSshRemote(resolvedOrigin, redactor)
                }
                resolvedOrigin
            } else {
                null
            }

            if (!request.localOnly && !request.offline) {
                val remoteRefs = try {
                    git.lsRemote()
                        .setRemote(Constants.DEFAULT_REMOTE_NAME)
                        .applyCredentials(request.git)
                        .callAsMap()
                } catch (e: Exception) {
                    throw sanitizeJGitFailure(
                        "Failed to query remote '${Constants.DEFAULT_REMOTE_NAME}' (${redactor.redact(originUrl!!)})",
                        e,
                        redactor,
                    )
                }
                if (remoteRefs.containsKey(tagRefName)) {
                    throw LocalReleaseSupport.duplicateRemoteTag(request)
                }
                val branch = request.branch
                if (request.requireAheadOfRemote && branch != null) {
                    val remoteId = remoteRefs["${Constants.R_HEADS}$branch"]?.objectId
                    if (remoteId != null && remoteId != headId) {
                        if (!isLocalAncestor(repository, remoteId, headId)) {
                            throw LocalReleaseSupport.notAheadOfRemote(branch, headId.name, remoteId.name)
                        }
                    }
                }
            }

            if (request.dryRun) {
                LocalReleaseSupport.logDryRun(request, originUrl, redactor)
                return
            }

            val headCommit = RevWalk(repository).use { it.parseCommit(headId) }
            try {
                git.tag()
                    .setName(request.tagName)
                    .setAnnotated(true)
                    .setSigned(false)
                    .setMessage(request.message)
                    .setTagger(PersonIdent(tagger.name, tagger.email))
                    .setObjectId(headCommit)
                    .setForceUpdate(false)
                    .call()
            } catch (e: Exception) {
                throw sanitizeJGitFailure("Failed to create Git tag '${request.tagName}'", e, redactor)
            }

            if (!request.localOnly) {
                try {
                    val results = git.push()
                        .setRemote(Constants.DEFAULT_REMOTE_NAME)
                        .setRefSpecs(RefSpec("$tagRefName:$tagRefName"))
                        .setForce(false)
                        .applyCredentials(request.git)
                        .call()
                        .toList()
                    val updates = results.flatMap { it.remoteUpdates }
                    if (updates.isEmpty()) {
                        throw GradleException(
                            "Failed to push Git tag '${request.tagName}' to remote 'origin': remote returned no ref updates."
                        )
                    }
                    val failed = updates.filter { update ->
                        update.status != RemoteRefUpdate.Status.OK && update.status != RemoteRefUpdate.Status.UP_TO_DATE
                    }
                    if (failed.isNotEmpty()) {
                        val details = failed.joinToString("; ") { update ->
                            val reason = update.message?.takeIf(String::isNotBlank)?.let { " ($it)" }.orEmpty()
                            "${update.remoteName}: ${update.status}$reason"
                        }
                        val remoteMessages = results
                            .mapNotNull { it.messages?.trim()?.takeIf(String::isNotEmpty) }
                            .joinToString("; ")
                        val extra = if (remoteMessages.isNotEmpty()) " [$remoteMessages]" else ""
                        throw GradleException(
                            redactor.redact("Failed to push Git tag '${request.tagName}' to remote 'origin': $details$extra")
                        )
                    }
                } catch (pushFailure: Throwable) {
                    val failure = when (pushFailure) {
                        is GradleException -> redactor.sanitize(pushFailure)
                        else -> sanitizeJGitFailure(
                            "Failed to push Git tag '${request.tagName}' to remote '${Constants.DEFAULT_REMOTE_NAME}'",
                            pushFailure,
                            redactor,
                        )
                    }
                    try {
                        git.tagDelete().setTags(tagRefName).call()
                    } catch (rollbackFailure: Exception) {
                        if (!redactor.containsSecret(rollbackFailure)) {
                            failure.addSuppressed(rollbackFailure)
                        }
                    }
                    throw failure
                }
            }

            LocalReleaseSupport.logReleased(request, redactor)
        }
    }

    private fun isLocalAncestor(
        repository: org.eclipse.jgit.lib.Repository,
        ancestorId: ObjectId,
        descendantId: ObjectId,
    ): Boolean {
        if (!repository.objectDatabase.has(ancestorId)) return false
        return try {
            RevWalk(repository).use { walk ->
                val ancestor = walk.parseCommit(ancestorId)
                val descendant = walk.parseCommit(descendantId)
                walk.isMergedInto(ancestor, descendant)
            }
        } catch (_: MissingObjectException) {
            false
        }
    }

    private fun <C : TransportCommand<C, *>> C.applyCredentials(auth: GitAuthConfig): C {
        if (auth.username != null || auth.password != null) {
            setCredentialsProvider(
                UsernamePasswordCredentialsProvider(auth.username.orEmpty(), auth.password.orEmpty())
            )
        }
        return this
    }

    private fun sanitizeJGitFailure(prefix: String, error: Throwable, redactor: SecretRedactor): GradleException {
        val detail = redactor.redact(error.message ?: error::class.simpleName ?: "unknown error")
        return if (redactor.containsSecret(error)) {
            GradleException("$prefix: $detail")
        } else {
            GradleException("$prefix: $detail", error)
        }
    }

    private fun highestVersionTag(tagRefs: List<Ref>, prefix: String, oldPrefix: String?): VersionTag? {
        val tags = tagRefs.map { it.name.removePrefix(Constants.R_TAGS) }
        return highestVersionTag(tags, prefix, oldPrefix)
    }

    private fun highestReachableVersionTag(
        git: Git,
        headId: ObjectId,
        tagRefs: List<Ref>,
        prefix: String,
        oldPrefix: String?,
    ): VersionTag? = RevWalk(git.repository).use { walk ->
        val head = walk.parseCommit(headId)
        val names = tagRefs.filter { ref ->
            val peeled = git.repository.refDatabase.peel(ref)
            val target = walk.parseAny(peeled.peeledObjectId ?: peeled.objectId)
            target is RevCommit && walk.isMergedInto(target, head)
        }.map { it.name.removePrefix(Constants.R_TAGS) }
        highestVersionTag(names, prefix, oldPrefix)
    }

    private fun nearestVersionTag(git: Git, tagRefs: List<Ref>, prefix: String, oldPrefix: String?): VersionTag? {
        val tags = tagRefs.map { it.name.removePrefix(Constants.R_TAGS) }
        val matchingTags = versionTags(tags, prefix, oldPrefix)
        if (matchingTags.isEmpty()) return null

        val name = git.describe()
            .setTags(true)
            .setAbbrev(0)
            .setMatch(*matchingTags.map { it.name }.toTypedArray())
            .call() ?: return null
        val describedRef = git.repository.findRef("${Constants.R_TAGS}$name")
            ?: return matchingTags.firstOrNull { it.name == name }
        val peeledDescribed = git.repository.refDatabase.peel(describedRef)
        val commitId = peeledDescribed.peeledObjectId ?: peeledDescribed.objectId
        val nearestNames = tagRefs.filter { ref ->
            val peeled = git.repository.refDatabase.peel(ref)
            (peeled.peeledObjectId ?: peeled.objectId) == commitId
        }.map { it.name.removePrefix(Constants.R_TAGS) }
        return highestVersionTag(nearestNames, prefix, oldPrefix)
    }
}
