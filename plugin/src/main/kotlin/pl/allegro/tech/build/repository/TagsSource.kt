package pl.allegro.tech.build.repository

import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.api.tasks.Optional
import pl.allegro.tech.build.execution.ExecutionContexts
import pl.allegro.tech.build.extension.Backend
import pl.allegro.tech.build.extension.TagLookup
import pl.allegro.tech.build.repository.TagsSource.Parameters

internal abstract class TagsSource : ValueSource<Tags, Parameters> {

    override fun obtain(): Tags {
        val executionContext = ExecutionContexts.resolve(parameters.environment.get())
        val tagReader = Adapters.tagReader(
            parameters.backend.get(),
            executionContext,
            parameters.directory.get().asFile,
            parameters.offline.get(),
        )
        return tagReader.resolveTags(
            parameters.prefix.get(),
            parameters.oldPrefix.orNull,
            parameters.tagLookup.get(),
        )
    }

    internal interface Parameters : ValueSourceParameters {
        val backend: Property<Backend>
        val environment: MapProperty<String, String>
        val directory: DirectoryProperty
        val prefix: Property<String>
        @get:Optional
        val oldPrefix: Property<String>
        val tagLookup: Property<TagLookup>
        val offline: Property<Boolean>
    }
}