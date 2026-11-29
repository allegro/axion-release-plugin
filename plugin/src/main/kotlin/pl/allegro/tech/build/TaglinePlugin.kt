@file:Suppress("UnstableApiUsage")

package pl.allegro.tech.build

import org.gradle.api.Plugin
import org.gradle.api.initialization.Settings
import org.gradle.kotlin.dsl.create
import org.gradle.kotlin.dsl.register
import pl.allegro.tech.build.execution.ExecutionContexts
import pl.allegro.tech.build.extension.ProjectTaglineExtension
import pl.allegro.tech.build.extension.TaglineExtension
import pl.allegro.tech.build.repository.RepositoryMetadata
import pl.allegro.tech.build.repository.RepositoryMetadataSource
import pl.allegro.tech.build.repository.TagsSource
import pl.allegro.tech.build.versioning.BranchConfig
import pl.allegro.tech.build.versioning.VersionResolver

class TaglinePlugin : Plugin<Settings> {
    override fun apply(settings: Settings) {
        val extension = settings.extensions.create<TaglineExtension>("tagline")

        settings.gradle.settingsEvaluated {
            val environment = ExecutionContexts.variables.mapNotNull { name ->
                settings.providers.environmentVariable(name).orNull?.let { name to it }
            }.toMap()

            val metadata = settings.providers.of(RepositoryMetadataSource::class.java) {
                parameters.backend.set(extension.backend)
                parameters.environment.set(environment)
                parameters.directory.set(settings.settingsDir)
            }.get()

            val branchConfig = branchConfig(extension, metadata)

            val tags = settings.providers.of(TagsSource::class.java) {
                parameters.backend.set(extension.backend)
                parameters.environment.set(environment)
                parameters.directory.set(settings.settingsDir)
                parameters.prefix.set(branchConfig.tagPrefix)
                parameters.tagLookup.set(branchConfig.tagLookup)
                parameters.offline.set(settings.gradle.startParameter.isOffline)
            }.get()

            val resolver = VersionResolver(
                metadata = metadata,
                initialVersion = extension.initialVersion.get(),
                initialVersionOverride = settings.providers.gradleProperty("tagline.initialVersion").orNull,
                branchConfig = branchConfig,
            )

            val version = resolver.resolve(tags)
            extension.versionInfo.value(version).disallowChanges()
            configureProjectVersion(version)
        }
    }

    private fun branchConfig(extension: TaglineExtension, metadata: RepositoryMetadata): BranchConfig {
        val isDefault = isDefaultBranch(extension, metadata)
        val config = extension.versioning.branches.forBranch(metadata.branch, isDefault)

        require(!config.snapshot.enabled || config.snapshot.suffix.isNotBlank()) {
            "An enabled snapshot requires a nonempty snapshot.suffix"
        }
        return config
    }

    private fun isDefaultBranch(extension: TaglineExtension, metadata: RepositoryMetadata): Boolean {
        val defaultBranch = extension.versioning.defaultBranch.orNull ?: metadata.defaultBranch

        if (metadata.branch == null) {
            return false
        }
        if (metadata.branch == defaultBranch) {
            return true
        }
        return defaultBranch == null && metadata.branch in listOf("main", "master")
    }

    private fun Settings.configureProjectVersion(version: VersionInfo) {
        settings.gradle.lifecycle.beforeProject {
            project.version = version.currentVersion
            project.extensions.add("tagline", ProjectTaglineExtension(version))

            if (project.path == ":") {
                project.tasks.register<CurrentVersionTask>("currentVersion") {
                    group = "versioning"
                    description = "Prints the resolved build version"
                    currentVersion.set(version.currentVersion)
                }
            }
        }
    }
}
