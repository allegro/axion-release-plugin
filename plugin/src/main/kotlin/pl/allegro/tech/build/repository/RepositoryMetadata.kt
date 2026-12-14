package pl.allegro.tech.build.repository

internal data class RepositoryMetadata(
    val revision: String,
    val branch: String?,
    val defaultBranch: String?,
) {
    fun isDefaultBranch(configuredDefaultBranch: String?): Boolean {
        val resolved = configuredDefaultBranch ?: defaultBranch
        if (branch == null) return false
        if (branch == resolved) return true
        return resolved == null && branch in DEFAULT_BRANCH_FALLBACKS
    }

    private companion object {
        val DEFAULT_BRANCH_FALLBACKS = setOf("main", "master")
    }
}
