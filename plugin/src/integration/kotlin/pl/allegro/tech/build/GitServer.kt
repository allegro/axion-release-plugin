package pl.allegro.tech.build

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.storage.file.FileRepositoryBuilder
import org.eclipse.jgit.transport.Daemon
import org.eclipse.jgit.transport.PacketLineOut
import org.eclipse.jgit.transport.ReceivePack
import org.eclipse.jgit.transport.RefAdvertiser
import org.eclipse.jgit.transport.RefSpec
import org.eclipse.jgit.transport.UploadPack
import org.eclipse.jgit.transport.resolver.FileResolver

/** In-process Git remote served over the real git:// and authenticated Smart https:// protocols. */
class GitServer : AutoCloseable {
    private val root: File = Files.createTempDirectory("tagline-git-server-").toFile()
    private val daemon = Daemon(InetSocketAddress("127.0.0.1", 0)).apply {
        setRepositoryResolver(FileResolver<org.eclipse.jgit.transport.DaemonClient>(root, true).apply { isExportAll = true })
        start()
    }
    private val port: Int get() = daemon.address.port
    private val credentials = ConcurrentHashMap<String, Pair<String, String>>()
    private var httpsServer: HttpsServer? = null
    private var httpsExecutor: ExecutorService? = null

    val authenticatedUsers: MutableList<String> = CopyOnWriteArrayList()

    /** Creates a bare repository and fills it through [seed], which works on a regular clone and is then pushed. */
    fun repository(name: String, defaultBranch: String = "main", seed: (Git) -> Unit): String {
        seedBareRepository(name, defaultBranch, seed)
        return "git://127.0.0.1:$port/$name.git"
    }

    /** Creates a bare repository served over Smart HTTPS, protected with HTTP Basic authentication. */
    fun httpsRepository(
        name: String,
        username: String,
        password: String,
        defaultBranch: String = "main",
        seed: ((Git) -> Unit)? = null,
    ): String {
        seedBareRepository(name, defaultBranch, seed)
        credentials[name] = username to password
        val server = ensureHttpsServer()
        return "https://127.0.0.1:${server.address.port}/$name.git"
    }

    fun bareRepository(name: String): File = File(root, "$name.git")

    private fun seedBareRepository(name: String, defaultBranch: String, seed: ((Git) -> Unit)?) {
        Git.init().setBare(true).setInitialBranch(defaultBranch).setDirectory(File(root, "$name.git")).call().close()
        if (seed == null) return
        val work = Files.createTempDirectory("tagline-git-seed-").toFile()
        try {
            Git.init().setDirectory(work).setInitialBranch(defaultBranch).call().use { git ->
                seed(git)
                if (git.repository.resolve("HEAD") != null) {
                    git.push().setRemote(File(root, "$name.git").toURI().toString())
                        .setRefSpecs(RefSpec("refs/heads/*:refs/heads/*"), RefSpec("refs/tags/*:refs/tags/*")).call()
                }
            }
        } finally {
            work.deleteRecursively()
        }
    }

