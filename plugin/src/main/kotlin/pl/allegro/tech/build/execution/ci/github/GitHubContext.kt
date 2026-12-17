package pl.allegro.tech.build.execution.ci.github

import java.io.File
import java.io.IOException
import java.net.URI
import org.gradle.api.GradleException
import pl.allegro.tech.build.execution.ApiAccess
import pl.allegro.tech.build.execution.EnvironmentField
import pl.allegro.tech.build.execution.EnvironmentVariables
import pl.allegro.tech.build.execution.ExecutionContext
import pl.allegro.tech.build.execution.HeaderCredential
import pl.allegro.tech.build.execution.ProviderUnavailableException
import pl.allegro.tech.build.execution.ci.ExecutionContextResolver
import pl.allegro.tech.build.execution.ci.ProviderReleaseClient
import pl.allegro.tech.build.execution.ci.ProviderReleaseSpec
import pl.allegro.tech.build.execution.ci.TagApiSpec
import pl.allegro.tech.build.execution.ci.selectCiTags
import pl.allegro.tech.build.execution.ci.EventTrigger
import pl.allegro.tech.build.extension.TagLookup
import pl.allegro.tech.build.releasing.ReleaseRequest
import pl.allegro.tech.build.releasing.SecretRedactor
import pl.allegro.tech.build.repository.RepositoryMetadata
import pl.allegro.tech.build.repository.Tags

internal data class GitHubContext(
    override val metadata: RepositoryMetadata,
    override val event: EventTrigger,
    override val fallback: ExecutionContext.Local,
    val repository: String?,
    val apiUrl: String,
    val credential: HeaderCredential?,
) : ExecutionContext.Ci {

    override fun selectTags(prefix: String, oldPrefix: String?, tagLookup: TagLookup, offline: Boolean): Tags =
        selectCiTags(SPEC, "event tag", prefix, oldPrefix, tagLookup, offline, ::apiAccess)

    override fun createRelease(request: ReleaseRequest) {
        val repo = repository?.takeIf(::isOwnerAndRepo)
            ?: throw GradleException("Cannot create GitHub release: GITHUB_REPOSITORY ('owner/repo') is required")
        val cred = credential
            ?: throw GradleException("Cannot create GitHub release: GH_TOKEN or GITHUB_TOKEN with 'contents: write' permission is required")
        val redactor = SecretRedactor(listOf(cred.value, cred.value.substringAfter(' ', "")))
        val endpoint = try {
            URI.create("${apiUrl.trimEnd('/')}/repos/$repo/releases")
        } catch (failure: IllegalArgumentException) {
            throw redactor.sanitize(GradleException("Cannot create GitHub release: GitHub API URL is not valid", failure))
        }
        val payload = linkedMapOf<String, Any>(
            "tag_name" to request.tagName,
            "target_commitish" to request.expectedRevision,
            "name" to request.tagName,
            "body" to request.message,
            "draft" to false,
            "prerelease" to request.isPrerelease,
        )
        ProviderReleaseClient(endpoint, cred, RELEASE_SPEC).use { it.createRelease(request, payload) }
    }

    fun apiAccess(): ApiAccess {
        val repository = repository
            ?: throw ProviderUnavailableException("GitHub branch builds require GITHUB_REPOSITORY")
        val credential = credential
            ?: throw ProviderUnavailableException("GitHub API lookup requires GH_TOKEN or GITHUB_TOKEN with contents: read")
        val endpoint = try {
            URI.create("${apiUrl.trimEnd('/')}/repos/$repository/tags")
        } catch (failure: IllegalArgumentException) {
            throw ProviderUnavailableException("GitHub API URL is not valid", failure)
        }
        return ApiAccess(endpoint, credential)
    }

    companion object : ExecutionContextResolver {
        private val SPEC = TagApiSpec("GitHub", "application/vnd.github+json", "per_page", 100, "sha")
        private val RELEASE_SPEC = ProviderReleaseSpec(
            providerName = "GitHub",
            acceptHeader = "application/vnd.github+json",
            permissionHint = "grant 'contents: write' to GITHUB_TOKEN or provide GH_TOKEN with repository write permissions",
        )

        override val variables: Map<EnvironmentField, List<String>> = mapOf(
            EnvironmentField.CI_HINT to listOf("GITHUB_ACTIONS"),
            EnvironmentField.EVENT_NAME to listOf("GITHUB_EVENT_NAME"),
            EnvironmentField.REF_TYPE to listOf("GITHUB_REF_TYPE"),
            EnvironmentField.REF_NAME to listOf("GITHUB_REF_NAME"),
            EnvironmentField.EVENT_PAYLOAD to listOf("GITHUB_EVENT_PATH"),
            EnvironmentField.REVISION to listOf("GITHUB_SHA"),
            EnvironmentField.REPOSITORY_ID to listOf("GITHUB_REPOSITORY"),
            EnvironmentField.API_URL to listOf("GITHUB_API_URL"),
            EnvironmentField.TOKEN to listOf("GH_TOKEN", "GITHUB_TOKEN"),
        )

        override fun resolve(
            environment: EnvironmentVariables,
            fallback: ExecutionContext.Local,
        ): GitHubContext {
            val payload = environment.maybeGet(EnvironmentField.EVENT_PAYLOAD)?.let(::readPayload)
            val events = GitHubEvents(
                environment.maybeGet(EnvironmentField.EVENT_NAME), environment.maybeGet(EnvironmentField.REF_TYPE),
                environment.maybeGet(EnvironmentField.REF_NAME), payload,
            )
            val tagged = events.event.currentTag != null
            val defaultBranch = events.defaultBranch
            if (!tagged && defaultBranch == null) {
                throw ProviderUnavailableException("GitHub branch builds require repository.default_branch in GITHUB_EVENT_PATH")
            }
            return GitHubContext(
                fallback = fallback,
                metadata = RepositoryMetadata(
                    revision = environment[EnvironmentField.REVISION],
                    branch = if (tagged) null else environment[EnvironmentField.REF_NAME],
                    defaultBranch = defaultBranch,
                ),
                event = events.event,
                repository = environment.maybeGet(EnvironmentField.REPOSITORY_ID),
                apiUrl = environment.maybeGet(EnvironmentField.API_URL) ?: "https://api.github.com",
                credential = environment.maybeGet(EnvironmentField.TOKEN)?.let { HeaderCredential("Authorization", "Bearer $it") },
            )
        }

        private fun readPayload(path: String): String = try {
            File(path).readText()
        } catch (failure: IOException) {
            throw ProviderUnavailableException("GitHub event payload could not be read", failure)
        }

        private fun isOwnerAndRepo(value: String): Boolean {
            val parts = value.split('/')
            return parts.size == 2 && parts.all(String::isNotBlank)
        }
    }
}
