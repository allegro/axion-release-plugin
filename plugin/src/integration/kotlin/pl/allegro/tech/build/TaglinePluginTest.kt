package pl.allegro.tech.build

import java.io.File
import java.nio.file.Files
import java.util.Properties
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.eclipse.jgit.api.Git
import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import pl.allegro.tech.build.extension.Backend
import pl.allegro.tech.build.extension.TagLookup

class TaglinePluginTest {
    private val revision = "a".repeat(40)

    @Test
    fun `GitHub tag pushes and published releases version real publications without Git or API credentials`() {
        val project = example("single-module")
        File(project, "settings.gradle.kts").appendText(
            """

                tagline { versioning { branches {
                    all { tagLookup = pl.allegro.tech.build.extension.TagLookup.HIGHEST_REACHABLE }
                    named("*") { tagPrefix = "branch-v" }
                } } }
            """.trimIndent(),
        )
        try {
            val events = listOf("push", "release")
            for (event in events) {
                val payload = if (event == "release") {
                    """{"action":"published","release":{"tag_name":"v1.2.3"},"repository":{"default_branch":"main"}}"""
                } else "{}"
                val environment = github(project, event, "v1.2.3", payload) + ("GITHUB_REF_TYPE" to "tag")
                val result = runner(project, environment, "currentVersion", "versionDetails", "generatePomFileForLibraryPublication", "--offline").build()
                assertTrue(result.output.lineSequence().any { it.trim() == "1.2.3" }, result.output)
                val details = details(project)
                assertEquals("1.2.3", details.getProperty("currentVersion"))
                assertEquals("1.2.4", details.getProperty("nextVersion"))
                assertEquals("v1.2.3", details.getProperty("releaseTag"))
                assertEquals("false", details.getProperty("snapshot"))
                assertPublication(project, "1.2.3")
                assertFalse(File(project, ".git").exists())
                if (event == "release") {
                    File(project, "event.json").writeText(payload.replace("v1.2.3", "v1.2.4"))
                    val changed = runner(project, environment, "currentVersion", "versionDetails",
                        "generatePomFileForLibraryPublication", "--offline").build()
                    assertFalse(changed.output.contains("Reusing configuration cache"), changed.output)
                    assertEquals("1.2.4", details(project).getProperty("currentVersion"))
                    assertPublication(project, "1.2.4")
                }
            }
        } finally {
            project.deleteRecursively()
        }
    }

