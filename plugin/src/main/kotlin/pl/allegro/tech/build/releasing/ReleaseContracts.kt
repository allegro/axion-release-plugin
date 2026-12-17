package pl.allegro.tech.build.releasing

import com.github.zafarkhaja.semver.Version
import java.io.File
import org.gradle.api.provider.ProviderFactory
import pl.allegro.tech.build.extension.Backend

internal data class GitAuthConfig(
    val email: String?,
    val username: String?,
    val password: String?,
    val signing: Boolean,
    val keyPath: String?,
    val keyPassword: String?,
) {
    override fun toString(): String =
        "GitAuthConfig(email=$email, username=$username, password=${password?.let { "[redacted]" }}, " +
            "signing=$signing, keyPath=$keyPath, keyPassword=${keyPassword?.let { "[redacted]" }})"
}

internal data class ReleaseRequest(
    val tagName: String,
    val targetVersion: String,
    val isPrerelease: Boolean,
    val message: String,
    val expectedRevision: String,
    val branch: String?,
    val dryRun: Boolean,
    val localOnly: Boolean,
    val requireAheadOfRemote: Boolean,
    val git: GitAuthConfig,
    val offline: Boolean = false,
)

internal fun interface ReleaseWriter {
    fun release(request: ReleaseRequest)
}

internal data class ReleaseConfig(
    val backend: Backend,
    val tagName: String,
    val targetVersion: String,
    val isPrerelease: Boolean,
    val revision: String,
    val branch: String?,
    val existingReleaseTag: String?,
    val releaseAllowed: Boolean,
    val forcedVersion: Boolean,
    val dryRun: Boolean,
    val localOnly: Boolean,
    val offline: Boolean,
    val annotationMessage: String,
    val requireAheadOfRemote: Boolean,
    val git: GitAuthConfig,
    val environment: Map<String, String>,
    val repositoryDirectory: File,
)

internal data class ResolvedCliOptions(
    val initialVersionOverride: String?,
    val oldPrefix: String?,
    val forceVersionOverride: String?,
    val dryRun: Boolean,
    val localOnly: Boolean,
    val gitAuthUsername: String?,
    val gitAuthPassword: String?,
)

internal object CliOptions {
    const val INITIAL_VERSION_PROPERTY = "tagline.initialVersion"
    const val OLD_PREFIX_PROPERTY = "tagline.oldPrefix"
    const val OLD_PREFIX_ENV = "TAGLINE_OLD_PREFIX"
    const val FORCE_VERSION_PROPERTY = "tagline.forceVersion"
    const val DRY_RUN_PROPERTY = "tagline.dryRun"
    const val LOCAL_ONLY_PROPERTY = "tagline.localOnly"
    const val GIT_AUTH_USERNAME_PROPERTY = "tagline.git.auth.username"
    const val GIT_AUTH_PASSWORD_PROPERTY = "tagline.git.auth.password"

    fun from(providers: ProviderFactory): ResolvedCliOptions {
        val forceVersionOverride = providers.gradleProperty(FORCE_VERSION_PROPERTY).orNull
        parseForceVersion(forceVersionOverride)
        return ResolvedCliOptions(
            initialVersionOverride = providers.gradleProperty(INITIAL_VERSION_PROPERTY).orNull,
            oldPrefix = resolveOldPrefix(
                propertyValue = providers.gradleProperty(OLD_PREFIX_PROPERTY).orNull,
                envValue = providers.environmentVariable(OLD_PREFIX_ENV).orNull,
            ),
            forceVersionOverride = forceVersionOverride,
            dryRun = parseFlag(DRY_RUN_PROPERTY, providers.gradleProperty(DRY_RUN_PROPERTY).orNull),
            localOnly = parseFlag(LOCAL_ONLY_PROPERTY, providers.gradleProperty(LOCAL_ONLY_PROPERTY).orNull),
            gitAuthUsername = providers.gradleProperty(GIT_AUTH_USERNAME_PROPERTY).orNull,
            gitAuthPassword = providers.gradleProperty(GIT_AUTH_PASSWORD_PROPERTY).orNull,
        )
    }

    fun parseFlag(propertyName: String, rawValue: String?): Boolean = when {
        rawValue == null -> false
        rawValue.isEmpty() || rawValue.equals("true", ignoreCase = true) -> true
        rawValue.equals("false", ignoreCase = true) -> false
        else -> throw IllegalArgumentException("$propertyName must be empty, 'true', or 'false': $rawValue")
    }

    fun parseForceVersion(rawValue: String?): Version? = rawValue?.let { raw ->
        Version.tryParse(raw).orElseThrow {
            IllegalArgumentException("$FORCE_VERSION_PROPERTY must be a SemVer version: $raw")
        }
    }

    fun resolveOldPrefix(propertyValue: String?, envValue: String?): String? =
        propertyValue ?: envValue
}
