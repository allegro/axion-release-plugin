# Examples

## Default setup

Add the plugin to `settings.gradle.kts` and keep the defaults:

```kotlin
plugins {
    id("pl.allegro.tech.build.tagline") version "2.0.0"
}
```

Check the result with:

```sh
./gradlew -q currentVersion
```

By default, an exact matching tag such as `v1.2.3` resolves to `1.2.3`. On an untagged commit with that tag available, the candidate is `1.2.4`; feature branches add the branch name and `-SNAPSHOT`, while the default branch does not.

## Customize a branch policy

Only add settings that the project needs. For example, use a different tag prefix for maintenance branches:

```kotlin
import pl.allegro.tech.build.extension.TagLookup

tagline {
    versioning {
        branches {
            named("maintenance/*") {
                tagPrefix = "maintenance-v"
                tagLookup = TagLookup.HIGHEST_REACHABLE
            }
        }
    }
}
```

Branch rules layer over `all`, then `default`, then matching `named` rules. See the API reference before changing version or release behavior.

## Read the version from a build script

In a root `build.gradle.kts`, use the `tagline` extension:

```kotlin
val current = tagline.currentVersion
val next = tagline.nextVersion.toString()
```

For subprojects without a generated Kotlin DSL accessor:

```kotlin
import pl.allegro.tech.build.extension.ProjectTaglineExtension

val tagline = extensions.getByType<ProjectTaglineExtension>()
val current = tagline.currentVersion
```

Capture values during configuration when wiring custom tasks; do not read `project` or the extension from inside task execution actions. Tagline sets the same version on the root project and all subprojects by default.

## Wire `:release` and CI workflows

Hook tasks into `:release` using Gradle's task graph:

```kotlin
tasks.named("release") {
    dependsOn("check")
    finalizedBy("publish")
}
```

On GitHub Actions under `Backend.AUTO`, grant `contents: write` (`GITHUB_TOKEN` works for single-workflow `./gradlew release publish`; use a PAT or GitHub App token in `GH_TOKEN` if the new tag/release must trigger downstream workflows):

```yaml
permissions:
  contents: write

steps:
  - uses: actions/checkout@v4
  - name: Release and publish
    env:
      GITHUB_TOKEN: ${{ secrets.GITHUB_TOKEN }}
    run: ./gradlew release publish
```

Migrate from legacy prefixes (e.g. `xyz-1.2.3` -> `v1.2.4` or bare `1.2.3` -> `v1.2.4`) without retagging old commits:

```sh
./gradlew release -Ptagline.oldPrefix=xyz-
./gradlew release -Ptagline.oldPrefix=
```

## Verify the examples in this repository

From the repository root, the included examples can be run with:

```sh
./gradlew -p examples/single-module currentVersion versionDetails generatePomFileForLibraryPublication
./gradlew -p examples/multi-module currentVersion versionDetails :library:versionDetails :library:generatePomFileForLibraryPublication
```