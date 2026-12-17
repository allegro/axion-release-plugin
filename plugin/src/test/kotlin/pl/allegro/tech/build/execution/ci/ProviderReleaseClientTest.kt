package pl.allegro.tech.build.execution.ci

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.gradle.api.GradleException
import pl.allegro.tech.build.execution.ExecutionContext
import pl.allegro.tech.build.execution.HeaderCredential
import pl.allegro.tech.build.execution.ci.gitea.GiteaContext
import pl.allegro.tech.build.execution.ci.github.GitHubContext
import pl.allegro.tech.build.execution.ci.gitlab.GitLabContext
import pl.allegro.tech.build.releasing.GitAuthConfig
import pl.allegro.tech.build.releasing.ReleaseRequest
import pl.allegro.tech.build.releasing.SecretRedactor
import pl.allegro.tech.build.repository.RepositoryMetadata
import tools.jackson.databind.json.JsonMapper

class ProviderReleaseClientTest {
    private val mapper = JsonMapper()
    private val revision = "0123456789abcdef0123456789abcdef01234567"
    private val metadata = RepositoryMetadata(revision = revision, branch = "main", defaultBranch = "main")
    private val localFallback = ExecutionContext.Local(executablePath = null)

    @Test
    fun `GitHubContext posts release and prerelease payloads with expected headers`() {
        val captured = mutableListOf<CapturedRequest>()
        withServer { serverUrl, register ->
            register("/repos/example/library/releases") { exchange ->
                captured += capture(exchange)
                respond(exchange, """{"id":1,"html_url":"https://github.com/example/library/releases/tag/v1.2.3"}""", status = 201)
            }
            val context = GitHubContext(
                metadata = metadata,
                event = EventTrigger.BranchPush,
                fallback = localFallback,
                repository = "example/library",
                apiUrl = "$serverUrl/",
                credential = HeaderCredential("Authorization", "Bearer ghp_test_token"),
            )

            context.createRelease(releaseRequest(tagName = "v1.2.3", targetVersion = "1.2.3", isPrerelease = false, message = "Line 1\nLine \"2\""))
            context.createRelease(releaseRequest(tagName = "v2.0.0-rc.1", targetVersion = "2.0.0-rc.1", isPrerelease = true, message = "RC notes"))
        }

        assertEquals(2, captured.size)
        val first = captured[0]
        assertEquals("POST", first.method)
        assertEquals("/repos/example/library/releases", first.path)
        assertEquals("application/vnd.github+json", first.accept)
        assertEquals("application/json", first.contentType)
        assertEquals("Bearer ghp_test_token", first.authorization)
        val firstJson = mapper.readTree(first.body)
        assertEquals("v1.2.3", firstJson.path("tag_name").asString())
        assertEquals(revision, firstJson.path("target_commitish").asString())
        assertEquals("v1.2.3", firstJson.path("name").asString())
        assertEquals("Line 1\nLine \"2\"", firstJson.path("body").asString())
        assertEquals(false, firstJson.path("draft").asBoolean())
        assertEquals(false, firstJson.path("prerelease").asBoolean())

        val secondJson = mapper.readTree(captured[1].body)
        assertEquals("v2.0.0-rc.1", secondJson.path("tag_name").asString())
        assertEquals(true, secondJson.path("prerelease").asBoolean())
        assertEquals(false, secondJson.path("draft").asBoolean())
    }

    @Test
    fun `GitLabContext posts release payload with PRIVATE-TOKEN JOB-TOKEN and URL-encoded project ID`() {
        val captured = mutableListOf<CapturedRequest>()
        withServer { serverUrl, register ->
            register("/api/v4/projects/") { exchange ->
                captured += capture(exchange)
                respond(exchange, """{"tag_name":"v0.1.0"}""", status = 201)
            }
            val numericProject = GitLabContext(
                metadata = metadata,
                event = EventTrigger.BranchPush,
                fallback = localFallback,
                projectId = "42",
                apiUrl = "$serverUrl/api/v4/",
                credential = HeaderCredential("PRIVATE-TOKEN", "glpat-fixture"),
            )
            numericProject.createRelease(releaseRequest(tagName = "v0.1.0", targetVersion = "0.1.0", isPrerelease = false, message = "Initial release"))

            val pathProject = GitLabContext(
                metadata = metadata,
                event = EventTrigger.Manual("web"),
                fallback = localFallback,
                projectId = "group/sub/library",
                apiUrl = "$serverUrl/api/v4",
                credential = HeaderCredential("JOB-TOKEN", "job-fixture"),
            )
            pathProject.createRelease(releaseRequest(tagName = "v1.0.0-rc.1", targetVersion = "1.0.0-rc.1", isPrerelease = true, message = "Annotated note"))
        }

        assertEquals(2, captured.size)
        val first = captured[0]
        assertEquals("POST", first.method)
        assertEquals("/api/v4/projects/42/releases", first.rawPath)
        assertEquals("application/json", first.accept)
        assertEquals("application/json", first.contentType)
        assertEquals("glpat-fixture", first.header("PRIVATE-TOKEN"))
        val firstJson = mapper.readTree(first.body)
        assertEquals(setOf("name", "tag_name", "ref", "tag_message", "description"), firstJson.properties().map { it.key }.toSet())
        assertEquals("v0.1.0", firstJson.path("name").asString())
        assertEquals("v0.1.0", firstJson.path("tag_name").asString())
        assertEquals(revision, firstJson.path("ref").asString())
        assertEquals("Initial release", firstJson.path("tag_message").asString())
        assertEquals("Initial release", firstJson.path("description").asString())

        val second = captured[1]
        assertEquals("/api/v4/projects/group%2Fsub%2Flibrary/releases", second.rawPath)
        assertEquals("job-fixture", second.header("JOB-TOKEN"))
    }

