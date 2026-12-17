package pl.allegro.tech.build

import java.util.concurrent.CopyOnWriteArrayList
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest

/** Fake CI provider API (GitHub, GitLab, ...) that records every request the plugin makes. */
class FakeProviderServer(handler: (RecordedRequest) -> MockResponse) : AutoCloseable {
    private val recorded = CopyOnWriteArrayList<RecordedRequest>()
    private val server = MockWebServer()

    val requests: List<RecordedRequest> get() = recorded
    val url: String get() = server.url("/").toString().trimEnd('/')
    val paths: List<String> get() = recorded.map { it.target }

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                recorded.add(request)
                return handler(request)
            }
        }
        server.start()
    }

    override fun close() = server.close()

    companion object {
        fun status(code: Int, body: String = ""): MockResponse =
            MockResponse.Builder().code(code).body(body).build()

        fun json(body: String, vararg headers: Pair<String, String>): MockResponse =
            json(200, body, *headers)

        fun json(code: Int, body: String, vararg headers: Pair<String, String>): MockResponse =
            MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").apply {
                headers.forEach { (name, value) -> addHeader(name, value) }
            }.body(body).build()
    }
}