    @Test
    fun `paginated GitHub branch and manual builds share versions across projects publications and cached builds`() {
        val project = example("multi-module")
        val publishedTag = AtomicReference<String?>()
        val server = FakeProviderServer { request ->
            val secondPage = request.url.queryParameter("page") == "2"
            if (secondPage) {
                val added = publishedTag.get()?.let { ",{\"name\":\"$it\",\"commit\":{\"sha\":\"${"b".repeat(40)}\"}}" } ?: ""
                FakeProviderServer.json("""[{"name":"v1.2.3","commit":{"sha":"$revision"}},{"name":"v9.0.0","commit":{"sha":"older"}}$added]""")
            } else {
                FakeProviderServer.json(
                    """[{"name":"v1.9.0","commit":{"sha":"older"}},{"name":"unrelated","commit":{"sha":"$revision"}}]""",
                    "Link" to "</repos/example/library/tags?per_page=100&page=2>; rel=\"next\"",
                )
            }
        }
        try {
            val environment = github(project, "push", "feature/foo") + mapOf(
                "GITHUB_TOKEN" to "test-token",
                "GITHUB_API_URL" to server.url,
            )
            val tasks = arrayOf("currentVersion", "versionDetails", ":library:versionDetails", ":library:generatePomFileForLibraryPublication")
            runner(project, environment, *tasks).build()
            assertEquals(2, server.requests.size, "One paginated lookup should serve all projects")
            assertEquals("1.2.3", details(project).getProperty("currentVersion"), "An exact tag takes precedence over a higher unrelated tag")
            assertEquals("1.2.3", details(File(project, "library")).getProperty("projectVersion"))
            assertPublication(File(project, "library"), "1.2.3")

            val cached = runner(project, environment, *tasks).build()
            assertTrue(cached.output.contains("Reusing configuration cache"), cached.output)
            assertEquals(4, server.requests.size, "Cache validation rechecks external tags once per build")

            val branch = environment + ("GITHUB_SHA" to "b".repeat(40))
            runner(project, branch, *tasks).build()
            assertEquals("9.0.1-feature-foo-SNAPSHOT", details(project).getProperty("currentVersion"))
            assertEquals("9.0.0", details(project).getProperty("baseVersion"))
            assertEquals("", details(project).getProperty("releaseTag"))
            assertPublication(File(project, "library"), "9.0.1-feature-foo-SNAPSHOT")

            val manual = branch + mapOf("GITHUB_EVENT_NAME" to "workflow_dispatch", "GITHUB_REF_NAME" to "main")
            runner(project, manual, *tasks).build()
            assertEquals("9.0.1", details(project).getProperty("currentVersion"))
            assertEquals("false", details(project).getProperty("snapshot"))
            assertPublication(File(project, "library"), "9.0.1")
            assertEquals(8, server.requests.size)

            publishedTag.set("v9.0.1")
            val newlyTagged = runner(project, manual, *tasks).build()
            assertFalse(newlyTagged.output.contains("Reusing configuration cache"), newlyTagged.output)
            assertEquals("9.0.1", details(project).getProperty("currentVersion"))
            assertPublication(File(project, "library"), "9.0.1")
            assertEquals(12, server.requests.size, "Changed API input is read during cache validation and again during reconfiguration")
            assertFalse(File(project, ".git").exists())
            assertTrue(server.requests.all { it.headers["Authorization"] == "Bearer test-token" }, "Every API call must carry the token")
            assertTrue(server.requests.all { it.url.encodedPath == "/repos/example/library/tags" }, server.paths.toString())
        } finally {
            server.close()
            project.deleteRecursively()
        }
    }

    @Test
    fun `local annotated tags and new commits invalidate cached versions for both local backends`() {
        for (backend in listOf("GIT", "JGIT")) {
            val project = example("single-module")
            File(project, "settings.gradle.kts").appendText("\ntagline { backend = pl.allegro.tech.build.extension.Backend.$backend }\n")
            try {
                Git.init().setDirectory(project).setInitialBranch("main").call().use { git ->
                    commit(git)
                    runner(project, emptyMap(), "versionDetails", "-Ptagline.initialVersion=0.3.0").build()
                    assertEquals("0.3.0", details(project).getProperty("currentVersion"))
                    assertEquals("false", details(project).getProperty("snapshot"))
                    assertEquals("0.3.0", details(project).getProperty("nextVersion"))
                    git.tag().setName("v1.2.3").setAnnotated(true).setSigned(false).setMessage("Release 1.2.3")
                        .setTagger(org.eclipse.jgit.lib.PersonIdent("Test", "test@example.com")).call()
                    val first = runner(project, emptyMap(), "currentVersion", "versionDetails").build()
                    assertEquals("1.2.3", details(project).getProperty("currentVersion"), first.output)
                    val cached = runner(project, emptyMap(), "currentVersion", "versionDetails").build()
                    assertTrue(cached.output.contains("Reusing configuration cache"), cached.output)
                    commit(git)
                    val changed = runner(project, emptyMap(), "currentVersion", "versionDetails").build()
                    assertEquals("1.2.4", details(project).getProperty("currentVersion"), changed.output)
                    assertEquals("false", details(project).getProperty("snapshot"))
                    assertFalse(changed.output.contains("Reusing configuration cache"), changed.output)
                    git.checkout().setName(git.repository.resolve("HEAD").name).call()
                    File(project, "settings.gradle.kts").appendText(
                        "\ntagline { versioning { branches { named(\"*\") { tagPrefix = \"branch-v\" } } } }\n",
                    )
                    val detached = runner(project, emptyMap(), "versionDetails").build()
                    assertEquals("1.2.4-SNAPSHOT", details(project).getProperty("currentVersion"), detached.output)
                }
            } finally {
                project.deleteRecursively()
            }
        }
    }

