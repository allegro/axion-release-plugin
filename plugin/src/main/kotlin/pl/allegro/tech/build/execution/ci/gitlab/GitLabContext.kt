package pl.allegro.tech.build.execution.ci.gitlab

import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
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

internal data class GitLabContext(
    override val metadata: RepositoryMetadata,
    override val event: EventTrigger,
    override val fallback: ExecutionContext.Local,
    val projectId: String?,
    val apiUrl: String?,
    val credential: HeaderCredential?,
) : ExecutionContext.Ci {

    override fun selectTags(prefix: String, oldPrefix: String?, tagLookup: TagLookup, offline: Boolean): Tags {
        if (event is EventTrigger.Other) {
            throw ProviderUnavailableException("GitLab pipeline source '${event.name}' is not supported yet for version resolution")
        }
        return selectCiTags(SPEC, "pipeline tag", prefix, oldPrefix, tagLookup, offline, ::apiAccess)
    }

    override fun createRelease(request: ReleaseRequest) {
        if (event is EventTrigger.Other) {
            throw GradleException("Cannot create GitLab release: GitLab pipeline source '${event.name}' is not supported")
        }
        val id = projectId?.takeIf(String::isNotBlank)
            ?: throw GradleException("Cannot create GitLab release: CI_PROJECT_ID is required")
        val baseApiUrl = apiUrl?.takeIf(String::isNotBlank)
            ?: throw GradleException("Cannot create GitLab release: CI_API_V4_URL is required")
        val cred = credential
            ?: throw GradleException("Cannot create GitLab release: GITLAB_TOKEN or CI_JOB_TOKEN with release write access is required")
        val redactor = SecretRedactor(listOf(cred.value))
        val encodedProjectId = encodePathSegment(id)
        val endpoint = try {
            URI.create("${baseApiUrl.trimEnd('/')}/projects/$encodedProjectId/releases")
        } catch (failure: IllegalArgumentException) {
            throw redactor.sanitize(GradleException("Cannot create GitLab release: GitLab API URL is not valid", failure))
        }
        val payload = linkedMapOf<String, Any>(
            "name" to request.tagName,
            "tag_name" to request.tagName,
            "ref" to request.expectedRevision,
            "tag_message" to request.message,
            "description" to request.message,
        )
        ProviderReleaseClient(endpoint, cred, RELEASE_SPEC).use { it.createRelease(request, payload) }
    }

    private fun apiAccess(): ApiAccess {
        val projectId = projectId ?: throw ProviderUnavailableException("GitLab branch builds require CI_PROJECT_ID")
        val apiUrl = apiUrl ?: throw ProviderUnavailableException("GitLab API lookup requires CI_API_V4_URL")
        val credential = credential
            ?: throw ProviderUnavailableException("GitLab API lookup requires GITLAB_TOKEN or CI_JOB_TOKEN with repository read access")
        val encodedProjectId = encodePathSegment(projectId)
        val endpoint = try {
            URI.create("${apiUrl.trimEnd('/')}/projects/$encodedProjectId/repository/tags")
        } catch (failure: IllegalArgumentException) {
            throw ProviderUnavailableException("GitLab API URL is not valid", failure)
        }
        return ApiAccess(endpoint, credential)
    }

    companion object : ExecutionContextResolver {
        private val SPEC = TagApiSpec("GitLab", "application/json", "per_page", 100, "id")
        private val RELEASE_SPEC = ProviderReleaseSpec(
            providerName = "GitLab",
            acceptHeader = "application/json",
            permissionHint = "provide GITLAB_TOKEN with 'api' / repository write access (CI_JOB_TOKEN may lack release write permissions)",
        )

        override val variables: Map<EnvironmentField, List<String>> = mapOf(
            EnvironmentField.CI_HINT to listOf("GITLAB_CI"),
            EnvironmentField.COMMIT_TAG to listOf("CI_COMMIT_TAG"),
            EnvironmentField.EVENT_NAME to listOf("CI_PIPELINE_SOURCE"),
            EnvironmentField.DEFAULT_BRANCH to listOf("CI_DEFAULT_BRANCH"),
            EnvironmentField.REF_NAME to listOf("CI_COMMIT_REF_NAME"),
            EnvironmentField.REVISION to listOf("CI_COMMIT_SHA"),
            EnvironmentField.REPOSITORY_ID to listOf("CI_PROJECT_ID"),
            EnvironmentField.API_URL to listOf("CI_API_V4_URL"),
            EnvironmentField.TOKEN to listOf("GITLAB_TOKEN"),
            EnvironmentField.JOB_TOKEN to listOf("CI_JOB_TOKEN"),
        )

        override fun resolve(
            environment: EnvironmentVariables,
            fallback: ExecutionContext.Local,
        ): GitLabContext {
            val event = GitLabEvents.detect(
                environment.maybeGet(EnvironmentField.COMMIT_TAG), environment.maybeGet(EnvironmentField.EVENT_NAME),
            )
            return GitLabContext(
                fallback = fallback,
                metadata = RepositoryMetadata(
                    revision = environment[EnvironmentField.REVISION],
                    branch = if (event.currentTag != null) null else environment[EnvironmentField.REF_NAME],
                    defaultBranch = environment[EnvironmentField.DEFAULT_BRANCH],
                ),
                event = event,
                projectId = environment.maybeGet(EnvironmentField.REPOSITORY_ID),
                apiUrl = environment.maybeGet(EnvironmentField.API_URL),
                credential = environment.maybeGet(EnvironmentField.TOKEN)?.let { HeaderCredential("PRIVATE-TOKEN", it) }
                    ?: environment.maybeGet(EnvironmentField.JOB_TOKEN)?.let { HeaderCredential("JOB-TOKEN", it) },
            )
        }

        private fun encodePathSegment(value: String): String =
            URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")
    }
}
