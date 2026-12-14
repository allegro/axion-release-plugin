package pl.allegro.tech.build.execution.ci

import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import pl.allegro.tech.build.execution.ApiAccess
import pl.allegro.tech.build.execution.ProviderUnavailableException
import tools.jackson.core.JacksonException
import tools.jackson.databind.json.JsonMapper

internal class PaginatedTagClient(
    private val access: ApiAccess,
    private val spec: TagApiSpec,
) : AutoCloseable {
    private val endpoint = access.tagsEndpoint
    private val client = HttpClient.newBuilder()
        .connectTimeout(TIMEOUT)
        .build()

    override fun close() = client.close()

    fun tags(): List<RemoteTag> = try {
        readTags()
    } catch (failure: JacksonException) {
        throw ProviderUnavailableException("${spec.providerName} tag response could not be parsed", failure)
    } catch (failure: IOException) {
        throw ProviderUnavailableException("${spec.providerName} tag request could not be completed", failure)
    } catch (failure: InterruptedException) {
        Thread.currentThread().interrupt()
        throw ProviderUnavailableException("${spec.providerName} tag request could not be completed", failure)
    } catch (failure: IllegalArgumentException) {
        throw ProviderUnavailableException("${spec.providerName} tags pagination returned an invalid link", failure)
    }

    private fun readTags(): List<RemoteTag> {
        val visited = mutableSetOf<URI>()
        fun page(uri: URI): HttpResponse<String> {
            if (!visited.add(uri)) throw ProviderUnavailableException("${spec.providerName} tags API returned a pagination cycle")
            return fetchPage(uri)
        }
        val first = URI.create("$endpoint?${spec.pageSizeParam}=${spec.pageSize}&page=1")
        val pages = generateSequence(page(first)) { response -> nextPage(response)?.let(::page) }
        return pages.flatMap { response ->
            val tags = mapper.readTree(response.body())
            if (!tags.isArray) throw ProviderUnavailableException("${spec.providerName} tag response is not an array")
            tags.asSequence().map { tag ->
                val name = tag.path("name").asString()
                val commit = tag.path("commit").path(spec.commitField).asString()
                if (name.isNullOrBlank() || commit.isNullOrBlank()) {
                    throw ProviderUnavailableException(
                        "${spec.providerName} tag response is missing name or commit.${spec.commitField}",
                    )
                }
                RemoteTag(name, commit)
            }
        }.toList()
    }

    private fun fetchPage(uri: URI): HttpResponse<String> {
        if (uri.scheme != endpoint.scheme || uri.authority != endpoint.authority || uri.path != endpoint.path) {
            throw ProviderUnavailableException("${spec.providerName} tags pagination must stay on the repository tags endpoint")
        }
        val request = HttpRequest.newBuilder(uri)
            .timeout(TIMEOUT)
            .header("Accept", spec.acceptHeader)
            .header(access.credential.name, access.credential.value)
            .GET()
            .build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() !in 200..299) {
            throw ProviderUnavailableException("${spec.providerName} tag request failed with HTTP ${response.statusCode()}")
        }
        return response
    }

    private fun nextPage(response: HttpResponse<String>): URI? =
        response.headers().firstValue("Link").orElse("")
            .split(',')
            .firstOrNull { "rel=\"next\"" in it }
            ?.substringAfter('<', "")
            ?.substringBefore('>', "")
            ?.takeIf(String::isNotBlank)
            ?.let(response.request().uri()::resolve)

    private companion object {
        val TIMEOUT: Duration = Duration.ofSeconds(2)
        val mapper = JsonMapper()
    }
}