    @Test
    fun `CI resolution falls back to Git CLI and then JGit when provider access is unavailable`() {
        val project = example("single-module")
        val settings = File(project, "settings.gradle.kts")
        val original = settings.readText()
        val emptyPath = File(project, "empty-path").apply { mkdirs() }
        val server = FakeProviderServer { FakeProviderServer.status(503) }
        try {
            val head = Git.init().setDirectory(project).setInitialBranch("main").call().use { git ->
                commit(git)
                git.tag().setName("v99.0.0").setAnnotated(false).setSigned(false).call()
                git.repository.resolve("HEAD").name
            }
            val environment = github(project, "push", "main") + ("GITHUB_SHA" to head)
            for (path in listOf(System.getenv("PATH"), emptyPath.absolutePath)) {
                val pathEnvironment = mapOf("PATH" to path)
                fun assertVersion(values: Map<String, String>, vararg options: String): BuildResult {
                    val result = runner(project, values + pathEnvironment, "currentVersion", "versionDetails", *options).build()
                    assertEquals("99.0.0", details(project).getProperty("currentVersion"), result.output)
                    return result
                }
                settings.writeText(original)
                assertVersion(mapOf("CI" to "true", "JENKINS_URL" to "https://jenkins.example"))
                assertVersion(environment)
                val unsupported = environment + ("GITHUB_EVENT_NAME" to "pull_request")
                val fallback = assertVersion(unsupported, "--info")
                assertTrue(fallback.output.contains("Tagline is using local Git: GitHub event 'pull_request' is not supported"), fallback.output)
                val cachedFallback = assertVersion(unsupported, "--info")
                assertTrue(cachedFallback.output.contains("Reusing configuration cache"), cachedFallback.output)

                for (strategy in listOf(TagLookup.NEAREST_REACHABLE, TagLookup.HIGHEST_REACHABLE)) {
                    settings.writeText(original +
                        "\ntagline { versioning { branches { all { tagLookup = pl.allegro.tech.build.extension.TagLookup.$strategy } } } }\n")
                    assertVersion(environment)
                }
                settings.writeText(original)
                val apiEnvironment = environment + mapOf(
                    "GITHUB_TOKEN" to "test-token", "GITHUB_API_URL" to server.url,
                )
                assertVersion(apiEnvironment)
                val beforeOffline = server.requests.size
                assertVersion(apiEnvironment, "--offline")
                assertEquals(beforeOffline, server.requests.size, "Offline fallback must not query the provider API")
            }
            assertEquals(2, server.requests.size, "Each local fallback backend should handle one failed provider lookup")
        } finally {
            server.close()
            project.deleteRecursively()
        }
    }

    @Test
    fun `explicit local backends retain CI branch identity on detached checkouts`() {
        val project = example("single-module")
        val settings = File(project, "settings.gradle.kts")
        val original = settings.readText()
        val server = FakeProviderServer { FakeProviderServer.status(503) }
        try {
            val head = Git.init().setDirectory(project).setInitialBranch("main").call().use { git ->
                commit(git)
                git.tag().setName("v1.2.3").setAnnotated(false).setSigned(false).call()
                commit(git)
                val revision = git.repository.resolve("HEAD").name
                git.checkout().setName(revision).call()
                revision
            }
            val apiUrl = server.url
            val environments = listOf(
                github(project, "push", "feature-ci") + mapOf(
                    "GITHUB_SHA" to head, "GITHUB_TOKEN" to "test-token", "GITHUB_API_URL" to apiUrl,
                ),
                mapOf(
                    "GITLAB_CI" to "true", "CI_PIPELINE_SOURCE" to "push", "CI_COMMIT_REF_NAME" to "feature-ci",
                    "CI_COMMIT_SHA" to head, "CI_DEFAULT_BRANCH" to "main", "CI_PROJECT_ID" to "42",
                    "CI_JOB_TOKEN" to "test-token", "CI_API_V4_URL" to apiUrl,
                ),
            )
            for (backend in listOf("GIT", "JGIT")) {
                settings.writeText(original + "\ntagline { backend = pl.allegro.tech.build.extension.Backend.$backend }\n")
                for (environment in environments) {
                    val result = runner(project, environment, "currentVersion", "versionDetails", "generatePomFileForLibraryPublication").build()
                    val version = details(project)
                    assertEquals("1.2.4-feature-ci-SNAPSHOT", version.getProperty("currentVersion"), result.output)
                    assertEquals("feature-ci", version.getProperty("branch"))
                    assertEquals(head, version.getProperty("revision"))
                    assertPublication(project, "1.2.4-feature-ci-SNAPSHOT")
                    val cached = runner(project, environment, "currentVersion", "versionDetails", "generatePomFileForLibraryPublication").build()
                    assertTrue(cached.output.contains("Reusing configuration cache"), cached.output)
                }
            }
            assertTrue(server.requests.isEmpty(), "Explicit local backends must not query CI APIs: ${server.paths}")
        } finally {
            server.close()
            project.deleteRecursively()
        }
    }

