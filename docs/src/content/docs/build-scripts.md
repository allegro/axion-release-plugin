---
title: Build Scripts & Tasks
description: Access resolved version metadata in Gradle build scripts, write configuration-cache safe tasks, and use CLI flags.
group: Guide
order: 4
---

## Automatic `project.version`

Tagline sets `project.version = versionInfo.currentVersion` on the root project and every subproject before their build scripts run. Standard plugins like `maven-publish` automatically pick up the resolved version without extra wiring.

All projects in a multi-module build share the same resolved version. Setting `version = ...` explicitly in a subproject build script overrides `project.version` as usual without modifying Tagline's `versionInfo`.

## Reading `tagline` in `build.gradle.kts`

Every project receives a read-only `ProjectTaglineExtension` named `tagline`:

```kotlin
// In root build.gradle.kts (accessor generated or via extensions.getByType):
val current: String = tagline.currentVersion
val next: com.github.zafarkhaja.semver.Version = tagline.nextVersion
val info: pl.allegro.tech.build.VersionInfo = tagline.versionInfo
```

In subprojects where Gradle does not generate a Kotlin DSL accessor for settings-added extensions, retrieve it with `extensions.getByType`:

```kotlin
import pl.allegro.tech.build.extension.ProjectTaglineExtension

val tagline = extensions.getByType<ProjectTaglineExtension>()
```

## `VersionInfo` Properties

| Property | Type | Description |
| --- | --- | --- |
| `currentVersion` | `String` | Final Gradle build version (including any decoration, snapshot suffix, and sanitization). |
| `nextVersion` | `Version` | Undecorated candidate release SemVer (`com.github.zafarkhaja.semver.Version`). On an exact tag, this is the next configured increment; on an untagged commit, it is the candidate underlying the current version. |
| `baseVersion` | `Version` | Exact tag version, historical base tag version, or initial version used as the calculation base. |
| `releaseTag` | `String?` | Exact matching tag name on the built commit, or `null` for untagged commits. |
| `revision` | `String` | Commit SHA of the built source. |
| `branch` | `String?` | Branch name, or `null` on tag events / detached `HEAD`. |
| `snapshot` | `Boolean` | `true` if the snapshot suffix was applied. |

`Version` is `com.github.zafarkhaja.semver.Version` (exposed as a public `api` dependency), so you can inspect components directly (e.g. `tagline.nextVersion.majorVersion()`) or convert with `.toString()`.

> `tagline.versionInfo`, `currentVersion`, and `nextVersion` are available only after settings evaluation resolves the version (i.e. from project build scripts), not inside the `tagline { ... }` block that defines the rules. The version is read-only once resolved. The resolved version is trusted to describe the checked-out source: building a different revision than the CI event reports is unsupported.

## Configuration-Cache Safe Custom Tasks

Capture values from `tagline` as task inputs during configuration rather than referencing `project` or `tagline` inside task execution actions:

```kotlin
tasks.register<WriteProperties>("versionDetails") {
    destinationFile = layout.buildDirectory.file("version.properties")
    property("currentVersion", tagline.currentVersion)
    property("nextVersion", tagline.nextVersion.toString())
    property("baseVersion", tagline.versionInfo.baseVersion.toString())
    property("releaseTag", tagline.versionInfo.releaseTag ?: "")
    property("revision", tagline.versionInfo.revision)
    property("branch", tagline.versionInfo.branch ?: "")
    property("snapshot", tagline.versionInfo.snapshot)
}
```

## Tasks

| Task | Description |
| --- | --- |
| `:currentVersion` | Registered on the root project (group `versioning`). Prints `currentVersion` to stdout. Use `./gradlew -q currentVersion` for scriptable output. |
| `:release` | Registered on the root project (group `versioning`). Creates and pushes the release tag for `nextVersion` on branches where `release = true`. |

### Hooking Into `release`

Instead of custom plugin-specific hook DSLs, Tagline integrates with Gradle's native task graph (`dependsOn` / `finalizedBy`):

```kotlin
tasks {
    named("release") {
        dependsOn("generateChangelog")
        finalizedBy("publish") // or any other follow-up task
    }

    register("generateChangelog") {
        val current = tagline.currentVersion
        val next = tagline.nextVersion.toString()
        doLast {
            logger.lifecycle("Generating changelog for $current -> $next")
        }
    }
}
```

## Command-Line Properties & Environment Variables

| Flag / Env Var | Example | Description |
| --- | --- | --- |
| `-Ptagline.initialVersion=<semver>` | `-Ptagline.initialVersion=0.0.1` | Overrides `initialVersion` from the DSL. Must be valid SemVer (validated even when tags exist). |
| `-Ptagline.oldPrefix=<prefix>` / `TAGLINE_OLD_PREFIX` | `-Ptagline.oldPrefix=v` | Legacy tag prefix to read during prefix migrations. |
| `-Ptagline.forceVersion=<semver>` | `-Ptagline.forceVersion=1.0.0-beta.1` | Forces a specific release version (e.g. prereleases or manual major bumps). |
| `-Ptagline.dryRun` | `-Ptagline.dryRun` | Simulates a release without creating or pushing tags. |
| `-Ptagline.localOnly` | `-Ptagline.localOnly` | Creates the release tag locally without pushing to the remote. |
| `-Ptagline.git.auth.username` / `-Ptagline.git.auth.password` | `-Ptagline.git.auth.username=bot` | Overrides Git credentials for release operations from the command line. |
