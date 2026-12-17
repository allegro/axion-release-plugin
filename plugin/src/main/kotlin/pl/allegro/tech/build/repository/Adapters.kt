package pl.allegro.tech.build.repository

import java.io.File
import org.gradle.api.GradleException
import pl.allegro.tech.build.execution.ExecutionContext
import pl.allegro.tech.build.execution.local.JGitEnvironment
import pl.allegro.tech.build.execution.local.LocalGitEnvironment
import pl.allegro.tech.build.execution.local.LocalRepository
import pl.allegro.tech.build.extension.Backend
import pl.allegro.tech.build.releasing.ReleaseWriter

internal object Adapters {
    fun metadataReader(backend: Backend, context: ExecutionContext, directory: File): RepositoryMetadataReader =
        when (context) {
            is ExecutionContext.Ci -> RepositoryMetadataReader { context.metadata }
            is ExecutionContext.Local -> RepositoryMetadataReader {
                context.fallbackFailure?.let(LocalFallback::report)
                LocalFallback.preservingFailure(context.fallbackFailure) {
                    localRepository(backend, context, directory).readMetadata()
                }
            }
        }

    fun tagReader(backend: Backend, context: ExecutionContext, directory: File, offline: Boolean): TagReader =
        when (context) {
            is ExecutionContext.Ci -> {
                if (backend == Backend.AUTO) {
                    DelegatingTagReader(
                        preferred = { prefix, oldPrefix, tagLookup ->
                            context.selectTags(prefix, oldPrefix, tagLookup, offline)
                        },
                        fallback = { localRepository(context.fallback.executablePath, directory) },
                    )
                } else {
                    localRepository(backend, context.fallback, directory)
                }
            }
            is ExecutionContext.Local -> TagReader { prefix, oldPrefix, tagLookup ->
                LocalFallback.preservingFailure(context.fallbackFailure) {
                    localRepository(backend, context, directory).resolveTags(prefix, oldPrefix, tagLookup)
                }
            }
        }

    fun releaseWriter(
        backend: Backend,
        context: ExecutionContext,
        directory: File,
        localOnly: Boolean,
    ): ReleaseWriter {
        if (backend == Backend.AUTO && !localOnly) {
            when (context) {
                is ExecutionContext.Ci -> return ReleaseWriter(context::createRelease)
                is ExecutionContext.Local -> if (context.fallbackFailure != null) {
                    throw GradleException(
                        "Cannot create CI release: ${context.fallbackFailure.message}",
                        context.fallbackFailure,
                    )
                }
            }
        }
        val localContext = when (context) {
            is ExecutionContext.Ci -> context.fallback
            is ExecutionContext.Local -> context
        }
        val repository = localRepository(backend, localContext, directory)
        return ReleaseWriter { request ->
            LocalFallback.preservingFailure(localContext.fallbackFailure) {
                repository.release(request)
            }
        }
    }

    private fun localRepository(backend: Backend, context: ExecutionContext.Local, directory: File): LocalRepository =
        when (backend) {
            Backend.AUTO, Backend.GIT -> localRepository(context.executablePath, directory)
            Backend.JGIT -> JGitEnvironment(directory)
        }

    private fun localRepository(path: String?, directory: File): LocalRepository =
        if (LocalGitEnvironment.isAvailable(path)) LocalGitEnvironment(directory, path)
        else JGitEnvironment(directory)
}