    @Test
    fun `local lookup strategies distinguish nearest reachable highest reachable and global tags`() {
        for (backend in listOf("GIT", "JGIT")) {
            val project = example("single-module")
            val settings = File(project, "settings.gradle.kts")
            val original = settings.readText()
            try {
                Git.init().setDirectory(project).setInitialBranch("main").call().use { git ->
                    commit(git)
                    git.tag().setName("v2.0.0").setAnnotated(true).setSigned(false).setMessage("Older high version")
                        .setTagger(org.eclipse.jgit.lib.PersonIdent("Test", "test@example.com")).call()
                    commit(git)
                    git.tag().setName("v1.0.0").setAnnotated(false).setSigned(false).call()
                    commit(git)
                    git.checkout().setCreateBranch(true).setName("other").call()
                    commit(git)
                    git.tag().setName("v99.0.0").setAnnotated(false).setSigned(false).call()
                    git.checkout().setName("main").call()

                    fun select(strategy: TagLookup) {
                        settings.writeText(original + """

                            tagline {
                                backend = pl.allegro.tech.build.extension.Backend.$backend
                                versioning { branches { all {
                                    tagLookup = pl.allegro.tech.build.extension.TagLookup.$strategy
                                } } }
                            }
                        """.trimIndent())
                    }

                    val expected = mapOf(
                        TagLookup.NEAREST_REACHABLE to "1.0.1",
                        TagLookup.HIGHEST_REACHABLE to "2.0.1",
                        TagLookup.HIGHEST_GLOBAL to "99.0.1",
                    )
                    for ((strategy, version) in expected) {
                        select(strategy)
                        val result = runner(project, emptyMap(), "currentVersion", "versionDetails").build()
                        assertEquals(version, details(project).getProperty("currentVersion"), "$backend $strategy: ${result.output}")
                    }

                    git.tag().setName("v0.5.0").setAnnotated(false).setSigned(false).call()
                    for (strategy in TagLookup.entries) {
                        select(strategy)
                        runner(project, emptyMap(), "currentVersion", "versionDetails").build()
                        assertEquals("0.5.0", details(project).getProperty("currentVersion"), "$backend $strategy must prefer an exact tag")
                    }
                }
            } finally {
                project.deleteRecursively()
            }
        }
    }

    @Test
    fun `clones from a git remote resolve tags for both local backends and make no provider calls`() {
        GitServer().use { remote ->
            val url = remote.repository("library") { git ->
                GitServer.commit(git)
                git.tag().setName("v1.2.3").setAnnotated(false).setSigned(false).call()
                GitServer.commit(git)
            }
            FakeProviderServer { FakeProviderServer.status(500) }.use { api ->
                for (backend in listOf("GIT", "JGIT")) {
                    val example = example("single-module")
                    val project = File(example.parentFile, "${example.name}-clone")
                    try {
                        remote.clone(url, project).close()
                        example.copyRecursively(project)
                        File(project, "settings.gradle.kts").appendText("\ntagline { backend = pl.allegro.tech.build.extension.Backend.$backend }\n")
                        val result = runner(project, mapOf("GITHUB_API_URL" to api.url), "currentVersion", "versionDetails").build()
                        assertEquals("1.2.4", details(project).getProperty("currentVersion"), "$backend: ${result.output}")
                    } finally {
                        project.deleteRecursively()
                        example.deleteRecursively()
                    }
                }
                assertTrue(api.requests.isEmpty(), api.paths.toString())
            }
        }
    }

