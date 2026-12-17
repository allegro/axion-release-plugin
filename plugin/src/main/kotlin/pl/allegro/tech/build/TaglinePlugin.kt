@file:Suppress("UnstableApiUsage")

package pl.allegro.tech.build

import java.io.File
import org.gradle.api.Plugin
import org.gradle.api.initialization.Settings
import org.gradle.api.invocation.Gradle
import org.gradle.kotlin.dsl.create
import org.gradle.kotlin.dsl.register
import pl.allegro.tech.build.execution.ExecutionContexts
import pl.allegro.tech.build.extension.Position
import pl.allegro.tech.build.extension.ProjectTaglineExtension
import pl.allegro.tech.build.extension.TaglineExtension
import pl.allegro.tech.build.releasing.CliOptions
import pl.allegro.tech.build.releasing.GitAuthConfig
import pl.allegro.tech.build.releasing.ReleaseConfig
import pl.allegro.tech.build.releasing.ResolvedCliOptions
import pl.allegro.tech.build.repository.RepositoryMetadata
import pl.allegro.tech.build.repository.RepositoryMetadataSource
import pl.allegro.tech.build.repository.TagsSource
import pl.allegro.tech.build.versioning.BranchConfig
import pl.allegro.tech.build.versioning.ResolvedVersion
import pl.allegro.tech.build.versioning.VersionResolver

class TaglinePlugin : Plugin<Settings> {
    override fun apply(settings: Settings) {
        val extension = settings.extensions.create<TaglineExtension>("tagline")

        settings.gradle.settingsEvaluated {
            val cliOptions = CliOptions.from(settings.providers)
            val environment = ExecutionContexts.variables.mapNotNull { name ->
                settings.providers.environmentVariable(name).orNull?.let { name to it }
            }.toMap()

            val metadata = settings.providers.of(RepositoryMetadataSource::class.java) {
                parameters.backend.set(extension.backend)
                parameters.environment.set(environment)
                parameters.directory.set(settings.settingsDir)
            }.get()

            val branchConfig = branchConfig(extension, metadata)
            val offline = settings.gradle.startParameter.isOffline

            val tags = settings.providers.of(TagsSource::class.java) {
                parameters.backend.set(extension.backend)
                parameters.environment.set(environment)
                parameters.directory.set(settings.settingsDir)
                parameters.prefix.set(branchConfig.tagPrefix)
                parameters.oldPrefix.set(cliOptions.oldPrefix)
                parameters.tagLookup.set(branchConfig.tagLookup)
                parameters.offline.set(offline)
            }.get()

            val resolver = VersionResolver(
                metadata = metadata,
                initialVersion = extension.initialVersion.get(),
                initialVersionOverride = cliOptions.initialVersionOverride,
                branchConfig = branchConfig,
                oldPrefix = cliOptions.oldPrefix,
                forceVersionOverride = cliOptions.forceVersionOverride,
            )

            val resolved = resolver.resolve(tags)
            val version = resolved.versionInfo
            extension.versionInfo.value(version).disallowChanges()

            val releaseConfig = createReleaseConfig(
                extension = extension,
                branchConfig = branchConfig,
                resolved = resolved,
                cliOptions = cliOptions,
                environment = environment,
                offline = offline,
                repositoryDirectory = settings.settingsDir,
            )
            configureProjectVersion(settings.gradle, version, releaseConfig)
        }
    }

    private fun branchConfig(extension: TaglineExtension, metadata: RepositoryMetadata): BranchConfig {
        val isDefault = metadata.isDefaultBranch(extension.versioning.defaultBranch.orNull)
        return extension.versioning.branches.forBranch(metadata.branch, isDefault)
    }

    private fun createReleaseConfig(
        extension: TaglineExtension,
        branchConfig: BranchConfig,
        resolved: ResolvedVersion,
        cliOptions: ResolvedCliOptions,
        environment: Map<String, String>,
        offline: Boolean,
        repositoryDirectory: File,
    ): ReleaseConfig {
        val version = resolved.versionInfo
        val nextVersion = version.nextVersion
        val targetVersion = nextVersion.toString()
        val position = Position(
            revision = version.revision,
            branch = version.branch,
            onTag = version.releaseTag != null,
        )
        val annotationMessage = extension.releasing.annotation.message.get()
            .create(position, targetVersion, resolved.previousVersion)
        return ReleaseConfig(
            backend = extension.backend.get(),
            tagName = "${branchConfig.tagPrefix}$targetVersion",
            targetVersion = targetVersion,
            isPrerelease = nextVersion.preReleaseVersion().isPresent,
            revision = version.revision,
            branch = version.branch,
            existingReleaseTag = version.releaseTag,
            releaseAllowed = branchConfig.release,
            forcedVersion = cliOptions.forceVersionOverride != null,
            dryRun = cliOptions.dryRun,
            localOnly = cliOptions.localOnly,
            offline = offline,
            annotationMessage = annotationMessage,
            requireAheadOfRemote = extension.git.requireAheadOfRemote.get(),
            git = GitAuthConfig(
                email = extension.git.email.orNull,
                username = cliOptions.gitAuthUsername ?: extension.git.username.orNull,
                password = cliOptions.gitAuthPassword ?: extension.git.password.orNull,
                signing = extension.git.signing.get(),
                keyPath = extension.git.key.path.orNull,
                keyPassword = extension.git.key.password.orNull,
            ),
            environment = environment,
            repositoryDirectory = repositoryDirectory,
        )
    }
}

private fun configureProjectVersion(gradle: Gradle, version: VersionInfo, releaseConfig: ReleaseConfig) {
    gradle.lifecycle.beforeProject {
        project.version = version.currentVersion
        project.extensions.add("tagline", ProjectTaglineExtension(version))

        if (project.path == ":") {
            project.tasks.register<CurrentVersionTask>("currentVersion") {
                group = "versioning"
                description = "Prints the resolved build version"
                currentVersion.set(version.currentVersion)
            }
            project.tasks.register<ReleaseTask>("release") {
                group = "versioning"
                description = "Validates release eligibility and publishes the resolved release version"
                configureFrom(releaseConfig)
            }
        }
    }
}