    @Test
    fun `GiteaContext posts release and prerelease payloads with token authorization`() {
        val captured = mutableListOf<CapturedRequest>()
        withServer { serverUrl, register ->
            register("/api/v1/repos/example/library/releases") { exchange ->
                captured += capture(exchange)
                respond(exchange, """{"id":7}""", status = 201)
            }
            val context = GiteaContext(
                metadata = metadata,
                event = EventTrigger.BranchPush,
                fallback = localFallback,
                repository = "example/library",
                apiUrl = "$serverUrl/api/v1",
                credential = HeaderCredential("Authorization", "token gitea-secret"),
            )

            context.createRelease(releaseRequest(tagName = "v0.2.0-beta.1", targetVersion = "0.2.0-beta.1", isPrerelease = true, message = "Beta release"))
        }

        assertEquals(1, captured.size)
        val req = captured.single()
        assertEquals("POST", req.method)
        assertEquals("/api/v1/repos/example/library/releases", req.path)
        assertEquals("application/json", req.accept)
        assertEquals("application/json", req.contentType)
        assertEquals("token gitea-secret", req.authorization)
        val json = mapper.readTree(req.body)
        assertEquals("v0.2.0-beta.1", json.path("tag_name").asString())
        assertEquals(revision, json.path("target_commitish").asString())
        assertEquals("v0.2.0-beta.1", json.path("name").asString())
        assertEquals("Beta release", json.path("body").asString())
        assertEquals(false, json.path("draft").asBoolean())
        assertEquals(true, json.path("prerelease").asBoolean())
    }

