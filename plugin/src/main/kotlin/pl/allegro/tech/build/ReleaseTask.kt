package pl.allegro.tech.build

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import pl.allegro.tech.build.execution.ExecutionContexts
import pl.allegro.tech.build.extension.Backend
import pl.allegro.tech.build.releasing.GitAuthConfig
import pl.allegro.tech.build.releasing.ReleaseConfig
import pl.allegro.tech.build.releasing.ReleaseRequest
import pl.allegro.tech.build.releasing.SecretRedactor
import pl.allegro.tech.build.repository.Adapters

@DisableCachingByDefault(because = "Creates provider releases or pushes Git release tags")
abstract class ReleaseTask : DefaultTask() {
    @get:Input
    abstract val backend: Property<Backend>

    @get:Input
    abstract val tagName: Property<String>

    @get:Input
    abstract val targetVersion: Property<String>

    @get:Input
    abstract val prerelease: Property<Boolean>

    @get:Input
    abstract val revision: Property<String>

    @get:Input
    @get:Optional
    abstract val branch: Property<String>

    @get:Input
    @get:Optional
    abstract val existingReleaseTag: Property<String>

    @get:Input
    abstract val releaseAllowed: Property<Boolean>

    @get:Input
    abstract val forcedVersion: Property<Boolean>

    @get:Input
    abstract val dryRun: Property<Boolean>

    @get:Input
    abstract val localOnly: Property<Boolean>

    @get:Input
    abstract val offline: Property<Boolean>

    @get:Input
    abstract val annotationMessage: Property<String>

    @get:Input
    abstract val requireAheadOfRemote: Property<Boolean>

    @get:Input
    abstract val gitSigning: Property<Boolean>

    @get:Input
    @get:Optional
    abstract val gitEmail: Property<String>

    @get:Input
    @get:Optional
    abstract val gitKeyPath: Property<String>

    @get:Internal
    abstract val environment: MapProperty<String, String>

    @get:Internal
    abstract val gitUsername: Property<String>

    @get:Internal
    abstract val gitPassword: Property<String>

    @get:Internal
    abstract val gitKeyPassword: Property<String>

    @get:Internal
    abstract val repositoryDirectory: DirectoryProperty

    internal fun configureFrom(config: ReleaseConfig) {
        backend.set(config.backend)
        tagName.set(config.tagName)
        targetVersion.set(config.targetVersion)
        prerelease.set(config.isPrerelease)
        revision.set(config.revision)
        branch.set(config.branch)
        existingReleaseTag.set(config.existingReleaseTag)
        releaseAllowed.set(config.releaseAllowed)
        forcedVersion.set(config.forcedVersion)
        dryRun.set(config.dryRun)
        localOnly.set(config.localOnly)
        offline.set(config.offline)
        annotationMessage.set(config.annotationMessage)
        requireAheadOfRemote.set(config.requireAheadOfRemote)
        gitSigning.set(config.git.signing)
        gitEmail.set(config.git.email)
        gitKeyPath.set(config.git.keyPath)
        environment.set(config.environment)
        gitUsername.set(config.git.username)
        gitPassword.set(config.git.password)
        gitKeyPassword.set(config.git.keyPassword)
        repositoryDirectory.set(config.repositoryDirectory)
    }

    @TaskAction
    fun release() {
        validatePreflight()

        val request = ReleaseRequest(
            tagName = tagName.get(),
            targetVersion = targetVersion.get(),
            isPrerelease = prerelease.get(),
            message = annotationMessage.get(),
            expectedRevision = revision.get(),
            branch = branch.orNull,
            dryRun = dryRun.get(),
            localOnly = localOnly.get(),
            requireAheadOfRemote = requireAheadOfRemote.get(),
            git = GitAuthConfig(
                email = gitEmail.orNull,
                username = gitUsername.orNull,
                password = gitPassword.orNull,
                signing = gitSigning.get(),
                keyPath = gitKeyPath.orNull,
                keyPassword = gitKeyPassword.orNull,
            ),
            offline = offline.get(),
        )
        val env = environment.get()
        val redactor = SecretRedactor.from(environment = env, git = request.git)
        try {
            val context = ExecutionContexts.resolve(env)
            Adapters.releaseWriter(
                backend = backend.get(),
                context = context,
                directory = repositoryDirectory.get().asFile,
                localOnly = localOnly.get(),
            ).release(request)
        } catch (failure: RuntimeException) {
            throw redactor.sanitize(failure)
        }
    }

    private fun validatePreflight() {
        if (!releaseAllowed.get()) {
            val currentBranch = branch.orNull
            val target = if (currentBranch != null) {
                "branch '$currentBranch'"
            } else {
                "detached HEAD or tag/release event"
            }
            throw GradleException(
                "Release is disabled for $target. Enable releasing for this branch in tagline.versioning.branches (for example, release = true)."
            )
        }

        val existingTag = existingReleaseTag.orNull
        if (existingTag != null) {
            if (!forcedVersion.get()) {
                throw GradleException(
                    "Commit ${revision.get()} already has release tag '$existingTag'. " +
                        "Commit new changes before releasing or pass -Ptagline.forceVersion=<semver> to create a distinct tag."
                )
            }
            if (existingTag == tagName.get()) {
                throw GradleException(
                    "Commit ${revision.get()} already has release tag '$existingTag'. " +
                        "Specify a distinct version with -Ptagline.forceVersion=<semver>."
                )
            }
        }

        if (offline.get() && !localOnly.get() && !dryRun.get()) {
            throw GradleException(
                "Cannot run :release with --offline unless -Ptagline.localOnly or -Ptagline.dryRun is enabled."
            )
        }
    }
}
