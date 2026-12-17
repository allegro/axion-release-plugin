package pl.allegro.tech.build.execution

import pl.allegro.tech.build.execution.ci.EventTrigger
import pl.allegro.tech.build.extension.TagLookup
import pl.allegro.tech.build.releasing.ReleaseRequest
import pl.allegro.tech.build.repository.RepositoryMetadata
import pl.allegro.tech.build.repository.Tags

internal sealed interface ExecutionContext {
    data class Local(
        val executablePath: String?,
        val fallbackFailure: ProviderUnavailableException? = null,
    ) : ExecutionContext

    interface Ci : ExecutionContext {
        val metadata: RepositoryMetadata
        val event: EventTrigger
        val fallback: Local

        fun selectTags(prefix: String, oldPrefix: String?, tagLookup: TagLookup, offline: Boolean): Tags
        fun selectTags(prefix: String, tagLookup: TagLookup, offline: Boolean): Tags =
            selectTags(prefix, null, tagLookup, offline)
        fun createRelease(request: ReleaseRequest)
    }
}