    @Test
    fun `dryRun validates coordinates and credentials across all providers without sending POST requests`() {
        val captured = mutableListOf<CapturedRequest>()
        withServer { serverUrl, register ->
            register("/") { exchange ->
                captured += capture(exchange)
                respond(exchange, "{}", status = 201)
            }
            val dryRunReq = releaseRequest(dryRun = true)

            GitHubContext(
                metadata = metadata,
                event = EventTrigger.BranchPush,
                fallback = localFallback,
                repository = "example/library",
                apiUrl = serverUrl,
                credential = HeaderCredential("Authorization", "Bearer gh-token"),
            ).createRelease(dryRunReq)

            GitLabContext(
                metadata = metadata,
                event = EventTrigger.BranchPush,
                fallback = localFallback,
                projectId = "42",
                apiUrl = "$serverUrl/api/v4",
                credential = HeaderCredential("PRIVATE-TOKEN", "gl-token"),
            ).createRelease(dryRunReq)

            GiteaContext(
                metadata = metadata,
                event = EventTrigger.BranchPush,
                fallback = localFallback,
                repository = "example/library",
                apiUrl = "$serverUrl/api/v1",
                credential = HeaderCredential("Authorization", "token gitea-token"),
            ).createRelease(dryRunReq)

            assertTrue(captured.isEmpty(), "dryRun must not send any HTTP requests")

            // Missing tokens, missing coordinates, invalid URLs, and unsupported GitLab events still fail in dryRun
            assertTrue(
                assertFailsWith<GradleException> {
                    GitHubContext(metadata, EventTrigger.BranchPush, localFallback, "example/library", serverUrl, credential = null)
                        .createRelease(dryRunReq)
                }.message!!.contains("GH_TOKEN or GITHUB_TOKEN"),
            )
            assertTrue(
                assertFailsWith<GradleException> {
                    GitHubContext(metadata, EventTrigger.BranchPush, localFallback, repository = "invalid-repo", serverUrl, HeaderCredential("Authorization", "Bearer test-token"))
                        .createRelease(dryRunReq)
                }.message!!.contains("GITHUB_REPOSITORY"),
            )
            assertTrue(
                assertFailsWith<GradleException> {
                    GitHubContext(metadata, EventTrigger.BranchPush, localFallback, "example/library", apiUrl = "not-a-url", HeaderCredential("Authorization", "Bearer test-token"))
                        .createRelease(dryRunReq)
                }.message!!.contains("not a valid HTTP(S) endpoint"),
            )
            assertTrue(
                assertFailsWith<GradleException> {
                    GitLabContext(metadata, EventTrigger.BranchPush, localFallback, "42", "$serverUrl/api/v4", credential = null)
                        .createRelease(dryRunReq)
                }.message!!.contains("GITLAB_TOKEN or CI_JOB_TOKEN"),
            )
            assertTrue(
                assertFailsWith<GradleException> {
                    GitLabContext(metadata, EventTrigger.Other("merge_request_event"), localFallback, "42", "$serverUrl/api/v4", HeaderCredential("JOB-TOKEN", "test-token"))
                        .createRelease(dryRunReq)
                }.message!!.contains("merge_request_event"),
            )
            assertTrue(
                assertFailsWith<GradleException> {
                    GiteaContext(metadata, EventTrigger.BranchPush, localFallback, "example/library", apiUrl = null, HeaderCredential("Authorization", "token test-token"))
                        .createRelease(dryRunReq)
                }.message!!.contains("GITHUB_API_URL"),
            )
            assertTrue(
                assertFailsWith<GradleException> {
                    GiteaContext(metadata, EventTrigger.BranchPush, localFallback, "example/library", "$serverUrl/api/v1", credential = null)
                        .createRelease(dryRunReq)
                }.message!!.contains("GITEA_TOKEN or GITHUB_TOKEN"),
            )
        }
    }

