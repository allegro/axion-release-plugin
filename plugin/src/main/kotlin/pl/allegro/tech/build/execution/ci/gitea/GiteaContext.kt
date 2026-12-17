package pl.allegro.tech.build.execution.ci.gitea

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
import pl.allegro.tech.build.execution.ci.EventTrigger
import pl.allegro.tech.build.execution.ci.ExecutionContextResolver
import pl.allegro.tech.build.execution.ci.ProviderReleaseClient
import pl.allegro.tech.build.execution.ci.ProviderReleaseSpec
import pl.allegro.tech.build.execution.ci.TagApiSpec
import pl.allegro.tech.build.execution.ci.selectCiTags
import pl.allegro.tech.build.extension.TagLookup
import pl.allegro.tech.build.releasing.ReleaseRequest
import pl.allegro.tech.build.releasing.SecretRedactor
import pl.allegro.tech.build.repository.RepositoryMetadata
import pl.allegro.tech.build.repository.Tags

/**
 * Gitea Actions. It shares no code with the GitHub integration: Gitea only mimics GitHub's environment variable names,
 * and its API, pagination, and authorization are its own contract.
 */
internal data class GiteaContext(
    override val metadata: RepositoryMetadata,
    override val event: EventTrigger,
    override val fallback: ExecutionContext.Local,
    val repository: String?,
    val apiUrl: String?,
    val credential: HeaderCredential?,
) : ExecutionContext.Ci {

    override fun selectTags(prefix: String, oldPrefix: String?, tagLookup: TagLookup, offline: Boolean): Tags =
        selectCiTags(SPEC, "event tag", prefix, oldPrefix, tagLookup, offline, ::apiAccess)

    override fun createRelease(request: ReleaseRequest) {
        val repo = repository?.takeIf(::isOwnerAndRepo)
            ?: throw GradleException("Cannot create Gitea release: GITHUB_REPOSITORY ('owner/repo') is required")
        val baseApiUrl = apiUrl?.takeIf(String::isNotBlank)
            ?: throw GradleException("Cannot create Gitea release: GITHUB_API_URL is required")
        val cred = credential
            ?: throw GradleException("Cannot create Gitea release: GITEA_TOKEN or GITHUB_TOKEN with repository write access is required")
        val redactor = SecretRedactor(listOf(cred.value, cred.value.substringAfter(' ', "")))
        val endpoint = try {
            URI.create("${baseApiUrl.trimEnd('/')}/repos/$repo/releases")
        } catch (failure: IllegalArgumentException) {
            throw redactor.sanitize(GradleException("Cannot create Gitea release: Gitea API URL is not valid", failure))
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

    private fun apiAccess(): ApiAccess {
        val repository = repository ?: throw ProviderUnavailableException("Gitea branch builds require GITHUB_REPOSITORY")
        val apiUrl = apiUrl ?: throw ProviderUnavailableException("Gitea API lookup requires GITHUB_API_URL")
        val credential = credential ?: throw ProviderUnavailableException("Gitea API lookup requires GITEA_TOKEN or GITHUB_TOKEN")
        val endpoint = try {
            URI.create("${apiUrl.trimEnd('/')}/repos/$repository/tags")
        } catch (failure: IllegalArgumentException) {
            throw ProviderUnavailableException("Gitea API URL is not valid", failure)
        }
        return ApiAccess(endpoint, credential)
    }

    companion object : ExecutionContextResolver {
        private val SPEC = TagApiSpec("Gitea", "application/json", "limit", 50, "sha")
        private val RELEASE_SPEC = ProviderReleaseSpec(
            providerName = "Gitea",
            acceptHeader = "application/json",
            permissionHint = "provide GITEA_TOKEN or GITHUB_TOKEN with repository write access",
        )

        override val variables: Map<EnvironmentField, List<String>> = mapOf(
            EnvironmentField.CI_HINT to listOf("GITEA_ACTIONS"),
            EnvironmentField.EVENT_NAME to listOf("GITHUB_EVENT_NAME"),
            EnvironmentField.REF_TYPE to listOf("GITHUB_REF_TYPE"),
            EnvironmentField.REF_NAME to listOf("GITHUB_REF_NAME"),
            EnvironmentField.EVENT_PAYLOAD to listOf("GITHUB_EVENT_PATH"),
            EnvironmentField.REVISION to listOf("GITHUB_SHA"),
            EnvironmentField.REPOSITORY_ID to listOf("GITHUB_REPOSITORY"),
            EnvironmentField.API_URL to listOf("GITHUB_API_URL"),
            EnvironmentField.TOKEN to listOf("GITEA_TOKEN", "GITHUB_TOKEN"),
        )

        override fun resolve(environment: EnvironmentVariables, fallback: ExecutionContext.Local): GiteaContext {
            val payload = environment.maybeGet(EnvironmentField.EVENT_PAYLOAD)?.let(::readPayload)
            val events = GiteaEvents(
                environment.maybeGet(EnvironmentField.EVENT_NAME), environment.maybeGet(EnvironmentField.REF_TYPE),
                environment.maybeGet(EnvironmentField.REF_NAME), payload,
            )
            val tagged = events.event.currentTag != null
            val defaultBranch = events.defaultBranch
            if (!tagged && defaultBranch == null) {
                throw ProviderUnavailableException("Gitea branch builds require repository.default_branch in GITHUB_EVENT_PATH")
            }
            return GiteaContext(
                fallback = fallback,
                metadata = RepositoryMetadata(
                    revision = environment[EnvironmentField.REVISION],
                    branch = if (tagged) null else environment[EnvironmentField.REF_NAME],
                    defaultBranch = defaultBranch,
                ),
                event = events.event,
                repository = environment.maybeGet(EnvironmentField.REPOSITORY_ID),
                apiUrl = environment.maybeGet(EnvironmentField.API_URL),
                credential = environment.maybeGet(EnvironmentField.TOKEN)?.let { HeaderCredential("Authorization", "token $it") },
            )
        }

        private fun readPayload(path: String): String = try {
            File(path).readText()
        } catch (failure: IOException) {
            throw ProviderUnavailableException("Gitea event payload could not be read", failure)
        }

        private fun isOwnerAndRepo(value: String): Boolean {
            val parts = value.split('/')
            return parts.size == 2 && parts.all(String::isNotBlank)
        }
    }
}
