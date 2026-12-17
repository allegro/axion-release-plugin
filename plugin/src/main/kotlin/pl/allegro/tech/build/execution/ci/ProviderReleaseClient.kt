package pl.allegro.tech.build.execution.ci

import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import org.gradle.api.GradleException
import org.gradle.api.logging.Logging
import pl.allegro.tech.build.execution.HeaderCredential
import pl.allegro.tech.build.releasing.ReleaseRequest
import pl.allegro.tech.build.releasing.SecretRedactor
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

internal data class ProviderReleaseSpec(
    val providerName: String,
    val acceptHeader: String,
    val permissionHint: String,
)

internal class ProviderReleaseClient(
    private val endpoint: URI,
    private val credential: HeaderCredential,
    private val spec: ProviderReleaseSpec,
    extraSecrets: Iterable<String?> = emptyList(),
    connectTimeout: Duration = CONNECT_TIMEOUT,
    private val requestTimeout: Duration = REQUEST_TIMEOUT,
) : AutoCloseable {
    private val redactor = SecretRedactor(
        buildList {
            add(credential.value)
            val stripped = credential.value.substringAfter(' ', "")
            if (stripped.isNotBlank()) add(stripped)
            addAll(extraSecrets)
        },
    )
    private val client = HttpClient.newBuilder()
        .connectTimeout(connectTimeout)
        .build()

    override fun close() = client.close()

    fun createRelease(request: ReleaseRequest, payload: Map<String, Any>) {
        validateTarget()
        if (request.dryRun) {
            logger.lifecycle(
                redactor.redact(
                    "[dry-run] Would create ${spec.providerName} release ${request.tagName} at commit ${request.expectedRevision} via $endpoint",
                ),
            )
            return
        }

        val body = mapper.writeValueAsString(payload)
        val httpRequest = HttpRequest.newBuilder(endpoint)
            .timeout(requestTimeout)
            .header("Accept", spec.acceptHeader)
            .header("Content-Type", "application/json")
            .header(credential.name, credential.value)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()

        val response = try {
            client.send(httpRequest, HttpResponse.BodyHandlers.ofString())
        } catch (failure: IOException) {
            val detail = redactor.redactOrNull(failure.message)?.takeIf(String::isNotBlank)
            val suffix = if (detail != null) ": $detail" else ""
            throw redactor.sanitize(
                GradleException(
                    "Cannot create ${spec.providerName} release '${request.tagName}': request could not be completed$suffix",
                    failure,
                ),
            )
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw redactor.sanitize(
                GradleException(
                    "Cannot create ${spec.providerName} release '${request.tagName}': request was interrupted",
                    failure,
                ),
            )
        }

        val status = response.statusCode()
        if (status !in 200..299) {
            throw GradleException(formatHttpFailure(request, status, response.body()))
        }
        logger.lifecycle(
            redactor.redact(
                "Created ${spec.providerName} release ${request.tagName} at commit ${request.expectedRevision}",
            ),
        )
    }

    private fun validateTarget() {
        val scheme = endpoint.scheme?.lowercase()
        if (scheme !in SUPPORTED_SCHEMES || endpoint.host.isNullOrBlank()) {
            throw GradleException(
                redactor.redact("Cannot create ${spec.providerName} release: API URL '$endpoint' is not a valid HTTP(S) endpoint"),
            )
        }
        val rawToken = credential.value.substringAfter(' ', credential.value).trim()
        if (credential.name.isBlank() || credential.value.isBlank() || rawToken.isBlank()) {
            throw GradleException("Cannot create ${spec.providerName} release: ${spec.permissionHint}")
        }
    }

    private fun formatHttpFailure(request: ReleaseRequest, status: Int, responseBody: String): String {
        val detail = extractErrorDetail(responseBody)?.let { ": $it" } ?: ""
        val message = when (status) {
            401, 403 ->
                "Cannot create ${spec.providerName} release '${request.tagName}' (HTTP $status): " +
                    "${spec.permissionHint}$detail"
            404 ->
                "Cannot create ${spec.providerName} release '${request.tagName}' (HTTP 404): " +
                    "repository endpoint not found or token lacks write permissions (${spec.permissionHint})$detail"
            409, 422 ->
                "Cannot create ${spec.providerName} release '${request.tagName}' at commit ${request.expectedRevision} (HTTP $status): " +
                    "release or tag already exists, or target commit is invalid$detail"
            else ->
                "Cannot create ${spec.providerName} release '${request.tagName}' (HTTP $status)$detail"
        }
        return redactor.redact(message)
    }

    private fun extractErrorDetail(body: String): String? {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return null
        val extracted = try {
            extractJsonDetail(mapper.readTree(trimmed))
        } catch (_: JacksonException) {
            trimmed.lineSequence().firstOrNull(String::isNotBlank)?.trim()
        }
        return extracted?.takeIf(String::isNotBlank)?.take(MAX_DETAIL_LENGTH)
    }

    private fun extractJsonDetail(root: JsonNode): String? {
        val primary = sequenceOf("message", "error_description", "error")
            .map { root.path(it) }
            .firstNotNullOfOrNull(::renderJsonValue)
        val errorsNode = root.path("errors")
        val itemDetails = if (errorsNode.isArray && !errorsNode.isEmpty) {
            errorsNode.asSequence()
                .mapNotNull(::renderErrorEntry)
                .joinToString("; ")
                .takeIf(String::isNotBlank)
        } else {
            null
        }
        return when {
            primary != null && itemDetails != null -> "$primary ($itemDetails)"
            primary != null -> primary
            itemDetails != null -> itemDetails
            else -> null
        }
    }

    private fun renderErrorEntry(entry: JsonNode): String? {
        if (entry.isString) return entry.asString().takeIf(String::isNotBlank)
        if (!entry.isObject) return null
        val message = entry.path("message").asString().takeIf(String::isNotBlank)
        if (message != null) return message
        val parts = listOfNotNull(
            entry.path("resource").asString().takeIf(String::isNotBlank),
            entry.path("field").asString().takeIf(String::isNotBlank),
            entry.path("code").asString().takeIf(String::isNotBlank),
        )
        return parts.takeIf(List<String>::isNotEmpty)?.joinToString(".")
    }

    private fun renderJsonValue(node: JsonNode): String? = when {
        node.isMissingNode || node.isNull -> null
        node.isString -> node.asString().takeIf(String::isNotBlank)
        node.isObject || node.isArray -> node.toString().takeIf { it != "{}" && it != "[]" }
        else -> node.asString().takeIf(String::isNotBlank)
    }

    private companion object {
        val logger = Logging.getLogger(ProviderReleaseClient::class.java)
        val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(10)
        val REQUEST_TIMEOUT: Duration = Duration.ofSeconds(30)
        val SUPPORTED_SCHEMES: Set<String> = setOf("http", "https")
        const val MAX_DETAIL_LENGTH: Int = 240
        val mapper = JsonMapper()
    }
}