    private fun ensureHttpsServer(): HttpsServer {
        httpsServer?.let { return it }
        val executor = Executors.newCachedThreadPool()
        val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            httpsConfigurator = HttpsConfigurator(sslContext)
            setExecutor(executor)
            createContext("/", ::handleSmartHttp)
            start()
        }
        httpsExecutor = executor
        httpsServer = server
        return server
    }

    private fun handleSmartHttp(exchange: HttpExchange) {
        try {
            val reqBytes = readRequestBody(exchange)
            val path = exchange.requestURI.path ?: ""
            val gitSegmentIndex = path.indexOf(".git/")
            if (gitSegmentIndex <= 1) {
                respond(exchange, 404, "text/plain; charset=utf-8", "Repository not found\n".toByteArray())
                return
            }
            val repoName = path.substring(1, gitSegmentIndex)
            val subPath = path.substring(gitSegmentIndex + 4)
            val bareDir = File(root, "$repoName.git")
            if (!bareDir.isDirectory) {
                respond(exchange, 404, "text/plain; charset=utf-8", "Repository not found\n".toByteArray())
                return
            }

            val expectedAuth = credentials[repoName]
            if (expectedAuth != null) {
                val authHeader = exchange.requestHeaders.getFirst("Authorization")
                if (authHeader == null || !authHeader.startsWith("Basic ")) {
                    exchange.responseHeaders.add("WWW-Authenticate", "Basic realm=\"Tagline Git\"")
                    respond(exchange, 401, "text/plain; charset=utf-8", "Authentication required\n".toByteArray())
                    return
                }
                val decoded = String(
                    Base64.getDecoder().decode(authHeader.removePrefix("Basic ").trim()),
                    StandardCharsets.UTF_8,
                )
                val sep = decoded.indexOf(':')
                val user = if (sep >= 0) decoded.substring(0, sep) else decoded
                val pass = if (sep >= 0) decoded.substring(sep + 1) else ""
                if (user != expectedAuth.first || pass != expectedAuth.second) {
                    val detail = "Authentication failed for user '$user' with password '$pass' ($authHeader)\n"
                    val service = queryParam(exchange.requestURI, "service")
                    if (user.startsWith("err-") && exchange.requestMethod == "GET" && subPath == "/info/refs" && service != null) {
                        val out = ByteArrayOutputStream()
                        val packetOut = PacketLineOut(out)
                        packetOut.writeString("# service=$service\n")
                        packetOut.end()
                        packetOut.writeString("ERR $detail")
                        respond(exchange, 200, "application/x-$service-advertisement", out.toByteArray())
                    } else {
                        respond(exchange, 403, "text/plain; charset=utf-8", detail.toByteArray(StandardCharsets.UTF_8))
                    }
                    return
                }
                authenticatedUsers.add(user)
            }

            FileRepositoryBuilder().setGitDir(bareDir).build().use { repo ->
                when {
                    exchange.requestMethod == "GET" && subPath == "/info/refs" -> {
                        val service = queryParam(exchange.requestURI, "service")
                        if (service != "git-upload-pack" && service != "git-receive-pack") {
                            respond(exchange, 403, "text/plain; charset=utf-8", "Unsupported service\n".toByteArray())
                            return
                        }
                        val out = ByteArrayOutputStream()
                        val packetOut = PacketLineOut(out)
                        packetOut.writeString("# service=$service\n")
                        packetOut.end()
                        if (service == "git-upload-pack") {
                            UploadPack(repo).apply { isBiDirectionalPipe = false }
                                .sendAdvertisedRefs(RefAdvertiser.PacketLineOutRefAdvertiser(packetOut))
                        } else {
                            ReceivePack(repo).apply { isBiDirectionalPipe = false }
                                .sendAdvertisedRefs(RefAdvertiser.PacketLineOutRefAdvertiser(packetOut))
                        }
                        respond(exchange, 200, "application/x-$service-advertisement", out.toByteArray())
                    }
                    exchange.requestMethod == "POST" && subPath == "/git-upload-pack" -> {
                        val out = ByteArrayOutputStream()
                        UploadPack(repo).apply { isBiDirectionalPipe = false }
                            .upload(ByteArrayInputStream(reqBytes), out, null)
                        respond(exchange, 200, "application/x-git-upload-pack-result", out.toByteArray())
                    }
                    exchange.requestMethod == "POST" && subPath == "/git-receive-pack" -> {
                        val out = ByteArrayOutputStream()
                        ReceivePack(repo).apply { isBiDirectionalPipe = false }
                            .receive(ByteArrayInputStream(reqBytes), out, null)
                        respond(exchange, 200, "application/x-git-receive-pack-result", out.toByteArray())
                    }
                    else -> respond(exchange, 404, "text/plain; charset=utf-8", "Not found\n".toByteArray())
                }
            }
        } catch (e: Exception) {
            val body = ("Internal Git HTTPS server error: ${e.message}\n").toByteArray(StandardCharsets.UTF_8)
            runCatching { respond(exchange, 500, "text/plain; charset=utf-8", body) }
        }
    }

    private fun readRequestBody(exchange: HttpExchange): ByteArray {
        val encoding = exchange.requestHeaders.getFirst("Content-Encoding")
        val raw = exchange.requestBody.use { it.readBytes() }
        if (raw.isEmpty() || !encoding.equals("gzip", ignoreCase = true)) {
            return raw
        }
        return GZIPInputStream(ByteArrayInputStream(raw)).use { it.readBytes() }
    }

    private fun queryParam(uri: URI, key: String): String? =
        uri.rawQuery?.split('&')
            ?.firstOrNull { it.startsWith("$key=") }
            ?.substringAfter('=')

    private fun respond(exchange: HttpExchange, status: Int, contentType: String, body: ByteArray) {
        exchange.responseHeaders.set("Content-Type", contentType)
        exchange.responseHeaders.set("Cache-Control", "no-cache")
        exchange.sendResponseHeaders(status, if (body.isEmpty()) -1L else body.size.toLong())
        if (body.isNotEmpty()) {
            exchange.responseBody.use { it.write(body) }
        } else {
            exchange.responseBody.close()
        }
    }

    fun clone(url: String, into: File, depth: Int? = null): Git =
        Git.cloneRepository().setURI(url).setDirectory(into).apply { depth?.let(::setDepth) }.call()

    /** Clones like CI checkout actions do: with the Git CLI, which also records `refs/remotes/origin/HEAD`. */
    fun cloneWithCli(url: String, into: File, depth: Int? = null) {
        val command = listOf("git", "clone", "--quiet") + (depth?.let { listOf("--depth", "$it") } ?: emptyList()) +
            listOf(url, into.absolutePath)
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git clone failed: $output" }
    }

    override fun close() {
        httpsServer?.stop(0)
        httpsExecutor?.shutdownNow()
        daemon.stop()
        root.deleteRecursively()
    }

    companion object {
        private val sslContext: SSLContext by lazy {
            val password = "changeit".toCharArray()
            val keystoreFile = Files.createTempFile("tagline-https-ks-", ".p12").toFile()
            keystoreFile.delete()
            try {
                val binDir = File(System.getProperty("java.home"), "bin")
                val keytool = File(binDir, "keytool.exe").takeIf(File::exists) ?: File(binDir, "keytool")
                val proc = ProcessBuilder(
                    keytool.absolutePath,
                    "-genkeypair",
                    "-alias", "localhost",
                    "-keyalg", "EC",
                    "-groupname", "secp256r1",
                    "-sigalg", "SHA256withECDSA",
                    "-validity", "365",
                    "-dname", "CN=127.0.0.1",
                    "-ext", "SAN=ip:127.0.0.1,dns:localhost",
                    "-keystore", keystoreFile.absolutePath,
                    "-storetype", "PKCS12",
                    "-storepass", String(password),
                ).redirectErrorStream(true).start()
                val out = proc.inputStream.bufferedReader().readText()
                check(proc.waitFor() == 0) { "keytool failed: $out" }

                val keyStore = KeyStore.getInstance("PKCS12").apply {
                    keystoreFile.inputStream().use { load(it, password) }
                }
                val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                    init(keyStore, password)
                }
                SSLContext.getInstance("TLS").apply {
                    init(kmf.keyManagers, null, null)
                }
            } finally {
                keystoreFile.delete()
            }
        }

        fun commit(git: Git) {
            git.commit().setAllowEmpty(true).setSign(false).setMessage("Fixture commit")
                .setAuthor(PersonIdent("Test", "test@example.com")).setCommitter(PersonIdent("Test", "test@example.com")).call()
        }
    }
}
