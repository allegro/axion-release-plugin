package pl.allegro.tech.build

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Base64
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.transport.RefSpec
import org.eclipse.jgit.transport.URIish
import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import pl.allegro.tech.build.extension.Backend
import pl.allegro.tech.build.extension.TagLookup
import tools.jackson.databind.json.JsonMapper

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

    @Test
    fun `release task registers only on root project supports task wiring and enforces preflight with configuration cache`() {
        val project = example("multi-module")
        File(project, "settings.gradle.kts").appendText(
            """

                tagline {
                    releasing {
                        annotation {
                            message { pos, ver, prev -> "Release ${'$'}ver from ${'$'}{prev ?: "none"} at ${'$'}{pos.shortRevision} onTag=${'$'}{pos.onTag}" }
                        }
                    }
                }
            """.trimIndent(),
        )
        File(project, "build.gradle.kts").appendText(
            """

                val releaseTask = tasks.named<pl.allegro.tech.build.ReleaseTask>("release") {
                    dependsOn("versionDetails")
                }
                tasks.register<WriteProperties>("releaseSnapshotDetails") {
                    destinationFile = layout.buildDirectory.file("release.properties")
                    property("group", releaseTask.map { it.group ?: "" })
                    property("tagName", releaseTask.flatMap { it.tagName })
                    property("targetVersion", releaseTask.flatMap { it.targetVersion })
                    property("prerelease", releaseTask.flatMap { it.prerelease })
                    property("annotationMessage", releaseTask.flatMap { it.annotationMessage })
                }
            """.trimIndent(),
        )
        val server = FakeProviderServer {
            FakeProviderServer.json("""[{"name":"v1.2.3","commit":{"sha":"$revision"}}]""")
        }
        try {
            val apiEnv = mapOf("GITHUB_TOKEN" to "test-token", "GITHUB_API_URL" to server.url)

            // 1. Subprojects do not expose :library:release
            val missingSubprojectTask = runner(
                project,
                github(project, "push", "main") + apiEnv,
                ":library:release",
            ).buildAndFail()
            assertTrue(missingSubprojectTask.output.contains("task 'release' not found in project ':library'"), missingSubprojectTask.output)

            // 2. Feature branch fails preflight and caches cleanly across reruns; dependsOn("versionDetails") ran first
            val featureEnv = github(project, "push", "feature/foo") + apiEnv + ("GITHUB_SHA" to "b".repeat(40))
            val denied = runner(project, featureEnv, "release").buildAndFail()
            assertTrue(denied.output.contains("Release is disabled for branch 'feature/foo'"), denied.output)
            assertEquals("1.2.4-feature-foo-SNAPSHOT", details(project).getProperty("currentVersion"))
            val cachedDenied = runner(project, featureEnv, "release").buildAndFail()
            assertTrue(cachedDenied.output.contains("Reusing configuration cache"), cachedDenied.output)
            assertTrue(cachedDenied.output.contains("Release is disabled for branch 'feature/foo'"), cachedDenied.output)

            // 3. Tag CI event fails preflight on detached/tag identity
            val tagEventEnv = github(project, "push", "v1.2.3") + ("GITHUB_REF_TYPE" to "tag")
            val tagDenied = runner(project, tagEventEnv, "release", "--offline").buildAndFail()
            assertTrue(tagDenied.output.contains("Release is disabled for detached HEAD or tag/release event"), tagDenied.output)

            // 4. Already-tagged commit on main fails preflight (both without forceVersion and with identical forceVersion)
            val taggedMainEnv = github(project, "push", "main") + apiEnv
            val existingTagDenied = runner(project, taggedMainEnv, "release").buildAndFail()
            assertTrue(existingTagDenied.output.contains("already has release tag 'v1.2.3'"), existingTagDenied.output)
            val sameForceDenied = runner(project, taggedMainEnv, "release", "-Ptagline.forceVersion=1.2.3").buildAndFail()
            assertTrue(sameForceDenied.output.contains("already has release tag 'v1.2.3'"), sameForceDenied.output)

            // 5. Untagged commit on main rejects --offline unless localOnly or dryRun is set, and snapshots immutable release metadata
            val untaggedMainEnv = taggedMainEnv + ("GITHUB_SHA" to "b".repeat(40))
            runner(project, untaggedMainEnv, "releaseSnapshotDetails").build()
            val releaseProps = Properties().apply { File(project, "build/release.properties").inputStream().use(::load) }
            assertEquals("versioning", releaseProps.getProperty("group"))
            assertEquals("v1.2.4", releaseProps.getProperty("tagName"))
            assertEquals("1.2.4", releaseProps.getProperty("targetVersion"))
            assertEquals("false", releaseProps.getProperty("prerelease"))
            assertEquals("Release 1.2.4 from 1.2.3 at bbbbbbb onTag=false", releaseProps.getProperty("annotationMessage"))

            Git.init().setDirectory(project).setInitialBranch("main").call().use { git ->
                commit(git)
                val head = git.repository.resolve("HEAD").name
                val offlineDenied = runner(project, emptyMap(), "release", "--offline").buildAndFail()
                assertTrue(offlineDenied.output.contains("Cannot run :release with --offline"), offlineDenied.output)

                // Detached local HEAD fails branch preflight
                git.checkout().setName(head).call()
                val localDetachedDenied = runner(project, emptyMap(), "release").buildAndFail()
                assertTrue(localDetachedDenied.output.contains("Release is disabled for detached HEAD"), localDetachedDenied.output)

                // Explicit local backend in CI retains CI branch identity on detached checkout
                File(project, "settings.gradle.kts").appendText("\ntagline { backend = pl.allegro.tech.build.extension.Backend.JGIT }\n")
                val ciDetachedEnv = github(project, "push", "feature-ci") + ("GITHUB_SHA" to head)
                val ciDetachedDenied = runner(project, ciDetachedEnv, "release").buildAndFail()
                assertTrue(ciDetachedDenied.output.contains("Release is disabled for branch 'feature-ci'"), ciDetachedDenied.output)
            }
        } finally {
            server.close()
            project.deleteRecursively()
        }
    }

    @Test
    fun `oldPrefix and forceVersion resolve legacy tags and forced candidates across CI and local backends`() {
        val ciProject = example("single-module")
        File(ciProject, "build.gradle.kts").appendText(
            """

                val releaseTask = tasks.named<pl.allegro.tech.build.ReleaseTask>("release")
                tasks.register<WriteProperties>("releaseSnapshotDetails") {
                    destinationFile = layout.buildDirectory.file("release.properties")
                    property("tagName", releaseTask.flatMap { it.tagName })
                    property("targetVersion", releaseTask.flatMap { it.targetVersion })
                    property("prerelease", releaseTask.flatMap { it.prerelease })
                    property("annotationMessage", releaseTask.flatMap { it.annotationMessage })
                }
            """.trimIndent(),
        )
        File(ciProject, "settings.gradle.kts").appendText(
            """

                tagline {
                    releasing {
                        annotation {
                            message { pos, ver, prev -> "${'$'}ver<-${'$'}{prev ?: "initial"}@${'$'}{pos.onTag}" }
                        }
                    }
                }
            """.trimIndent(),
        )
        val server = FakeProviderServer {
            FakeProviderServer.json(
                """[{"name":"xyz-1.2.3","commit":{"sha":"older1"}},{"name":"1.2.0","commit":{"sha":"older2"}}]""",
            )
        }
        try {
            val env = github(ciProject, "push", "main") + mapOf(
                "GITHUB_TOKEN" to "test-token",
                "GITHUB_API_URL" to server.url,
                "TAGLINE_OLD_PREFIX" to "xyz-",
            )
            val first = runner(ciProject, env, "versionDetails", "releaseSnapshotDetails").build()
            assertEquals("1.2.4", details(ciProject).getProperty("currentVersion"), first.output)
            val firstRelease = Properties().apply { File(ciProject, "build/release.properties").inputStream().use(::load) }
            assertEquals("v1.2.4", firstRelease.getProperty("tagName"))
            assertEquals("1.2.4<-1.2.3@false", firstRelease.getProperty("annotationMessage"))

            val cached = runner(ciProject, env, "versionDetails", "releaseSnapshotDetails").build()
            assertTrue(cached.output.contains("Reusing configuration cache"), cached.output)

            // Empty -Ptagline.oldPrefix= overrides TAGLINE_OLD_PREFIX=xyz- and matches bare 1.2.0
            val bareOverride = runner(ciProject, env, "versionDetails", "releaseSnapshotDetails", "-Ptagline.oldPrefix=").build()
            assertFalse(bareOverride.output.contains("Reusing configuration cache"), bareOverride.output)
            assertEquals("1.2.1", details(ciProject).getProperty("currentVersion"))
            val bareRelease = Properties().apply { File(ciProject, "build/release.properties").inputStream().use(::load) }
            assertEquals("v1.2.1", bareRelease.getProperty("tagName"))
            assertEquals("1.2.1<-1.2.0@false", bareRelease.getProperty("annotationMessage"))

            // -Ptagline.forceVersion updates project.version, publication, and ReleaseTask target
            runner(
                ciProject,
                env,
                "versionDetails",
                "releaseSnapshotDetails",
                "generatePomFileForLibraryPublication",
                "-Ptagline.forceVersion=2.0.0-rc.1",
            ).build()
            assertEquals("2.0.0-rc.1", details(ciProject).getProperty("currentVersion"))
            assertEquals("2.0.0-rc.1", details(ciProject).getProperty("nextVersion"))
            assertPublication(ciProject, "2.0.0-rc.1")
            val forcedRelease = Properties().apply { File(ciProject, "build/release.properties").inputStream().use(::load) }
            assertEquals("v2.0.0-rc.1", forcedRelease.getProperty("tagName"))
            assertEquals("true", forcedRelease.getProperty("prerelease"))
            assertEquals("2.0.0-rc.1<-1.2.3@false", forcedRelease.getProperty("annotationMessage"))
        } finally {
            server.close()
            ciProject.deleteRecursively()
        }

        // Local GIT & JGIT multi-prefix lookup across NEAREST_REACHABLE, HIGHEST_REACHABLE, HIGHEST_GLOBAL and rc promotion
        for (backend in listOf("GIT", "JGIT")) {
            val localProject = example("single-module")
            val settings = File(localProject, "settings.gradle.kts")
            val original = settings.readText()
            try {
                Git.init().setDirectory(localProject).setInitialBranch("main").call().use { git ->
                    commit(git)
                    git.tag().setName("xyz-2.0.0").setAnnotated(false).setSigned(false).call()
                    commit(git)
                    git.tag().setName("1.5.0").setAnnotated(false).setSigned(false).call()
                    commit(git)

                    for ((strategy, oldPref, expected) in listOf(
                        Triple(TagLookup.NEAREST_REACHABLE, "", "1.5.1"),
                        Triple(TagLookup.HIGHEST_REACHABLE, "xyz-", "2.0.1"),
                        Triple(TagLookup.HIGHEST_GLOBAL, "xyz-", "2.0.1"),
                    )) {
                        settings.writeText(
                            original + """

                                tagline {
                                    backend = pl.allegro.tech.build.extension.Backend.$backend
                                    versioning { branches { all { tagLookup = pl.allegro.tech.build.extension.TagLookup.$strategy } } }
                                }
                            """.trimIndent(),
                        )
                        runner(localProject, emptyMap(), "versionDetails", "-Ptagline.oldPrefix=$oldPref").build()
                        assertEquals(expected, details(localProject).getProperty("currentVersion"), "$backend $strategy")
                    }

                    // Exact rc tag promoted via -Ptagline.forceVersion=3.0.0
                    git.tag().setName("v3.0.0-rc.1").setAnnotated(false).setSigned(false).call()
                    runner(localProject, emptyMap(), "versionDetails", "generatePomFileForLibraryPublication", "-Ptagline.forceVersion=3.0.0").build()
                    assertEquals("3.0.0", details(localProject).getProperty("currentVersion"), backend)
                    assertEquals("v3.0.0-rc.1", details(localProject).getProperty("releaseTag"), backend)
                    assertPublication(localProject, "3.0.0")
                }
            } finally {
                localProject.deleteRecursively()
            }
        }
    }

    @Test
    fun `CI provider releases publish GitHub GitLab and Gitea releases without git support dryRun prereleases and invalidate configuration cache`() {
        val mapper = JsonMapper()
        val secondRevision = "b".repeat(40)

        data class ProviderCase(
            val name: String,
            val commitField: String,
            val tagsPath: String,
            val releasesPath: String,
            val acceptHeader: String,
            val authHeaderName: String,
            val authHeaderValue: String,
            val env: (File, String, String) -> Map<String, String>,
        )

        val providers = listOf(
            ProviderCase(
                name = "GitHub",
                commitField = "sha",
                tagsPath = "/repos/example/library/tags",
                releasesPath = "/repos/example/library/releases",
                acceptHeader = "application/vnd.github+json",
                authHeaderName = "Authorization",
                authHeaderValue = "Bearer gh-release-token",
                env = { dir, serverUrl, sha ->
                    github(dir, "push", "main") + mapOf(
                        "GITHUB_SHA" to sha,
                        "GITHUB_TOKEN" to "gh-release-token",
                        "GITHUB_API_URL" to serverUrl,
                    )
                },
            ),
            ProviderCase(
                name = "GitLab",
                commitField = "id",
                tagsPath = "/api/v4/projects/42/repository/tags",
                releasesPath = "/api/v4/projects/42/releases",
                acceptHeader = "application/json",
                authHeaderName = "PRIVATE-TOKEN",
                authHeaderValue = "gl-release-token",
                env = { _, serverUrl, sha ->
                    mapOf(
                        "GITLAB_CI" to "true",
                        "CI_PIPELINE_SOURCE" to "push",
                        "CI_COMMIT_REF_NAME" to "main",
                        "CI_COMMIT_SHA" to sha,
                        "CI_DEFAULT_BRANCH" to "main",
                        "CI_PROJECT_ID" to "42",
                        "GITLAB_TOKEN" to "gl-release-token",
                        "CI_API_V4_URL" to "$serverUrl/api/v4",
                    )
                },
            ),
            ProviderCase(
                name = "Gitea",
                commitField = "sha",
                tagsPath = "/api/v1/repos/example/library/tags",
                releasesPath = "/api/v1/repos/example/library/releases",
                acceptHeader = "application/json",
                authHeaderName = "Authorization",
                authHeaderValue = "token gitea-release-token",
                env = { dir, serverUrl, sha ->
                    github(dir, "push", "main") + mapOf(
                        "GITHUB_SHA" to sha,
                        "GITEA_ACTIONS" to "true",
                        "GITEA_TOKEN" to "gitea-release-token",
                        "GITHUB_API_URL" to "$serverUrl/api/v1",
                    )
                },
            ),
        )

        for (provider in providers) {
            val project = example("single-module")
            File(project, "settings.gradle.kts").appendText(
                """

                    tagline {
                        releasing {
                            annotation {
                                message { pos, ver, prev -> "Release ${'$'}ver from ${'$'}{prev ?: "initial"} at ${'$'}{pos.shortRevision}" }
                            }
                        }
                    }
                """.trimIndent(),
            )
            val publishedTags = CopyOnWriteArrayList<Pair<String, String>>()
            val server = FakeProviderServer { request ->
                when (request.method) {
                    "GET" -> {
                        assertEquals(provider.tagsPath, request.url.encodedPath, provider.name)
                        val body = publishedTags.joinToString(",", prefix = "[", postfix = "]") { (tag, sha) ->
                            """{"name":"$tag","commit":{"${provider.commitField}":"$sha"}}"""
                        }
                        FakeProviderServer.json(body)
                    }
                    "POST" -> {
                        assertEquals(provider.releasesPath, request.url.encodedPath, provider.name)
                        val json = mapper.readTree(request.body?.utf8().orEmpty())
                        val tag = json.path("tag_name").asString()
                        val sha = if (provider.name == "GitLab") {
                            json.path("ref").asString()
                        } else {
                            json.path("target_commitish").asString()
                        }
                        publishedTags.add(tag to sha)
                        FakeProviderServer.json(201, """{"tag_name":"$tag"}""")
                    }
                    else -> FakeProviderServer.status(405)
                }
            }
            try {
                val firstEnv = provider.env(project, server.url, revision)

                // 1. Pre-release build caches version 0.1.0 with empty releaseTag
                runner(project, firstEnv, "currentVersion", "versionDetails", "generatePomFileForLibraryPublication").build()
                assertEquals("0.1.0", details(project).getProperty("currentVersion"), provider.name)
                assertEquals("", details(project).getProperty("releaseTag"), provider.name)
                assertPublication(project, "0.1.0")
                val cachedBeforeRelease = runner(project, firstEnv, "currentVersion", "versionDetails", "generatePomFileForLibraryPublication").build()
                assertTrue(cachedBeforeRelease.output.contains("Reusing configuration cache"), "${provider.name}: ${cachedBeforeRelease.output}")

                // 2. -Ptagline.dryRun validates target and caches cleanly without sending POST
                val dryRun = runner(project, firstEnv, "release", "-Ptagline.dryRun").build()
                assertTrue(dryRun.output.contains("[dry-run] Would create ${provider.name} release v0.1.0"), "${provider.name}: ${dryRun.output}")
                val cachedDryRun = runner(project, firstEnv, "release", "-Ptagline.dryRun").build()
                assertTrue(cachedDryRun.output.contains("Reusing configuration cache"), "${provider.name}: ${cachedDryRun.output}")
                assertTrue(server.requests.none { it.method == "POST" }, "${provider.name} dryRun must not send POST")

                // 3. Initial :release publishes v0.1.0 without requiring .git
                val firstRelease = runner(project, firstEnv, "release").build()
                assertTrue(firstRelease.output.contains("Created ${provider.name} release v0.1.0"), "${provider.name}: ${firstRelease.output}")
                assertFalse(File(project, ".git").exists(), "${provider.name} must not require .git")
                val postRequests = server.requests.filter { it.method == "POST" }
                assertEquals(1, postRequests.size, provider.name)
                val firstPost = postRequests.single()
                assertEquals(provider.acceptHeader, firstPost.headers["Accept"], provider.name)
                assertEquals("application/json", firstPost.headers["Content-Type"], provider.name)
                assertEquals(provider.authHeaderValue, firstPost.headers[provider.authHeaderName], provider.name)
                val firstPayload = mapper.readTree(firstPost.body?.utf8().orEmpty())
                assertEquals("v0.1.0", firstPayload.path("tag_name").asString(), provider.name)
                assertEquals("v0.1.0", firstPayload.path("name").asString(), provider.name)
                if (provider.name == "GitLab") {
                    assertEquals(revision, firstPayload.path("ref").asString())
                    assertEquals("Release 0.1.0 from initial at aaaaaaa", firstPayload.path("tag_message").asString())
                    assertEquals("Release 0.1.0 from initial at aaaaaaa", firstPayload.path("description").asString())
                } else {
                    assertEquals(revision, firstPayload.path("target_commitish").asString(), provider.name)
                    assertEquals("Release 0.1.0 from initial at aaaaaaa", firstPayload.path("body").asString(), provider.name)
                    assertEquals(false, firstPayload.path("draft").asBoolean(), provider.name)
                    assertEquals(false, firstPayload.path("prerelease").asBoolean(), provider.name)
                }

                // 4. Newly created remote tag invalidates configuration cache and blocks duplicate release on same commit
                val afterRelease = runner(project, firstEnv, "currentVersion", "versionDetails", "generatePomFileForLibraryPublication").build()
                assertFalse(afterRelease.output.contains("Reusing configuration cache"), "${provider.name} must invalidate CC after new tag: ${afterRelease.output}")
                assertEquals("0.1.0", details(project).getProperty("currentVersion"), provider.name)
                assertEquals("v0.1.0", details(project).getProperty("releaseTag"), provider.name)
                assertEquals("0.1.1", details(project).getProperty("nextVersion"), provider.name)

                val duplicateCommitDenied = runner(project, firstEnv, "release").buildAndFail()
                assertTrue(duplicateCommitDenied.output.contains("already has release tag 'v0.1.0'"), duplicateCommitDenied.output)
                assertEquals(1, server.requests.count { it.method == "POST" }, "${provider.name} preflight must block duplicate POST")

                // 5. Next commit with -Ptagline.forceVersion=1.0.0-rc.1 publishes prerelease with previousVersion="0.1.0"
                val secondEnv = provider.env(project, server.url, secondRevision)
                runner(project, secondEnv, "release", "generatePomFileForLibraryPublication", "-Ptagline.forceVersion=1.0.0-rc.1").build()
                assertPublication(project, "1.0.0-rc.1")
                val secondPost = server.requests.filter { it.method == "POST" }.last()
                val secondPayload = mapper.readTree(secondPost.body?.utf8().orEmpty())
                assertEquals("v1.0.0-rc.1", secondPayload.path("tag_name").asString(), provider.name)
                if (provider.name == "GitLab") {
                    assertEquals(secondRevision, secondPayload.path("ref").asString())
                    assertEquals("Release 1.0.0-rc.1 from 0.1.0 at bbbbbbb", secondPayload.path("description").asString())
                } else {
                    assertEquals(secondRevision, secondPayload.path("target_commitish").asString(), provider.name)
                    assertEquals("Release 1.0.0-rc.1 from 0.1.0 at bbbbbbb", secondPayload.path("body").asString(), provider.name)
                    assertEquals(false, secondPayload.path("draft").asBoolean(), provider.name)
                    assertEquals(true, secondPayload.path("prerelease").asBoolean(), provider.name)
                }
            } finally {
                server.close()
                project.deleteRecursively()
            }
        }
    }

    @Test
    fun `GIT and JGIT push annotated release tags with configured messages`() {
        for (backend in listOf(Backend.GIT, Backend.JGIT)) {
            withLocalReleaseFixture(backend) { fixture ->
                val result = runner(fixture.project, emptyMap(), "release").build()
                assertTrue(result.output.contains("Created and pushed Git tag v0.1.0"), result.output)

                Git.open(fixture.project).use { local ->
                    val localRef = assertNotNull(local.repository.findRef("refs/tags/v0.1.0"), result.output)
                    val localTag = RevWalk(local.repository).use { it.parseTag(localRef.objectId) }
                    assertEquals("Release 0.1.0 from initial at ${fixture.revision.take(7)}", localTag.fullMessage, backend.name)
                    assertEquals(fixture.revision, local.repository.refDatabase.peel(localRef).peeledObjectId?.name, backend.name)
                }
                Git.open(fixture.origin).use { remote ->
                    val remoteRef = assertNotNull(remote.repository.findRef("refs/tags/v0.1.0"), backend.name)
                    assertEquals(fixture.revision, remote.repository.refDatabase.peel(remoteRef).peeledObjectId?.name, backend.name)
                }
            }
        }
    }

    @Test
    fun `GIT and JGIT dryRun validates origin without creating or pushing a tag`() {
        for (backend in listOf(Backend.GIT, Backend.JGIT)) {
            withLocalReleaseFixture(backend) { fixture ->
                val result = runner(fixture.project, emptyMap(), "release", "-Ptagline.dryRun").build()
                assertTrue(result.output.contains("[dry-run] Would create and push Git tag v0.1.0"), result.output)
                assertFalse(hasTag(fixture.project, "v0.1.0"), backend.name)
                assertFalse(hasTag(fixture.origin, "v0.1.0"), backend.name)
            }
        }
    }

    @Test
    fun `GIT and JGIT localOnly creates only a local annotated tag`() {
        for (backend in listOf(Backend.GIT, Backend.JGIT)) {
            withLocalReleaseFixture(backend) { fixture ->
                val result = runner(fixture.project, emptyMap(), "release", "-Ptagline.localOnly").build()
                assertTrue(result.output.contains("Created local Git tag v0.1.0"), result.output)
                assertTrue(hasTag(fixture.project, "v0.1.0"), backend.name)
                assertFalse(hasTag(fixture.origin, "v0.1.0"), backend.name)
            }
        }
    }

    @Test
    fun `GIT and JGIT reject remote-only duplicate tags without creating a local tag`() {
        for (backend in listOf(Backend.GIT, Backend.JGIT)) {
            withLocalReleaseFixture(backend) { fixture ->
                Git.open(fixture.origin).use { remote ->
                    remote.tag().setName("v0.1.0").setAnnotated(true).setMessage("Already published")
                        .setTagger(PersonIdent("Release Test", "release@example.com")).call()
                }

                val failure = runner(fixture.project, emptyMap(), "release").buildAndFail()
                assertTrue(failure.output.contains("already exists on remote 'origin'"), failure.output)
                assertFalse(hasTag(fixture.project, "v0.1.0"), backend.name)
                assertTrue(hasTag(fixture.origin, "v0.1.0"), backend.name)
            }
        }
    }

    @Test
    fun `GIT and JGIT reject fetched-behind and unfetched remote branch tips`() {
        for (backend in listOf(Backend.GIT, Backend.JGIT)) {
            withLocalReleaseFixture(backend) { fixture ->
                pushRemoteCommit(fixture.origin, "Remote advanced before fetch")
                Git.open(fixture.project).use { it.fetch().setRemote("origin").call() }

                val fetchedFailure = runner(fixture.project, emptyMap(), "release").buildAndFail()
                assertTrue(fetchedFailure.output.contains("behind or diverged from remote 'origin/main'"), fetchedFailure.output)
                assertFalse(hasTag(fixture.project, "v0.1.0"), backend.name)
            }

            withLocalReleaseFixture(backend) { fixture ->
                pushRemoteCommit(fixture.origin, "Remote advanced without fetch")

                val unfetchedFailure = runner(fixture.project, emptyMap(), "release").buildAndFail()
                assertTrue(unfetchedFailure.output.contains("behind or diverged from remote 'origin/main'"), unfetchedFailure.output)
                assertFalse(hasTag(fixture.project, "v0.1.0"), backend.name)
            }
        }
    }

    @Test
    fun `GIT and JGIT allow HEAD ahead of the remote branch tip`() {
        for (backend in listOf(Backend.GIT, Backend.JGIT)) {
            withLocalReleaseFixture(backend) { fixture ->
                Git.open(fixture.project).use { local -> commit(local, "Local ahead commit") }
                val localHead = Git.open(fixture.project).use { it.repository.resolve("HEAD").name }

                val result = runner(fixture.project, emptyMap(), "release").build()
                assertTrue(result.output.contains("Created and pushed Git tag v0.1.0"), result.output)
                Git.open(fixture.origin).use { remote ->
                    val remoteTag = assertNotNull(remote.repository.findRef("refs/tags/v0.1.0"), backend.name)
                    assertEquals(localHead, remote.repository.refDatabase.peel(remoteTag).peeledObjectId?.name, backend.name)
                }
            }
        }
    }

    @Test
    fun `GIT and JGIT reject diverged branch tips but allow ahead overrides`() {
        for (backend in listOf(Backend.GIT, Backend.JGIT)) {
            withLocalReleaseFixture(backend) { fixture ->
                Git.open(fixture.project).use { local -> commit(local, "Local divergent commit") }
                pushRemoteCommit(fixture.origin, "Remote divergent commit")

                val divergedFailure = runner(fixture.project, emptyMap(), "release").buildAndFail()
                assertTrue(divergedFailure.output.contains("behind or diverged from remote 'origin/main'"), divergedFailure.output)
                assertFalse(hasTag(fixture.project, "v0.1.0"), backend.name)
            }

            withLocalReleaseFixture(backend, requireAheadOfRemote = false) { fixture ->
                pushRemoteCommit(fixture.origin, "Remote advanced while ahead check is disabled")

                val result = runner(fixture.project, emptyMap(), "release").build()
                assertTrue(result.output.contains("Created and pushed Git tag v0.1.0"), result.output)
                assertTrue(hasTag(fixture.origin, "v0.1.0"), backend.name)
            }
        }
    }

    @Test
    fun `GIT and JGIT roll back local tags when origin rejects the push`() {
        for (backend in listOf(Backend.GIT, Backend.JGIT)) {
            withLocalReleaseFixture(backend) { fixture ->
                val rejectingPushTarget = createConflictingPushTarget(fixture.project)
                Git.open(fixture.project).use { local ->
                    local.repository.config.apply {
                        setString("remote", "origin", "pushurl", rejectingPushTarget.toURI().toString())
                        save()
                    }
                }

                val failure = runner(fixture.project, emptyMap(), "release").buildAndFail()
                assertTrue(failure.output.contains("Failed to push Git tag 'v0.1.0'"), failure.output)
                assertFalse(hasTag(fixture.project, "v0.1.0"), "Failed push must remove local tag for ${backend.name}")
                assertFalse(hasTag(fixture.origin, "v0.1.0"), backend.name)
            }
        }
    }

    @Test
    fun `GIT and JGIT authenticate against HTTPS origin honor CLI auth overrides and redact secrets`() {
        val validUser = "ci-username"
        val errPacketUser = "err-username"
        val validSecret = "https-valid-secret-901!"
        val wrongDslSecret = "https-wrong-dsl-secret-234!"
        val wrongCliSecret = "https-wrong-cli-secret-567!"
        val forbiddenTokens = listOf(
            validSecret,
            wrongDslSecret,
            wrongCliSecret,
            Base64.getEncoder().encodeToString("$validUser:$validSecret".toByteArray(StandardCharsets.UTF_8)),
            Base64.getEncoder().encodeToString("$validUser:$wrongDslSecret".toByteArray(StandardCharsets.UTF_8)),
            Base64.getEncoder().encodeToString("$errPacketUser:$wrongCliSecret".toByteArray(StandardCharsets.UTF_8)),
        )

        fun assertNoSecretLeaked(output: String, context: String) {
            for (token in forbiddenTokens) {
                assertFalse(output.contains(token), "$context leaked secret '$token' in:\n$output")
            }
        }

        GitServer().use { gitServer ->
            for (backend in listOf(Backend.GIT, Backend.JGIT)) {
                val repoName = "auth-${backend.name.lowercase()}"
                val httpsUrl = gitServer.httpsRepository(repoName, validUser, validSecret) {}
                val remoteBare = gitServer.bareRepository(repoName)
                val project = example("single-module")
                val settingsFile = File(project, "settings.gradle.kts")
                val baseSettings = settingsFile.readText()

                fun writeAuthSettings(username: String, password: String) {
                    settingsFile.writeText(
                        baseSettings + """

                            tagline {
                                backend = pl.allegro.tech.build.extension.Backend.${backend.name}
                                git {
                                    email = "release@example.com"
                                    username = "$username"
                                    password = "$password"
                                }
                                versioning { branches { named("main") { release = true } } }
                                releasing {
                                    annotation {
                                        message { pos, ver, prev -> "Release ${'$'}ver from ${'$'}{prev ?: "initial"} at ${'$'}{pos.shortRevision}" }
                                    }
                                }
                            }
                        """.trimIndent(),
                    )
                }

                try {
                    val head1 = Git.init().setDirectory(project).setInitialBranch("main").call().use { local ->
                        commit(local, "Initial HTTPS commit")
                        local.push()
                            .setRemote(remoteBare.toURI().toString())
                            .setRefSpecs(RefSpec("refs/heads/main:refs/heads/main"))
                            .call()
                        local.remoteAdd().setName("origin").setUri(URIish(httpsUrl)).call()
                        local.repository.config.apply {
                            setString("user", null, "name", "Release Test")
                            setString("user", null, "email", "release@example.com")
                            setBoolean("http", null, "sslVerify", false)
                            setString("credential", null, "helper", "")
                            save()
                        }
                        local.repository.resolve("HEAD").name
                    }

                    // 1. Invalid DSL credentials fail, redact echoed secrets, and reuse CC across repeated failures
                    writeAuthSettings(validUser, wrongDslSecret)
                    val dslFail = runner(project, emptyMap(), "release").buildAndFail()
                    assertTrue(dslFail.output.contains("Failed to query remote 'origin'"), "${backend.name}: ${dslFail.output}")
                    assertNoSecretLeaked(dslFail.output, "${backend.name} wrong DSL password")
                    if (backend == Backend.GIT) {
                        assertTrue(dslFail.output.contains("[redacted]"), "${backend.name} should redact echoed server error:\n${dslFail.output}")
                    }
                    val cachedDslFail = runner(project, emptyMap(), "release").buildAndFail()
                    assertTrue(cachedDslFail.output.contains("Reusing configuration cache"), "${backend.name}: ${cachedDslFail.output}")
                    assertNoSecretLeaked(cachedDslFail.output, "${backend.name} cached wrong DSL password")
                    assertFalse(hasTag(project, "v0.1.0"), backend.name)
                    assertFalse(hasTag(remoteBare, "v0.1.0"), backend.name)

                    // 2. Invalid -Ptagline.git.auth.* override fails and redacts CLI secret (even via Smart HTTP ERR packet in JGit cause chain)
                    val cliFail = runner(
                        project,
                        emptyMap(),
                        "release",
                        "-Ptagline.git.auth.username=$errPacketUser",
                        "-Ptagline.git.auth.password=$wrongCliSecret",
                    ).buildAndFail()
                    assertTrue(cliFail.output.contains("Failed to query remote 'origin'"), "${backend.name}: ${cliFail.output}")
                    assertTrue(cliFail.output.contains("[redacted]"), "${backend.name} must redact echoed CLI secret:\n${cliFail.output}")
                    assertNoSecretLeaked(cliFail.output, "${backend.name} wrong CLI password")
                    assertFalse(hasTag(project, "v0.1.0"), backend.name)

                    // 3. Valid -Ptagline.git.auth.* override supersedes invalid DSL credentials, reuses CC on dryRun, and pushes v0.1.0
                    val dry1 = runner(
                        project,
                        emptyMap(),
                        "release",
                        "-Ptagline.dryRun",
                        "-Ptagline.git.auth.username=$validUser",
                        "-Ptagline.git.auth.password=$validSecret",
                    ).build()
                    assertNoSecretLeaked(dry1.output, "${backend.name} dryRun")
                    val dry2 = runner(
                        project,
                        emptyMap(),
                        "release",
                        "-Ptagline.dryRun",
                        "-Ptagline.git.auth.username=$validUser",
                        "-Ptagline.git.auth.password=$validSecret",
                    ).build()
                    assertTrue(dry2.output.contains("Reusing configuration cache"), "${backend.name}: ${dry2.output}")
                    assertNoSecretLeaked(dry2.output, "${backend.name} cached dryRun")

                    gitServer.authenticatedUsers.clear()
                    val overrideRelease = runner(
                        project,
                        emptyMap(),
                        "release",
                        "-Ptagline.git.auth.username=$validUser",
                        "-Ptagline.git.auth.password=$validSecret",
                    ).build()
                    assertTrue(overrideRelease.output.contains("Created and pushed Git tag v0.1.0"), "${backend.name}: ${overrideRelease.output}")
                    assertNoSecretLeaked(overrideRelease.output, "${backend.name} override release")
                    assertTrue(gitServer.authenticatedUsers.contains(validUser), "${backend.name} must authenticate over HTTPS")
                    Git.open(remoteBare).use { remote ->
                        val ref = assertNotNull(remote.repository.findRef("refs/tags/v0.1.0"), backend.name)
                        val tag = RevWalk(remote.repository).use { it.parseTag(ref.objectId) }
                        assertEquals("Release 0.1.0 from initial at ${head1.take(7)}", tag.fullMessage, backend.name)
                        assertEquals(head1, remote.repository.refDatabase.peel(ref).peeledObjectId?.name, backend.name)
                    }

                    // 4. Valid DSL git.username/git.password pushes subsequent v0.1.1 without CLI flags
                    val head2 = Git.open(project).use { local ->
                        commit(local, "Second HTTPS commit")
                        local.repository.resolve("HEAD").name
                    }
                    writeAuthSettings(validUser, validSecret)
                    val dslRelease = runner(project, emptyMap(), "release").build()
                    assertTrue(dslRelease.output.contains("Created and pushed Git tag v0.1.1"), "${backend.name}: ${dslRelease.output}")
                    assertNoSecretLeaked(dslRelease.output, "${backend.name} DSL release")
                    Git.open(remoteBare).use { remote ->
                        val ref = assertNotNull(remote.repository.findRef("refs/tags/v0.1.1"), backend.name)
                        val tag = RevWalk(remote.repository).use { it.parseTag(ref.objectId) }
                        assertEquals("Release 0.1.1 from 0.1.0 at ${head2.take(7)}", tag.fullMessage, backend.name)
                        assertEquals(head2, remote.repository.refDatabase.peel(ref).peeledObjectId?.name, backend.name)
                    }
                } finally {
                    project.deleteRecursively()
                }
            }
        }
    }

    @Test
    fun `GIT and JGIT release on release branches with custom tagPrefix and pass previousVersion on subsequent release`() {
        for (backend in listOf(Backend.GIT, Backend.JGIT)) {
            val project = example("single-module")
            val origin = File(project.parentFile, "${project.name}-origin.git")
            File(project, "settings.gradle.kts").appendText(
                """

                    tagline {
                        backend = pl.allegro.tech.build.extension.Backend.${backend.name}
                        git { email = "release@example.com" }
                        versioning {
                            branches {
                                named("release/*") {
                                    release = true
                                    tagPrefix = "rv"
                                }
                            }
                        }
                        releasing {
                            annotation {
                                message { pos, ver, prev -> "Release ${'$'}ver from ${'$'}{prev ?: "initial"} on ${'$'}{pos.branch} at ${'$'}{pos.shortRevision}" }
                            }
                        }
                    }
                """.trimIndent(),
            )
            Git.init().setBare(true).setInitialBranch("main").setDirectory(origin).call().close()
            val local = Git.init().setDirectory(project).setInitialBranch("main").call()
            try {
                local.repository.config.apply {
                    setString("user", null, "name", "Release Test")
                    setString("user", null, "email", "release@example.com")
                    save()
                }
                commit(local, "Initial main commit")
                local.tag().setName("v9.0.0").setAnnotated(true).setMessage("Mainline tag")
                    .setTagger(PersonIdent("Release Test", "release@example.com")).call()
                local.checkout().setCreateBranch(true).setName("release/1.x").call()
                commit(local, "First release/1.x commit")
                val rev1 = local.repository.resolve("HEAD").name
                local.remoteAdd().setName("origin").setUri(URIish(origin.toURI().toString())).call()
                local.push()
                    .setRemote("origin")
                    .setRefSpecs(
                        RefSpec("refs/heads/main:refs/heads/main"),
                        RefSpec("refs/heads/release/1.x:refs/heads/release/1.x"),
                        RefSpec("refs/tags/v9.0.0:refs/tags/v9.0.0"),
                    )
                    .call()

                // 1. First release on release/1.x uses rv prefix and previousVersion = null
                val firstRelease = runner(project, emptyMap(), "release").build()
                assertTrue(firstRelease.output.contains("Created and pushed Git tag rv0.1.0"), "${backend.name}: ${firstRelease.output}")
                Git.open(origin).use { remote ->
                    val ref = assertNotNull(remote.repository.findRef("refs/tags/rv0.1.0"), backend.name)
                    val tag = RevWalk(remote.repository).use { it.parseTag(ref.objectId) }
                    assertEquals("Release 0.1.0 from initial on release/1.x at ${rev1.take(7)}", tag.fullMessage, backend.name)
                    assertEquals(rev1, remote.repository.refDatabase.peel(ref).peeledObjectId?.name, backend.name)
                }

                // Configuration cache invalidates on new tag, then reuses cleanly on both read and preflight failure
                runner(project, emptyMap(), "currentVersion", "versionDetails").build()
                assertEquals("0.1.0", details(project).getProperty("currentVersion"), backend.name)
                assertEquals("rv0.1.0", details(project).getProperty("releaseTag"), backend.name)
                assertEquals("0.1.1", details(project).getProperty("nextVersion"), backend.name)
                val cachedDetails = runner(project, emptyMap(), "currentVersion", "versionDetails").build()
                assertTrue(cachedDetails.output.contains("Reusing configuration cache"), "${backend.name}: ${cachedDetails.output}")

                val alreadyTagged1 = runner(project, emptyMap(), "release").buildAndFail()
                assertTrue(alreadyTagged1.output.contains("already has release tag 'rv0.1.0'"), alreadyTagged1.output)
                val alreadyTagged2 = runner(project, emptyMap(), "release").buildAndFail()
                assertTrue(alreadyTagged2.output.contains("Reusing configuration cache"), "${backend.name}: ${alreadyTagged2.output}")

                // 2. Second commit on release/1.x increments rv0.1.0 -> rv0.1.1 with previousVersion = "0.1.0"
                commit(local, "Second release/1.x commit")
                val rev2 = local.repository.resolve("HEAD").name
                val secondRelease = runner(project, emptyMap(), "release").build()
                assertTrue(secondRelease.output.contains("Created and pushed Git tag rv0.1.1"), "${backend.name}: ${secondRelease.output}")
                Git.open(origin).use { remote ->
                    val ref = assertNotNull(remote.repository.findRef("refs/tags/rv0.1.1"), backend.name)
                    val tag = RevWalk(remote.repository).use { it.parseTag(ref.objectId) }
                    assertEquals("Release 0.1.1 from 0.1.0 on release/1.x at ${rev2.take(7)}", tag.fullMessage, backend.name)
                    assertEquals(rev2, remote.repository.refDatabase.peel(ref).peeledObjectId?.name, backend.name)
                }
            } finally {
                local.close()
                project.deleteRecursively()
                origin.deleteRecursively()
            }
        }
    }

    @Test
    fun `explicit GIT and JGIT backends on CI push tags to real origin without provider POST`() {
        for (backend in listOf(Backend.GIT, Backend.JGIT)) {
            val project = example("single-module")
            val origin = File(project.parentFile, "${project.name}-origin.git")
            val server = FakeProviderServer { FakeProviderServer.status(500, "Unexpected CI API call") }
            File(project, "settings.gradle.kts").appendText(
                """

                    tagline {
                        backend = pl.allegro.tech.build.extension.Backend.${backend.name}
                        git { email = "ci-release@example.com" }
                        releasing {
                            annotation {
                                message { pos, ver, prev -> "CI release ${'$'}ver from ${'$'}{prev ?: "initial"} on ${'$'}{pos.branch} at ${'$'}{pos.shortRevision}" }
                            }
                        }
                    }
                """.trimIndent(),
            )
            Git.init().setBare(true).setInitialBranch("main").setDirectory(origin).call().close()
            val local = Git.init().setDirectory(project).setInitialBranch("main").call()
            try {
                local.repository.config.apply {
                    setString("user", null, "name", "CI Release Test")
                    setString("user", null, "email", "ci-release@example.com")
                    save()
                }
                commit(local, "Initial CI commit")
                val rev1 = local.repository.resolve("HEAD").name
                local.remoteAdd().setName("origin").setUri(URIish(origin.toURI().toString())).call()
                local.push().setRemote("origin").setRefSpecs(RefSpec("refs/heads/main:refs/heads/main")).call()
                // Simulate detached CI checkout (actions/checkout & GitLab Runner)
                local.checkout().setName(rev1).call()

                // 1. Non-release CI branch is blocked by preflight using CI branch identity and reuses CC
                val ghFeatureEnv = github(project, "push", "feature/ci") + mapOf(
                    "GITHUB_SHA" to rev1,
                    "GITHUB_TOKEN" to "gh-token",
                    "GITHUB_API_URL" to server.url,
                )
                val featureDenied1 = runner(project, ghFeatureEnv, "release").buildAndFail()
                assertTrue(featureDenied1.output.contains("Release is disabled for branch 'feature/ci'"), "${backend.name}: ${featureDenied1.output}")
                val featureDenied2 = runner(project, ghFeatureEnv, "release").buildAndFail()
                assertTrue(featureDenied2.output.contains("Reusing configuration cache"), "${backend.name}: ${featureDenied2.output}")
                assertTrue(server.requests.isEmpty(), "${backend.name} feature failure must not call provider API")

                // 2. GitHub Actions on main (detached HEAD) pushes v0.1.0 to real origin without provider POST
                val ghMainEnv = github(project, "push", "main") + mapOf(
                    "GITHUB_SHA" to rev1,
                    "GITHUB_TOKEN" to "gh-token",
                    "GITHUB_API_URL" to server.url,
                )
                runner(project, ghMainEnv, "release", "-Ptagline.dryRun").build()
                val cachedDry = runner(project, ghMainEnv, "release", "-Ptagline.dryRun").build()
                assertTrue(cachedDry.output.contains("Reusing configuration cache"), "${backend.name}: ${cachedDry.output}")

                val ghRelease = runner(project, ghMainEnv, "release").build()
                assertTrue(ghRelease.output.contains("Created and pushed Git tag v0.1.0"), "${backend.name}: ${ghRelease.output}")
                assertTrue(server.requests.isEmpty(), "${backend.name} on GitHub CI must not call provider API: ${server.paths}")
                Git.open(origin).use { remote ->
                    val ref = assertNotNull(remote.repository.findRef("refs/tags/v0.1.0"), backend.name)
                    val tag = RevWalk(remote.repository).use { it.parseTag(ref.objectId) }
                    assertEquals("CI release 0.1.0 from initial on main at ${rev1.take(7)}", tag.fullMessage, backend.name)
                    assertEquals(rev1, remote.repository.refDatabase.peel(ref).peeledObjectId?.name, backend.name)
                }

                // 3. GitLab CI on next commit (detached HEAD) pushes v0.1.1 with previousVersion = "0.1.0" and zero provider calls
                local.checkout().setName("main").call()
                commit(local, "Second CI commit")
                val rev2 = local.repository.resolve("HEAD").name
                local.push().setRemote("origin").setRefSpecs(RefSpec("refs/heads/main:refs/heads/main")).call()
                local.checkout().setName(rev2).call()

                val gitlabMainEnv = mapOf(
                    "GITLAB_CI" to "true",
                    "CI_PIPELINE_SOURCE" to "push",
                    "CI_COMMIT_REF_NAME" to "main",
                    "CI_COMMIT_SHA" to rev2,
                    "CI_DEFAULT_BRANCH" to "main",
                    "CI_PROJECT_ID" to "42",
                    "CI_JOB_TOKEN" to "gl-token",
                    "CI_API_V4_URL" to "${server.url}/api/v4",
                )
                val glRelease = runner(project, gitlabMainEnv, "release").build()
                assertTrue(glRelease.output.contains("Created and pushed Git tag v0.1.1"), "${backend.name}: ${glRelease.output}")
                assertTrue(server.requests.isEmpty(), "${backend.name} on GitLab CI must not call provider API: ${server.paths}")
                Git.open(origin).use { remote ->
                    val ref = assertNotNull(remote.repository.findRef("refs/tags/v0.1.1"), backend.name)
                    val tag = RevWalk(remote.repository).use { it.parseTag(ref.objectId) }
                    assertEquals("CI release 0.1.1 from 0.1.0 on main at ${rev2.take(7)}", tag.fullMessage, backend.name)
                    assertEquals(rev2, remote.repository.refDatabase.peel(ref).peeledObjectId?.name, backend.name)
                }
            } finally {
                local.close()
                server.close()
                project.deleteRecursively()
                origin.deleteRecursively()
            }
        }
    }

    @Test
    fun `CI release fails fast without touching local git on malformed context missing tokens HTTP errors and redacts secrets`() {
        val project = example("single-module")
        val settings = File(project, "settings.gradle.kts")
        val baseSettings = settings.readText() + "\ntagline { versioning { branches { all { release = true } } } }\n"
        settings.writeText(baseSettings)

        val ghSecret = "ghp_super_secret_987654"
        val glSecret = "glpat_super_secret_987654"
        val giteaSecret = "gitea_super_secret_987654"
        val postStatus = AtomicReference(403)
        val postBody = AtomicReference("""{"message":"Token denied"}""")

        val server = FakeProviderServer { request ->
            when (request.method) {
                "GET" -> FakeProviderServer.json("[]")
                "POST" -> FakeProviderServer.json(postStatus.get(), postBody.get())
                else -> FakeProviderServer.status(405)
            }
        }
        try {
            Git.init().setDirectory(project).setInitialBranch("main").call().use { git ->
                commit(git)
                val head = git.repository.resolve("HEAD").name

                fun assertFailsWithoutLocalTag(
                    env: Map<String, String>,
                    expectedSubstring: String,
                    vararg options: String,
                ): BuildResult {
                    val failure = runner(project, env, "release", *options).buildAndFail()
                    assertTrue(failure.output.contains(expectedSubstring), "Expected '$expectedSubstring' in:\n${failure.output}")
                    for (secret in listOf(ghSecret, glSecret, giteaSecret)) {
                        assertFalse(failure.output.contains(secret), "Secret '$secret' leaked in:\n${failure.output}")
                    }
                    assertTrue(git.tagList().call().isEmpty(), "CI failure must never create local Git tags")
                    return failure
                }

                // 1. Malformed CI context (fallbackFailure != null) and unsupported CI events fail fast even with local .git
                val malformedGh = github(project, "push", "main", payload = "{") + mapOf(
                    "GITHUB_SHA" to head,
                    "GITHUB_TOKEN" to ghSecret,
                    "GITHUB_API_URL" to server.url,
                )
                assertFailsWithoutLocalTag(malformedGh, "GitHub event payload could not be parsed")

                val prGh = github(project, "pull_request", "feature/pr") + mapOf(
                    "GITHUB_SHA" to head,
                    "GITHUB_TOKEN" to ghSecret,
                    "GITHUB_API_URL" to server.url,
                )
                assertFailsWithoutLocalTag(prGh, "GitHub event 'pull_request' is not supported")

                val mrGitLab = mapOf(
                    "GITLAB_CI" to "true",
                    "CI_PIPELINE_SOURCE" to "merge_request_event",
                    "CI_COMMIT_REF_NAME" to "feature/mr",
                    "CI_COMMIT_SHA" to head,
                    "CI_DEFAULT_BRANCH" to "main",
                    "CI_PROJECT_ID" to "42",
                    "CI_JOB_TOKEN" to glSecret,
                    "CI_API_V4_URL" to "${server.url}/api/v4",
                )
                assertFailsWithoutLocalTag(mrGitLab, "merge_request_event")

                // 2. Missing CI tokens fail fast instead of falling back to local git
                val missingGhToken = github(project, "push", "main") + ("GITHUB_SHA" to head)
                assertFailsWithoutLocalTag(missingGhToken, "GH_TOKEN or GITHUB_TOKEN")

                val missingGlToken = mapOf(
                    "GITLAB_CI" to "true",
                    "CI_PIPELINE_SOURCE" to "push",
                    "CI_COMMIT_REF_NAME" to "main",
                    "CI_COMMIT_SHA" to head,
                    "CI_DEFAULT_BRANCH" to "main",
                    "CI_PROJECT_ID" to "42",
                    "CI_API_V4_URL" to "${server.url}/api/v4",
                )
                assertFailsWithoutLocalTag(missingGlToken, "GITLAB_TOKEN or CI_JOB_TOKEN")

                val missingGiteaToken = github(project, "push", "main") + mapOf(
                    "GITHUB_SHA" to head,
                    "GITEA_ACTIONS" to "true",
                    "GITHUB_API_URL" to "${server.url}/api/v1",
                )
                assertFailsWithoutLocalTag(missingGiteaToken, "GITEA_TOKEN or GITHUB_TOKEN")
                assertEquals(0, server.requests.count { it.method == "POST" })

                // 3. HTTP 403 echoing secret tokens and HTTP 409 / 422 duplicate errors fail fast with secrets redacted
                val ghEnv = github(project, "push", "main") + mapOf(
                    "GITHUB_SHA" to head,
                    "GITHUB_TOKEN" to ghSecret,
                    "GITHUB_API_URL" to server.url,
                )
                postStatus.set(403)
                postBody.set("""{"message":"Resource not accessible for Bearer $ghSecret"}""")
                val ghForbidden = assertFailsWithoutLocalTag(ghEnv, "contents: write")
                assertTrue(ghForbidden.output.contains("HTTP 403"), ghForbidden.output)

                postStatus.set(422)
                postBody.set("""{"message":"Validation Failed","errors":[{"resource":"Release","field":"tag_name","code":"already_exists"}]}""")
                assertFailsWithoutLocalTag(ghEnv, "HTTP 422")

                val glEnv = missingGlToken + ("CI_JOB_TOKEN" to glSecret)
                postStatus.set(403)
                postBody.set("""{"message":"Forbidden for job token $glSecret"}""")
                val glForbidden = assertFailsWithoutLocalTag(glEnv, "GITLAB_TOKEN")
                assertTrue(glForbidden.output.contains("HTTP 403"), glForbidden.output)

                postStatus.set(409)
                postBody.set("""{"message":"Release already exists"}""")
                assertFailsWithoutLocalTag(glEnv, "HTTP 409")

                val giteaEnv = missingGiteaToken + ("GITEA_TOKEN" to giteaSecret)
                postStatus.set(403)
                postBody.set("""{"message":"Forbidden for token $giteaSecret"}""")
                assertFailsWithoutLocalTag(giteaEnv, "HTTP 403")

                // 4. -Ptagline.localOnly and explicit Backend.JGIT bypass CI Release API endpoints
                val postsBeforeLocal = server.requests.count { it.method == "POST" }
                val localOnly = runner(project, ghEnv, "release", "-Ptagline.localOnly").build()
                assertTrue(localOnly.output.contains("Created local Git tag v0.1.0"), localOnly.output)
                assertEquals(1, git.tagList().call().size, "localOnly must create the local tag")
                git.tagDelete().setTags("v0.1.0").call()
                settings.writeText(baseSettings + "\ntagline { backend = pl.allegro.tech.build.extension.Backend.JGIT }\n")
                assertFailsWithoutLocalTag(ghEnv, "remote 'origin' is not configured")
                assertEquals(postsBeforeLocal, server.requests.count { it.method == "POST" }, "Local overrides must bypass CI POST")
            }
        } finally {
            server.close()
            project.deleteRecursively()
        }
    }

    @Test
    fun `CI release migrates xyz and bare prefixes across GitHub GitLab and Gitea and resolves without oldPrefix afterwards`() {
        val mapper = JsonMapper()
        val nextRevision = "b".repeat(40)

        data class MigrationCase(
            val name: String,
            val commitField: String,
            val releasesPath: String,
            val initialTags: List<Pair<String, String>>,
            val releaseArgs: List<String>,
            val extraReleaseEnv: Map<String, String>,
            val baseEnv: (File, String, String) -> Map<String, String>,
        )

        val cases = listOf(
            // GitHub: TAGLINE_OLD_PREFIX=xyz- migrates xyz-1.2.3 -> v1.2.4 (beating lower v1.1.0)
            MigrationCase(
                name = "GitHub",
                commitField = "sha",
                releasesPath = "/repos/example/library/releases",
                initialTags = listOf("xyz-1.2.3" to "older1", "v1.1.0" to "older2"),
                releaseArgs = emptyList(),
                extraReleaseEnv = mapOf("TAGLINE_OLD_PREFIX" to "xyz-"),
                baseEnv = { dir, serverUrl, sha ->
                    github(dir, "push", "main") + mapOf(
                        "GITHUB_SHA" to sha,
                        "GH_TOKEN" to "gh-migrate-token",
                        "GITHUB_API_URL" to serverUrl,
                    )
                },
            ),
            // GitLab: -Ptagline.oldPrefix= overrides TAGLINE_OLD_PREFIX=xyz- and migrates bare 1.2.3 -> v1.2.4
            MigrationCase(
                name = "GitLab",
                commitField = "id",
                releasesPath = "/api/v4/projects/42/releases",
                initialTags = listOf("xyz-9.9.9" to "older1", "1.2.3" to "older2", "not-semver" to "older3"),
                releaseArgs = listOf("-Ptagline.oldPrefix="),
                extraReleaseEnv = mapOf("TAGLINE_OLD_PREFIX" to "xyz-"),
                baseEnv = { _, serverUrl, sha ->
                    mapOf(
                        "GITLAB_CI" to "true",
                        "CI_PIPELINE_SOURCE" to "push",
                        "CI_COMMIT_REF_NAME" to "main",
                        "CI_COMMIT_SHA" to sha,
                        "CI_DEFAULT_BRANCH" to "main",
                        "CI_PROJECT_ID" to "42",
                        "GITLAB_TOKEN" to "gl-migrate-token",
                        "CI_API_V4_URL" to "$serverUrl/api/v4",
                    )
                },
            ),
            // Gitea: TAGLINE_OLD_PREFIX="" (empty env var) migrates bare 1.2.3 -> v1.2.4
            MigrationCase(
                name = "Gitea",
                commitField = "sha",
                releasesPath = "/api/v1/repos/example/library/releases",
                initialTags = listOf("1.2.3" to "older1", "unrelated" to "older2"),
                releaseArgs = emptyList(),
                extraReleaseEnv = mapOf("TAGLINE_OLD_PREFIX" to ""),
                baseEnv = { dir, serverUrl, sha ->
                    github(dir, "push", "main") + mapOf(
                        "GITHUB_SHA" to sha,
                        "GITEA_ACTIONS" to "true",
                        "GITEA_TOKEN" to "gitea-migrate-token",
                        "GITHUB_API_URL" to "$serverUrl/api/v1",
                    )
                },
            ),
        )

        for (case in cases) {
            val project = example("single-module")
            File(project, "settings.gradle.kts").appendText(
                """

                    tagline {
                        releasing {
                            annotation {
                                message { pos, ver, prev -> "Migrated ${'$'}ver from ${'$'}{prev ?: "none"} at ${'$'}{pos.shortRevision}" }
                            }
                        }
                    }
                """.trimIndent(),
            )
            val remoteTags = CopyOnWriteArrayList(case.initialTags)
            val server = FakeProviderServer { request ->
                when (request.method) {
                    "GET" -> {
                        val body = remoteTags.joinToString(",", prefix = "[", postfix = "]") { (tag, sha) ->
                            """{"name":"$tag","commit":{"${case.commitField}":"$sha"}}"""
                        }
                        FakeProviderServer.json(body)
                    }
                    "POST" -> {
                        assertEquals(case.releasesPath, request.url.encodedPath, case.name)
                        val json = mapper.readTree(request.body?.utf8().orEmpty())
                        val tag = json.path("tag_name").asString()
                        val sha = if (case.name == "GitLab") json.path("ref").asString() else json.path("target_commitish").asString()
                        remoteTags.add(tag to sha)
                        FakeProviderServer.json(201, """{"tag_name":"$tag"}""")
                    }
                    else -> FakeProviderServer.status(405)
                }
            }
            try {
                val releaseEnv = case.baseEnv(project, server.url, revision) + case.extraReleaseEnv
                val tasks = (listOf("release", "generatePomFileForLibraryPublication") + case.releaseArgs).toTypedArray()
                val releaseResult = runner(project, releaseEnv, *tasks).build()
                assertTrue(releaseResult.output.contains("Created ${case.name} release v1.2.4"), "${case.name}: ${releaseResult.output}")
                assertPublication(project, "1.2.4")

                val postPayload = mapper.readTree(server.requests.single { it.method == "POST" }.body?.utf8().orEmpty())
                assertEquals("v1.2.4", postPayload.path("tag_name").asString(), case.name)
                val noteField = if (case.name == "GitLab") "description" else "body"
                assertEquals("Migrated 1.2.4 from 1.2.3 at aaaaaaa", postPayload.path(noteField).asString(), case.name)

                // Subsequent builds WITHOUT oldPrefix resolve from the newly published v1.2.4 tag
                val cleanTaggedEnv = case.baseEnv(project, server.url, revision)
                runner(project, cleanTaggedEnv, "versionDetails").build()
                assertEquals("1.2.4", details(project).getProperty("currentVersion"), case.name)
                assertEquals("v1.2.4", details(project).getProperty("releaseTag"), case.name)
                assertEquals("1.2.5", details(project).getProperty("nextVersion"), case.name)

                val cleanNextEnv = case.baseEnv(project, server.url, nextRevision)
                runner(project, cleanNextEnv, "versionDetails").build()
                assertEquals("1.2.5", details(project).getProperty("currentVersion"), case.name)
                assertEquals("1.2.4", details(project).getProperty("baseVersion"), case.name)
            } finally {
                server.close()
                project.deleteRecursively()
            }
        }
    }

    @Test
    fun `CI release with reachable tagLookup delegates oldPrefix tag read locally while publishing provider release`() {
        val mapper = JsonMapper()
        val project = example("single-module")
        File(project, "settings.gradle.kts").appendText(
            """

                tagline {
                    versioning {
                        branches {
                            all { tagLookup = pl.allegro.tech.build.extension.TagLookup.HIGHEST_REACHABLE }
                        }
                    }
                    releasing {
                        annotation {
                            message { pos, ver, prev -> "Reachable CI ${'$'}ver from ${'$'}{prev ?: "none"} at ${'$'}{pos.shortRevision}" }
                        }
                    }
                }
            """.trimIndent(),
        )
        val server = FakeProviderServer { request ->
            when (request.method) {
                "POST" -> FakeProviderServer.json(201, """{"tag_name":"v1.2.4"}""")
                else -> FakeProviderServer.status(500, "Reachable lookup must read tags locally")
            }
        }
        try {
            val head = Git.init().setDirectory(project).setInitialBranch("main").call().use { git ->
                commit(git, "Reachable base")
                git.tag().setName("xyz-1.2.3").setAnnotated(false).setSigned(false).call()
                git.checkout().setCreateBranch(true).setName("unmerged").call()
                commit(git, "Unreachable higher tag")
                git.tag().setName("xyz-9.0.0").setAnnotated(false).setSigned(false).call()
                git.checkout().setName("main").call()
                commit(git, "Release candidate on main")
                val mainHead = git.repository.resolve("HEAD").name
                git.checkout().setName(mainHead).call() // detached CI checkout
                mainHead
            }
            val env = github(project, "push", "main") + mapOf(
                "GITHUB_SHA" to head,
                "GITHUB_TOKEN" to "gh-reachable-token",
                "GITHUB_API_URL" to server.url,
            )
            val result = runner(project, env, "release", "versionDetails", "-Ptagline.oldPrefix=xyz-").build()
            assertTrue(result.output.contains("Created GitHub release v1.2.4"), result.output)
            assertEquals("1.2.4", details(project).getProperty("currentVersion"))
            assertEquals(0, server.requests.count { it.method == "GET" }, "Tag read must delegate locally")
            val post = server.requests.single { it.method == "POST" }
            val payload = mapper.readTree(post.body?.utf8().orEmpty())
            assertEquals("v1.2.4", payload.path("tag_name").asString())
            assertEquals(head, payload.path("target_commitish").asString())
            assertEquals("Reachable CI 1.2.4 from 1.2.3 at ${head.take(7)}", payload.path("body").asString())
        } finally {
            server.close()
            project.deleteRecursively()
        }
    }

    @Test
    fun `GIT release migrates legacy and bare prefixes across all TagLookup strategies and resolves without oldPrefix afterwards`() {
        verifyLocalPrefixMigrationEndToEnd(Backend.GIT)
    }

    @Test
    fun `JGIT release migrates legacy and bare prefixes across all TagLookup strategies and resolves without oldPrefix afterwards`() {
        verifyLocalPrefixMigrationEndToEnd(Backend.JGIT)
    }

    @Test
    fun `forceVersion dryRun and localOnly CLI flags work end to end for prereleases manual bumps and exact tag promotion`() {
        val mapper = JsonMapper()
        val ciProject = example("single-module")
        File(ciProject, "settings.gradle.kts").appendText(
            """

                tagline {
                    releasing {
                        annotation {
                            message { pos, ver, prev -> "Forced ${'$'}ver from ${'$'}{prev ?: "none"} onTag=${'$'}{pos.onTag}" }
                        }
                    }
                }
            """.trimIndent(),
        )
        val remoteTags = CopyOnWriteArrayList<Pair<String, String>>()
        val server = FakeProviderServer { request ->
            when (request.method) {
                "GET" -> {
                    val body = remoteTags.joinToString(",", prefix = "[", postfix = "]") { (tag, sha) ->
                        """{"name":"$tag","commit":{"sha":"$sha"}}"""
                    }
                    FakeProviderServer.json(body)
                }
                "POST" -> {
                    val json = mapper.readTree(request.body?.utf8().orEmpty())
                    val tag = json.path("tag_name").asString()
                    val sha = json.path("target_commitish").asString()
                    remoteTags.add(tag to sha)
                    FakeProviderServer.json(201, """{"tag_name":"$tag"}""")
                }
                else -> FakeProviderServer.status(405)
            }
        }
        try {
            val firstEnv = github(ciProject, "push", "main") + mapOf(
                "GITHUB_SHA" to revision,
                "GITHUB_TOKEN" to "gh-force-token",
                "GITHUB_API_URL" to server.url,
            )

            // 1. Invalid CLI flag values fail fast before any API POST
            val badDryRun = runner(ciProject, firstEnv, "release", "-Ptagline.dryRun=yes").buildAndFail()
            assertTrue(badDryRun.output.contains("tagline.dryRun"), badDryRun.output)
            val badLocalOnly = runner(ciProject, firstEnv, "release", "-Ptagline.localOnly=1").buildAndFail()
            assertTrue(badLocalOnly.output.contains("tagline.localOnly"), badLocalOnly.output)
            val badForce = runner(ciProject, firstEnv, "release", "-Ptagline.forceVersion=v2.0.0").buildAndFail()
            assertTrue(badForce.output.contains("tagline.forceVersion"), badForce.output)
            assertEquals(0, server.requests.count { it.method == "POST" })

            // 2. -Ptagline.dryRun=true logs planned prerelease; -Ptagline.dryRun=false -Ptagline.localOnly=false publishes v2.0.0-rc.1
            val dryRunTrue = runner(ciProject, firstEnv, "release", "-Ptagline.forceVersion=2.0.0-rc.1", "-Ptagline.dryRun=true").build()
            assertTrue(dryRunTrue.output.contains("[dry-run] Would create GitHub release v2.0.0-rc.1"), dryRunTrue.output)
            assertEquals(0, server.requests.count { it.method == "POST" })

            runner(
                ciProject,
                firstEnv,
                "release",
                "generatePomFileForLibraryPublication",
                "-Ptagline.forceVersion=2.0.0-rc.1",
                "-Ptagline.dryRun=false",
                "-Ptagline.localOnly=false",
            ).build()
            assertPublication(ciProject, "2.0.0-rc.1")
            val rcPayload = mapper.readTree(server.requests.filter { it.method == "POST" }.last().body?.utf8().orEmpty())
            assertEquals("v2.0.0-rc.1", rcPayload.path("tag_name").asString())
            assertEquals(true, rcPayload.path("prerelease").asBoolean())
            assertEquals("Forced 2.0.0-rc.1 from none onTag=false", rcPayload.path("body").asString())

            // 3. Promoting the exact same rc.1-tagged commit to 2.0.0 publishes prerelease=false with previousVersion=2.0.0-rc.1
            runner(ciProject, firstEnv, "release", "generatePomFileForLibraryPublication", "-Ptagline.forceVersion=2.0.0").build()
            assertPublication(ciProject, "2.0.0")
            val gaPayload = mapper.readTree(server.requests.filter { it.method == "POST" }.last().body?.utf8().orEmpty())
            assertEquals("v2.0.0", gaPayload.path("tag_name").asString())
            assertEquals(revision, gaPayload.path("target_commitish").asString())
            assertEquals(false, gaPayload.path("prerelease").asBoolean())
            assertEquals("Forced 2.0.0 from 2.0.0-rc.1 onTag=true", gaPayload.path("body").asString())

            // 4. Manual major bump on next untagged commit publishes v3.0.0 with previousVersion=2.0.0
            val secondEnv = firstEnv + ("GITHUB_SHA" to "b".repeat(40))
            runner(ciProject, secondEnv, "release", "generatePomFileForLibraryPublication", "-Ptagline.forceVersion=3.0.0").build()
            assertPublication(ciProject, "3.0.0")
            val majorPayload = mapper.readTree(server.requests.filter { it.method == "POST" }.last().body?.utf8().orEmpty())
            assertEquals("v3.0.0", majorPayload.path("tag_name").asString())
            assertEquals(false, majorPayload.path("prerelease").asBoolean())
            assertEquals("Forced 3.0.0 from 2.0.0 onTag=false", majorPayload.path("body").asString())
        } finally {
            server.close()
            ciProject.deleteRecursively()
        }

        // 5. Local GIT and JGIT: offline localOnly dryRun, offline localOnly rc.1 creation, and exact-tag promotion push to origin
        for (backend in listOf(Backend.GIT, Backend.JGIT)) {
            withLocalReleaseFixture(backend) { fixture ->
                val dryLocal = runner(
                    fixture.project,
                    emptyMap(),
                    "release",
                    "--offline",
                    "-Ptagline.localOnly=true",
                    "-Ptagline.dryRun=true",
                    "-Ptagline.forceVersion=2.0.0-rc.1",
                ).build()
                assertTrue(dryLocal.output.contains("[dry-run] Would create local Git tag v2.0.0-rc.1"), "${backend.name}: ${dryLocal.output}")
                assertFalse(hasTag(fixture.project, "v2.0.0-rc.1"), backend.name)

                val rcLocal = runner(
                    fixture.project,
                    emptyMap(),
                    "release",
                    "--offline",
                    "-Ptagline.localOnly=true",
                    "-Ptagline.forceVersion=2.0.0-rc.1",
                ).build()
                assertTrue(rcLocal.output.contains("Created local Git tag v2.0.0-rc.1"), "${backend.name}: ${rcLocal.output}")
                assertTrue(hasTag(fixture.project, "v2.0.0-rc.1"), backend.name)
                assertFalse(hasTag(fixture.origin, "v2.0.0-rc.1"), backend.name)

                val promoted = runner(
                    fixture.project,
                    emptyMap(),
                    "release",
                    "generatePomFileForLibraryPublication",
                    "-Ptagline.localOnly=false",
                    "-Ptagline.forceVersion=2.0.0",
                ).build()
                assertTrue(promoted.output.contains("Created and pushed Git tag v2.0.0"), "${backend.name}: ${promoted.output}")
                assertPublication(fixture.project, "2.0.0")
                Git.open(fixture.origin).use { remote ->
                    val ref = assertNotNull(remote.repository.findRef("refs/tags/v2.0.0"), backend.name)
                    val tag = RevWalk(remote.repository).use { it.parseTag(ref.objectId) }
                    assertEquals("Release 2.0.0 from 2.0.0-rc.1 at ${fixture.revision.take(7)}", tag.fullMessage, backend.name)
                    assertEquals(fixture.revision, remote.repository.refDatabase.peel(ref).peeledObjectId?.name, backend.name)
                }
            }
        }
    }

    private fun verifyLocalPrefixMigrationEndToEnd(backend: Backend) {
        val project = example("single-module")
        val origin = File(project.parentFile, "${project.name}-origin.git")
        val settingsFile = File(project, "settings.gradle.kts")
        val baseSettings = settingsFile.readText()

        fun configureStrategy(strategy: TagLookup) {
            settingsFile.writeText(
                baseSettings + """

                    tagline {
                        backend = pl.allegro.tech.build.extension.Backend.${backend.name}
                        git { email = "release@example.com" }
                        versioning {
                            branches {
                                all { tagLookup = pl.allegro.tech.build.extension.TagLookup.${strategy.name} }
                                named("main") { release = true }
                            }
                        }
                        releasing {
                            annotation {
                                message { pos, ver, prev -> "Migrated ${'$'}ver from ${'$'}{prev ?: "none"} at ${'$'}{pos.shortRevision}" }
                            }
                        }
                    }
                """.trimIndent(),
            )
        }

        Git.init().setBare(true).setInitialBranch("main").setDirectory(origin).call().close()
        val local = Git.init().setDirectory(project).setInitialBranch("main").call()
        try {
            local.repository.config.apply {
                setString("user", null, "name", "Release Test")
                setString("user", null, "email", "release@example.com")
                save()
            }
            // Commit 1 on main: xyz-2.0.0; unmerged branch from Commit 1: xyz-9.0.0; Commit 2 on main: bare 1.5.0
            commit(local, "Commit 1 with xyz-2.0.0")
            local.tag().setName("xyz-2.0.0").setAnnotated(false).setSigned(false).call()
            local.checkout().setCreateBranch(true).setName("unmerged").call()
            commit(local, "Unmerged commit with xyz-9.0.0")
            local.tag().setName("xyz-9.0.0").setAnnotated(false).setSigned(false).call()
            local.checkout().setName("main").call()
            commit(local, "Commit 2 with bare 1.5.0")
            local.tag().setName("1.5.0").setAnnotated(false).setSigned(false).call()
            commit(local, "Commit 3 release candidate for NEAREST_REACHABLE")
            val revNearest = local.repository.resolve("HEAD").name

            local.remoteAdd().setName("origin").setUri(URIish(origin.toURI().toString())).call()
            local.push()
                .setRemote("origin")
                .setRefSpecs(RefSpec("refs/heads/*:refs/heads/*"), RefSpec("refs/tags/*:refs/tags/*"))
                .call()

            // 1. NEAREST_REACHABLE + TAGLINE_OLD_PREFIX="" migrates bare 1.5.0 -> v1.5.1
            configureStrategy(TagLookup.NEAREST_REACHABLE)
            val nearestRelease = runner(project, mapOf("TAGLINE_OLD_PREFIX" to ""), "release").build()
            assertTrue(nearestRelease.output.contains("Created and pushed Git tag v1.5.1"), "${backend.name}: ${nearestRelease.output}")
            Git.open(origin).use { remote ->
                val ref = assertNotNull(remote.repository.findRef("refs/tags/v1.5.1"), backend.name)
                val tag = RevWalk(remote.repository).use { it.parseTag(ref.objectId) }
                assertEquals("Migrated 1.5.1 from 1.5.0 at ${revNearest.take(7)}", tag.fullMessage, backend.name)
            }
            runner(project, emptyMap(), "versionDetails").build()
            assertEquals("1.5.1", details(project).getProperty("currentVersion"), backend.name)
            assertEquals("v1.5.1", details(project).getProperty("releaseTag"), backend.name)

            // 2. HIGHEST_REACHABLE + -Ptagline.oldPrefix=xyz- migrates reachable xyz-2.0.0 -> v2.0.1 (ignoring unmerged xyz-9.0.0)
            commit(local, "Commit 4 release candidate for HIGHEST_REACHABLE")
            val revReachable = local.repository.resolve("HEAD").name
            configureStrategy(TagLookup.HIGHEST_REACHABLE)
            val reachableRelease = runner(project, emptyMap(), "release", "-Ptagline.oldPrefix=xyz-").build()
            assertTrue(reachableRelease.output.contains("Created and pushed Git tag v2.0.1"), "${backend.name}: ${reachableRelease.output}")
            Git.open(origin).use { remote ->
                val ref = assertNotNull(remote.repository.findRef("refs/tags/v2.0.1"), backend.name)
                val tag = RevWalk(remote.repository).use { it.parseTag(ref.objectId) }
                assertEquals("Migrated 2.0.1 from 2.0.0 at ${revReachable.take(7)}", tag.fullMessage, backend.name)
            }
            runner(project, emptyMap(), "versionDetails").build()
            assertEquals("2.0.1", details(project).getProperty("currentVersion"), backend.name)

            // 3. HIGHEST_GLOBAL + TAGLINE_OLD_PREFIX=xyz- migrates global xyz-9.0.0 -> v9.0.1, then next commit works without oldPrefix
            commit(local, "Commit 5 release candidate for HIGHEST_GLOBAL")
            val revGlobal = local.repository.resolve("HEAD").name
            configureStrategy(TagLookup.HIGHEST_GLOBAL)
            val globalRelease = runner(project, mapOf("TAGLINE_OLD_PREFIX" to "xyz-"), "release").build()
            assertTrue(globalRelease.output.contains("Created and pushed Git tag v9.0.1"), "${backend.name}: ${globalRelease.output}")
            Git.open(origin).use { remote ->
                val ref = assertNotNull(remote.repository.findRef("refs/tags/v9.0.1"), backend.name)
                val tag = RevWalk(remote.repository).use { it.parseTag(ref.objectId) }
                assertEquals("Migrated 9.0.1 from 9.0.0 at ${revGlobal.take(7)}", tag.fullMessage, backend.name)
            }

            commit(local, "Commit 6 post-migration without oldPrefix")
            val revPost = local.repository.resolve("HEAD").name
            val postMigrationRelease = runner(project, emptyMap(), "release").build()
            assertTrue(postMigrationRelease.output.contains("Created and pushed Git tag v9.0.2"), "${backend.name}: ${postMigrationRelease.output}")
            Git.open(origin).use { remote ->
                val ref = assertNotNull(remote.repository.findRef("refs/tags/v9.0.2"), backend.name)
                val tag = RevWalk(remote.repository).use { it.parseTag(ref.objectId) }
                assertEquals("Migrated 9.0.2 from 9.0.1 at ${revPost.take(7)}", tag.fullMessage, backend.name)
            }
        } finally {
            local.close()
            project.deleteRecursively()
            origin.deleteRecursively()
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

    private fun withLocalReleaseFixture(
        backend: Backend,
        requireAheadOfRemote: Boolean = true,
        block: (LocalReleaseFixture) -> Unit,
    ) {
        val project = example("single-module")
        val origin = File(project.parentFile, "${project.name}-origin.git")
        File(project, "settings.gradle.kts").appendText(
            """

                tagline {
                    backend = pl.allegro.tech.build.extension.Backend.${backend.name}
                    git {
                        email = "release@example.com"
                        requireAheadOfRemote = $requireAheadOfRemote
                    }
                    versioning { branches { named("main") { release = true } } }
                    releasing {
                        annotation {
                            message { pos, ver, prev -> "Release ${'$'}ver from ${'$'}{prev ?: "initial"} at ${'$'}{pos.shortRevision}" }
                        }
                    }
                }
            """.trimIndent(),
        )

        Git.init().setBare(true).setInitialBranch("main").setDirectory(origin).call().close()
        val local = Git.init().setDirectory(project).setInitialBranch("main").call()
        try {
            local.repository.config.apply {
                setString("user", null, "name", "Release Test")
                setString("user", null, "email", "release@example.com")
                save()
            }
            commit(local, "Initial fixture commit")
            local.remoteAdd().setName("origin").setUri(URIish(origin.toURI().toString())).call()
            local.push()
                .setRemote("origin")
                .setRefSpecs(RefSpec("refs/heads/main:refs/heads/main"))
                .call()
            val head = local.repository.resolve("HEAD").name

            block(LocalReleaseFixture(project, origin, head))
        } finally {
            local.close()
            project.deleteRecursively()
            origin.deleteRecursively()
        }
    }

    private fun pushRemoteCommit(origin: File, message: String) {
        val work = Files.createTempDirectory("tagline-remote-advance-").toFile()
        try {
            Git.cloneRepository()
                .setURI(origin.toURI().toString())
                .setDirectory(work)
                .call()
                .use { clone ->
                    clone.repository.config.apply {
                        setString("user", null, "name", "Remote Test")
                        setString("user", null, "email", "remote@example.com")
                        save()
                    }
                    commit(clone, message)
                    clone.push().setRemote("origin").call()
                }
        } finally {
            work.deleteRecursively()
        }
    }

    private fun createConflictingPushTarget(project: File): File {
        val target = File(project, "rejecting-push-target.git")
        Git.init().setBare(true).setInitialBranch("main").setDirectory(target).call().close()
        val work = Files.createTempDirectory("tagline-rejecting-push-target-").toFile()
        try {
            Git.init().setDirectory(work).setInitialBranch("main").call().use { seed ->
                seed.repository.config.apply {
                    setString("user", null, "name", "Remote Test")
                    setString("user", null, "email", "remote@example.com")
                    save()
                }
                commit(seed, "Conflicting destination commit")
                seed.tag().setName("v0.1.0").setAnnotated(true).setMessage("Conflicting destination tag")
                    .setTagger(PersonIdent("Remote Test", "remote@example.com")).call()
                seed.push()
                    .setRemote(target.toURI().toString())
                    .setRefSpecs(RefSpec("refs/heads/main:refs/heads/main"), RefSpec("refs/tags/v0.1.0:refs/tags/v0.1.0"))
                    .call()
            }
        } finally {
            work.deleteRecursively()
        }
        return target
    }

    private fun hasTag(repository: File, tagName: String): Boolean =
        Git.open(repository).use { it.repository.findRef("refs/tags/$tagName") != null }

    private fun commit(git: Git, message: String) {
        val identity = PersonIdent("Release Test", "release@example.com")
        git.commit()
            .setAllowEmpty(true)
            .setSign(false)
            .setMessage(message)
            .setAuthor(identity)
            .setCommitter(identity)
            .call()
    }

    private data class LocalReleaseFixture(
        val project: File,
        val origin: File,
        val revision: String,
    )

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
                listOf("GITHUB_", "GITLAB_", "GITEA_", "CI_", "JENKINS_", "TAGLINE_").none(name::startsWith)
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