    @Test
    fun `origin HEAD of a CLI clone sets the default branch and a shallow clone silently loses unreachable tags`() {
        GitServer().use { remote ->
            val url = remote.repository("library", defaultBranch = "trunk") { git ->
                GitServer.commit(git)
                git.tag().setName("v1.2.3").setAnnotated(false).setSigned(false).call()
                GitServer.commit(git)
                GitServer.commit(git)
            }
            for (backend in listOf("GIT", "JGIT")) {
                for (shallow in listOf(false, true)) {
                    val example = example("single-module")
                    val project = File(example.parentFile, "${example.name}-clone")
                    try {
                        remote.cloneWithCli(url, project, depth = if (shallow) 1 else null)
                        example.copyRecursively(project)
                        File(project, "settings.gradle.kts").appendText("\ntagline { backend = pl.allegro.tech.build.extension.Backend.$backend }\n")
                        runner(project, emptyMap(), "versionDetails").build()
                        val details = details(project)
                        // Shallow single-branch clones (e.g. fetch-depth: 1) do not contain the tag; there is no warning, only the initial version.
                        assertEquals(if (shallow) "0.1.0" else "1.2.4", details.getProperty("currentVersion"), "$backend shallow=$shallow")
                        assertEquals("false", details.getProperty("snapshot"), "trunk is the default branch via origin/HEAD: $backend shallow=$shallow")
                    } finally {
                        project.deleteRecursively()
                        example.deleteRecursively()
                    }
                }
            }
        }
    }

    @Test
    fun `Gitea Actions is not mistaken for GitHub and reads paginated tags from the Gitea API with token authorization`() {
        val project = example("single-module")
        val server = FakeProviderServer { request ->
            if (request.url.queryParameter("page") == "2") {
                FakeProviderServer.json("""[{"name":"v2.0.0","commit":{"sha":"older"}}]""")
            } else {
                FakeProviderServer.json(
                    """[{"name":"v1.0.0","commit":{"sha":"older"}}]""",
                    "Link" to "</api/v1/repos/example/library/tags?limit=50&page=2>; rel=\"next\"",
                )
            }
        }
        try {
            val environment = github(project, "push", "feature/foo") + mapOf(
                "GITEA_ACTIONS" to "true", "GITEA_TOKEN" to "gitea-token", "GITHUB_API_URL" to "${server.url}/api/v1",
            )
            val result = runner(project, environment, "currentVersion", "versionDetails").build()
            assertEquals("2.0.1-feature-foo-SNAPSHOT", details(project).getProperty("currentVersion"), result.output)
            assertEquals(listOf("/api/v1/repos/example/library/tags"), server.requests.map { it.url.encodedPath }.distinct())
            assertEquals(listOf("limit=50&page=1", "limit=50&page=2"), server.requests.map { it.url.query })
            assertTrue(server.requests.all { it.headers["Authorization"] == "token gitea-token" }, "Gitea expects token authorization")
            assertFalse(File(project, ".git").exists())
        } finally {
            server.close()
            project.deleteRecursively()
        }
    }

