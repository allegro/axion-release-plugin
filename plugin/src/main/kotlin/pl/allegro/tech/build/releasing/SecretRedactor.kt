package pl.allegro.tech.build.releasing

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Collections
import java.util.IdentityHashMap
import org.gradle.api.GradleException

internal class SecretRedactor(secrets: Iterable<String?>) {
    private val literals: List<String> = secrets
        .asSequence()
        .filterNotNull()
        .filter(String::isNotEmpty)
        .flatMap { secret ->
            sequenceOf(secret, URLEncoder.encode(secret, StandardCharsets.UTF_8))
        }
        .filter(String::isNotEmpty)
        .distinct()
        .sortedByDescending(String::length)
        .toList()

    fun redact(text: String): String {
        var sanitized = literals.fold(text) { acc, secret ->
            acc.replace(secret, REDACTED)
        }
        sanitized = URL_USERINFO_PATTERN.replace(sanitized) { match ->
            val scheme = match.groupValues[1]
            val userPrefix = match.groupValues[2]
            val secretPart = match.groupValues[3]
            if (secretPart == REDACTED) match.value else "$scheme$userPrefix$REDACTED@"
        }
        return sanitized
    }

    fun redactOrNull(text: String?): String? = text?.let(::redact)

    fun containsSecret(failure: Throwable): Boolean {
        val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        fun inspect(current: Throwable?): Boolean {
            if (current == null || !visited.add(current)) return false
            val message = current.message
            if (message != null && redact(message) != message) return true
            val localized = current.localizedMessage
            if (localized != null && redact(localized) != localized) return true
            if (inspect(current.cause)) return true
            return current.suppressed.any(::inspect)
        }
        return inspect(failure)
    }

    fun sanitize(failure: Throwable): GradleException {
        if (!containsSecret(failure) && failure is GradleException) {
            return failure
        }
        val message = redactOrNull(failure.message)?.takeIf(String::isNotBlank)
            ?: failure::class.simpleName
            ?: "Release failed"
        val cleanCause = failure.cause?.takeIf { !containsSecret(it) }
        return if (cleanCause != null) GradleException(message, cleanCause) else GradleException(message)
    }

    companion object {
        const val REDACTED = "[redacted]"

        val SECRET_ENV_VARIABLES: Set<String> = setOf(
            "GH_TOKEN",
            "GITHUB_TOKEN",
            "GITLAB_TOKEN",
            "CI_JOB_TOKEN",
            "GITEA_TOKEN",
        )

        private val URL_USERINFO_PATTERN = Regex("(https?://|ssh://)([^/@\\s:]+:)?([^/@\\s]+)@")

        fun from(
            environment: Map<String, String> = emptyMap(),
            git: GitAuthConfig? = null,
            extraSecrets: Iterable<String?> = emptyList(),
        ): SecretRedactor {
            val collected = buildList {
                SECRET_ENV_VARIABLES.forEach { add(environment[it]) }
                add(git?.password)
                if (!git?.password.isNullOrEmpty()) {
                    val basicPair = "${git.username.orEmpty()}:${git.password}"
                    add(Base64.getEncoder().encodeToString(basicPair.toByteArray(StandardCharsets.UTF_8)))
                }
                add(git?.keyPassword)
                addAll(extraSecrets)
            }
            return SecretRedactor(collected)
        }
    }
}
