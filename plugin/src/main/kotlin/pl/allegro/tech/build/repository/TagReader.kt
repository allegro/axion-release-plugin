package pl.allegro.tech.build.repository

import pl.allegro.tech.build.extension.TagLookup

internal fun interface TagReader {
    fun resolveTags(prefix: String, oldPrefix: String?, tagLookup: TagLookup): Tags

    fun resolveTags(prefix: String, tagLookup: TagLookup): Tags =
        resolveTags(prefix, null, tagLookup)
}
