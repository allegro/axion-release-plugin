package pl.allegro.tech.build.execution.ci

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import pl.allegro.tech.build.execution.ApiAccess
import pl.allegro.tech.build.execution.HeaderCredential
import pl.allegro.tech.build.execution.ProviderUnavailableException

class PaginatedTagClientTest {
    private val github = TagApiSpec("GitHub", "application/vnd.github+json", "per_page", 100, "sha")
    private val gitlab = TagApiSpec("GitLab", "application/json", "per_page", 100, "id")
    private val gitea = TagApiSpec("Gitea", "application/json", "limit", 50, "sha")
    private val specs = listOf(github, gitlab, gitea)

    @Test
    fun `malformed JSON becomes a provider failure with its parsing cause`() {
        specs.forEach { spec ->
            withServer({ respond(it, "{") }) { access ->
                PaginatedTagClient(access, spec).use { client ->
                    val failure = assertFailsWith<ProviderUnavailableException> { client.tags() }
                    assertEquals("${spec.providerName} tag response could not be parsed", failure.message)
                    assertNotNull(failure.cause)
                }
            }
        }
    }

    @Test
    fun `successful empty response remains distinct from a failed HTTP request`() {
        specs.forEach { spec ->
            withServer({ respond(it, "[]") }) { access ->
                PaginatedTagClient(access, spec).use { assertEquals(emptyList(), it.tags()) }
            }
            withServer({ respond(it, "", status = 403) }) { access ->
                PaginatedTagClient(access, spec).use { client ->
                    val failure = assertFailsWith<ProviderUnavailableException> { client.tags() }
                    assertEquals("${spec.providerName} tag request failed with HTTP 403", failure.message)
                }
            }
        }
    }

    @Test
    fun `transport failure becomes a provider failure with its IO cause`() {
        specs.forEach { spec ->
            withServer({ it.close() }) { access ->
                PaginatedTagClient(access, spec).use { client ->
                    val failure = assertFailsWith<ProviderUnavailableException> { client.tags() }
                    assertEquals("${spec.providerName} tag request could not be completed", failure.message)
                    assertIs<IOException>(failure.cause)
                }
            }
        }
    }

    @Test
    fun `follows next links with provider headers and query parameters`() {
        specs.forEach { spec ->
            val requests = mutableListOf<Triple<String, String?, String?>>()
            withServer({ exchange ->
                requests += Triple(
                    exchange.requestURI.toString(),
                    exchange.requestHeaders.getFirst("Accept"),
                    exchange.requestHeaders.getFirst("Authorization"),
                )
                if (exchange.requestURI.query.endsWith("page=1")) {
                    exchange.responseHeaders.add("Link", "<${exchange.requestURI.path}?page=2>; rel=\"next\"")
                    respond(exchange, """[{"name":"v1.0.0","commit":{"${spec.commitField}":"a"}}]""")
                } else {
                    respond(exchange, """[{"name":"v1.1.0","commit":{"${spec.commitField}":"b"}}]""")
                }
            }) { access ->
                PaginatedTagClient(access, spec).use { client ->
                    assertEquals(listOf(RemoteTag("v1.0.0", "a"), RemoteTag("v1.1.0", "b")), client.tags())
                }
            }
            assertEquals(
                listOf("/tags?${spec.pageSizeParam}=${spec.pageSize}&page=1", "/tags?page=2"),
                requests.map { it.first },
            )
            requests.forEach {
                assertEquals(spec.acceptHeader, it.second)
                assertEquals("Bearer fixture-token", it.third)
            }
        }
    }

    @Test
    fun `tag missing a name or commit field is rejected`() {
        specs.forEach { spec ->
            listOf(
                """[{"commit":{"${spec.commitField}":"a"}}]""",
                """[{"name":"v1.0.0","commit":{}}]""",
                """[{"name":"v1.0.0"}]""",
            ).forEach { body ->
                withServer({ respond(it, body) }) { access ->
                    PaginatedTagClient(access, spec).use { client ->
                        val failure = assertFailsWith<ProviderUnavailableException> { client.tags() }
                        assertEquals(
                            "${spec.providerName} tag response is missing name or commit.${spec.commitField}",
                            failure.message,
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `non-array response is rejected`() {
        specs.forEach { spec ->
            withServer({ respond(it, """{"name":"v1.0.0"}""") }) { access ->
                PaginatedTagClient(access, spec).use { client ->
                    val failure = assertFailsWith<ProviderUnavailableException> { client.tags() }
                    assertEquals("${spec.providerName} tag response is not an array", failure.message)
                }
            }
        }
    }

    @Test
    fun `pagination cycle is rejected`() {
        specs.forEach { spec ->
            withServer({ exchange ->
                exchange.responseHeaders.add("Link", "<${exchange.requestURI.path}?page=1>; rel=\"next\"")
                respond(exchange, "[]")
            }) { access ->
                PaginatedTagClient(access, spec).use { client ->
                    val failure = assertFailsWith<ProviderUnavailableException> { client.tags() }
                    assertEquals("${spec.providerName} tags API returned a pagination cycle", failure.message)
                }
            }
        }
    }

    @Test
    fun `pagination link leaving the tags endpoint is rejected`() {
        specs.forEach { spec ->
            withServer({ exchange ->
                exchange.responseHeaders.add("Link", "<http://127.0.0.1:1/other>; rel=\"next\"")
                respond(exchange, "[]")
            }) { access ->
                PaginatedTagClient(access, spec).use { client ->
                    val failure = assertFailsWith<ProviderUnavailableException> { client.tags() }
                    assertEquals(
                        "${spec.providerName} tags pagination must stay on the repository tags endpoint",
                        failure.message,
                    )
                }
            }
        }
    }

    @Test
    fun `malformed Link URI is a provider failure`() {
        specs.forEach { spec ->
            withServer({ exchange ->
                exchange.responseHeaders.add("Link", "<http://bad host/tags>; rel=\"next\"")
                respond(exchange, "[]")
            }) { access ->
                PaginatedTagClient(access, spec).use { client ->
                    val failure = assertFailsWith<ProviderUnavailableException> { client.tags() }
                    assertEquals("${spec.providerName} tags pagination returned an invalid link", failure.message)
                    assertIs<IllegalArgumentException>(failure.cause)
                }
            }
        }
    }

    private fun respond(exchange: HttpExchange, body: String, status: Int = 200) {
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun withServer(handler: (HttpExchange) -> Unit, action: (ApiAccess) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/tags", handler)
        server.start()
        try {
            action(
                ApiAccess(
                    URI.create("http://127.0.0.1:${server.address.port}/tags"),
                    HeaderCredential("Authorization", "Bearer fixture-token"),
                ),
            )
        } finally {
            server.stop(0)
        }
    }
}