    @Test
    fun `GitLab branch pipelines read paginated project tags with the job token and tag pipelines make no API calls`() {
        val project = example("single-module")
        val server = FakeProviderServer { request ->
            if (request.url.queryParameter("page") == "2") {
                FakeProviderServer.json("""[{"name":"v2.0.0","commit":{"id":"older"}},{"name":"unrelated","commit":{"id":"$revision"}}]""")
            } else {
                FakeProviderServer.json(
                    """[{"name":"v1.0.0","commit":{"id":"older"}}]""",
                    "Link" to "<${request.url.newBuilder().setQueryParameter("page", "2")}>; rel=\"next\"",
                )
            }
        }
        try {
            val branch = mapOf(
                "GITLAB_CI" to "true", "CI_PIPELINE_SOURCE" to "push", "CI_COMMIT_REF_NAME" to "feature/foo",
                "CI_COMMIT_SHA" to revision, "CI_DEFAULT_BRANCH" to "main", "CI_PROJECT_ID" to "42",
                "CI_JOB_TOKEN" to "job-token", "CI_API_V4_URL" to "${server.url}/api/v4",
            )
            val result = runner(project, branch, "currentVersion", "versionDetails").build()
            assertEquals("2.0.1-feature-foo-SNAPSHOT", details(project).getProperty("currentVersion"), result.output)
            assertEquals(listOf("/api/v4/projects/42/repository/tags"), server.requests.map { it.url.encodedPath }.distinct())
            assertEquals(listOf("1", "2"), server.requests.map { it.url.queryParameter("page") })
            assertTrue(server.requests.all { it.url.queryParameter("per_page") == "100" })
            assertTrue(server.requests.all { it.headers["JOB-TOKEN"] == "job-token" }, "The job token must be sent as JOB-TOKEN")

            val before = server.requests.size
            val tag = branch + mapOf("CI_COMMIT_TAG" to "v3.1.0", "CI_COMMIT_REF_NAME" to "v3.1.0")
            runner(project, tag, "currentVersion", "versionDetails").build()
            assertEquals("3.1.0", details(project).getProperty("currentVersion"))
            assertEquals(before, server.requests.size, "A tag pipeline already carries its version")

            Git.init().setDirectory(project).setInitialBranch("main").call().use { commit(it) }
            val merge = branch + ("CI_PIPELINE_SOURCE" to "merge_request_event")
            val fallback = runner(project, merge, "versionDetails", "--info", "-Ptagline.initialVersion=0.3.0").build()
            assertEquals(before, server.requests.size, "Unsupported pipeline sources must not query the API")
            assertEquals("0.3.0-feature-foo-SNAPSHOT", details(project).getProperty("currentVersion"), fallback.output)
            assertTrue(fallback.output.contains("GitLab pipeline source 'merge_request_event' is not supported yet"), fallback.output)
        } finally {
            server.close()
            project.deleteRecursively()
        }
    }

    private fun example(name: String): File {
        val source = File("../examples/$name")
        val destination = Files.createTempDirectory("tagline-$name-").toFile()
        source.walkTopDown().onEnter { it.name !in listOf(".gradle", "build", "gradle") }
            .filter { it.isFile && (it.extension == "kts" || it.name == "gradle.properties") }
            .forEach { file ->
                val target = File(destination, file.relativeTo(source).path)
                target.parentFile.mkdirs()
                target.writeText(file.readText().replace("includeBuild(\"../..\")", ""))
            }
        return destination
    }

    private fun github(
        project: File,
        event: String,
        ref: String,
        payload: String = """{"repository":{"default_branch":"main"}}""",
    ): Map<String, String> {
        val file = File(project, "event.json")
        file.writeText(payload)
        return mapOf(
            "GITHUB_ACTIONS" to "true", "GITHUB_EVENT_NAME" to event, "GITHUB_REF_TYPE" to "branch",
            "GITHUB_REF_NAME" to ref, "GITHUB_SHA" to revision, "GITHUB_EVENT_PATH" to file.absolutePath,
            "GITHUB_REPOSITORY" to "example/library",
        )
    }

    private fun runner(project: File, environment: Map<String, String>, vararg tasks: String): GradleRunner {
        val inherited = System.getenv().filterKeys { name ->
            name !in listOf("CI", "GH_TOKEN", "GLAB_TOKEN", "GITLAB_TOKEN") &&
                listOf("GITHUB_", "GITLAB_", "GITEA_", "CI_", "JENKINS_").none(name::startsWith)
        }
        return GradleRunner.create().withPluginClasspath().withProjectDir(project)
            .withEnvironment(inherited + environment)
            .withArguments(*tasks, "--configuration-cache", "--configuration-cache-problems=fail", "--no-watch-fs", "--stacktrace",
                "-Dorg.gradle.java.installations.auto-download=false")
    }

    private fun details(project: File): Properties = Properties().apply {
        File(project, "build/version.properties").inputStream().use(::load)
    }

    private fun assertPublication(project: File, version: String) {
        val pom = File(project, "build/publications/library/pom-default.xml").readText()
        assertTrue(pom.contains("<version>$version</version>"), pom)
    }

    private fun commit(git: Git) {
        git.commit().setAllowEmpty(true).setSign(false).setMessage("Fixture commit")
            .setAuthor("Test", "test@example.com").setCommitter("Test", "test@example.com").call()
    }
}
