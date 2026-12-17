package pl.allegro.tech.build.repository

import pl.allegro.tech.build.execution.ProviderUnavailableException
import pl.allegro.tech.build.extension.TagLookup

internal class DelegatingTagReader(
    private val preferred: TagReader,
    fallback: () -> TagReader,
    private val reportFallback: (ProviderUnavailableException) -> Unit = LocalFallback::report,
) : TagReader {
    private val local: TagReader by lazy(fallback)

    override fun resolveTags(prefix: String, oldPrefix: String?, tagLookup: TagLookup): Tags = try {
        preferred.resolveTags(prefix, oldPrefix, tagLookup)
    } catch (failure: ProviderUnavailableException) {
        reportFallback(failure)
        LocalFallback.preservingFailure(failure) { local.resolveTags(prefix, oldPrefix, tagLookup) }
    }
}