    @Test
    fun `HTTP status codes and transport errors map to actionable redacted GradleExceptions`() {
        val secretToken = "ghp_ultra_secret_token_98765"
        withServer { serverUrl, register ->
            var status = 403
            var responseBody = """{"message":"Resource not accessible by integration for token $secretToken"}"""
            register("/releases") { exchange ->
                respond(exchange, responseBody, status = status)
            }

            fun invoke(spec: ProviderReleaseSpec, headerName: String = "Authorization", headerValue: String = "Bearer $secretToken"): GradleException =
                ProviderReleaseClient(
                    endpoint = URI.create("$serverUrl/releases"),
                    credential = HeaderCredential(headerName, headerValue),
                    spec = spec,
                ).use { client ->
                    assertFailsWith<GradleException> {
                        client.createRelease(releaseRequest(), mapOf("tag_name" to "v1.0.0"))
                    }
                }

            val githubSpec = ProviderReleaseSpec(
                "GitHub",
                "application/vnd.github+json",
                "grant 'contents: write' to GITHUB_TOKEN or provide GH_TOKEN with repository write permissions",
            )
            val gitlabSpec = ProviderReleaseSpec(
                "GitLab",
                "application/json",
                "provide GITLAB_TOKEN with 'api' / repository write access (CI_JOB_TOKEN may lack release write permissions)",
            )

            // 403 with echoed secret token: permission hint included and token redacted
            val forbidden = invoke(githubSpec)
            assertTrue(forbidden.message!!.contains("HTTP 403"), forbidden.message)
            assertTrue(forbidden.message!!.contains("contents: write"), forbidden.message)
            assertFalse(forbidden.message!!.contains(secretToken), forbidden.message)
            assertTrue(forbidden.message!!.contains("[redacted]"), forbidden.message)

            // 401 on GitLab: includes GITLAB_TOKEN / CI_JOB_TOKEN hint
            status = 401
            responseBody = """{"error":"insufficient_scope","error_description":"Token glpat_secret_42 denied"}"""
            val gitlabUnauthorized = invoke(gitlabSpec, "JOB-TOKEN", "glpat_secret_42")
            assertTrue(gitlabUnauthorized.message!!.contains("HTTP 401"), gitlabUnauthorized.message)
            assertTrue(gitlabUnauthorized.message!!.contains("GITLAB_TOKEN"), gitlabUnauthorized.message)
            assertFalse(gitlabUnauthorized.message!!.contains("glpat_secret_42"), gitlabUnauthorized.message)

            // 422 duplicate tag/release with GitHub errors array
            status = 422
            responseBody = """{"message":"Validation Failed","errors":[{"resource":"Release","code":"already_exists","field":"tag_name"}]}"""
            val duplicate = invoke(githubSpec)
            assertTrue(duplicate.message!!.contains("HTTP 422"), duplicate.message)
            assertTrue(duplicate.message!!.contains("already exists"), duplicate.message)
            assertTrue(duplicate.message!!.contains("Release.tag_name.already_exists"), duplicate.message)

            // 409 conflict on GitLab
            status = 409
            responseBody = """{"message":"Release already exists"}"""
            val conflict = invoke(gitlabSpec, "PRIVATE-TOKEN", secretToken)
            assertTrue(conflict.message!!.contains("HTTP 409"), conflict.message)
            assertTrue(conflict.message!!.contains("Release already exists"), conflict.message)

            // 404 not found
            status = 404
            responseBody = """{"message":"Not Found"}"""
            val notFound = invoke(githubSpec)
            assertTrue(notFound.message!!.contains("HTTP 404"), notFound.message)
            assertTrue(notFound.message!!.contains("contents: write"), notFound.message)

            // 502 plain text
            status = 502
            responseBody = "Bad Gateway from upstream"
            val gateway = invoke(githubSpec)
            assertTrue(gateway.message!!.contains("HTTP 502"), gateway.message)
            assertTrue(gateway.message!!.contains("Bad Gateway from upstream"), gateway.message)
        }

        // Transport failure preserves clean IOException cause
        withServer { serverUrl, register ->
            register("/releases") { it.close() }
            val failure = ProviderReleaseClient(
                endpoint = URI.create("$serverUrl/releases"),
                credential = HeaderCredential("Authorization", "Bearer $secretToken"),
                spec = ProviderReleaseSpec("GitHub", "application/vnd.github+json", "grant contents: write"),
            ).use { client ->
                assertFailsWith<GradleException> {
                    client.createRelease(releaseRequest(), mapOf("tag_name" to "v1.0.0"))
                }
            }
            assertTrue(failure.message!!.contains("request could not be completed"), failure.message)
            assertIs<IOException>(failure.cause)
        }

        // SecretRedactor.sanitize strips tainted causes while keeping redacted top-level message
        val redactor = SecretRedactor(listOf(secretToken))
        val taintedCause = IOException("Proxy rejected Bearer $secretToken at https://bot:inline_pw@example.com")
        val sanitized = redactor.sanitize(RuntimeException("Failed for $secretToken", taintedCause))
        assertFalse(sanitized.message!!.contains(secretToken), sanitized.message)
        assertNull(sanitized.cause, "Tainted cause must be stripped so --stacktrace cannot leak secrets")
    }

    private fun releaseRequest(
        tagName: String = "v1.0.0",
        targetVersion: String = "1.0.0",
        isPrerelease: Boolean = false,
        message: String = "Released version 1.0.0",
        dryRun: Boolean = false,
    ) = ReleaseRequest(
        tagName = tagName,
        targetVersion = targetVersion,
        isPrerelease = isPrerelease,
        message = message,
        expectedRevision = revision,
        branch = "main",
        dryRun = dryRun,
        localOnly = false,
        requireAheadOfRemote = true,
        git = GitAuthConfig(null, null, null, signing = false, keyPath = null, keyPassword = null),
    )

    private data class CapturedRequest(
        val method: String,
        val path: String,
        val rawPath: String,
        val accept: String?,
        val contentType: String?,
        val authorization: String?,
        val headers: com.sun.net.httpserver.Headers,
        val body: String,
    ) {
        fun header(name: String): String? = headers.getFirst(name)
    }

    private fun capture(exchange: HttpExchange): CapturedRequest {
        val copiedHeaders = com.sun.net.httpserver.Headers().apply { putAll(exchange.requestHeaders) }
        return CapturedRequest(
            method = exchange.requestMethod,
            path = exchange.requestURI.path,
            rawPath = exchange.requestURI.rawPath,
            accept = exchange.requestHeaders.getFirst("Accept"),
            contentType = exchange.requestHeaders.getFirst("Content-Type"),
            authorization = exchange.requestHeaders.getFirst("Authorization"),
            headers = copiedHeaders,
            body = exchange.requestBody.bufferedReader().readText(),
        )
    }

    private fun respond(exchange: HttpExchange, body: String, status: Int = 200) {
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun withServer(block: (serverUrl: String, register: (String, (HttpExchange) -> Unit) -> Unit) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}"
            block(url) { path, handler -> server.createContext(path, handler) }
        } finally {
            server.stop(0)
        }
    }
}
