# API reference

## Apply the plugin

Apply `pl.allegro.tech.build.tagline` in `settings.gradle.kts`. Requirements are Gradle 8+ and Java 21+.

## Settings DSL

Configure the `tagline` block in `settings.gradle.kts`:

```kotlin
import pl.allegro.tech.build.extension.Increment
import pl.allegro.tech.build.extension.TagLookup
import pl.allegro.tech.build.extension.VersionCreatorType

tagline {
    backend = pl.allegro.tech.build.extension.Backend.AUTO
    initialVersion = "0.1.0"

    versioning {
        branches {
            all {
                tagPrefix = "v"
                increment = Increment.PATCH
                tagLookup = TagLookup.HIGHEST_GLOBAL
                versionCreator(VersionCreatorType.VERSION_WITH_BRANCH)
                snapshot {
                    enabled = true
                    suffix = "-SNAPSHOT"
                }
            }
            default {
                versionCreator(VersionCreatorType.VERSION)
                snapshot { enabled = false }
            }
            named("release/*") {
                tagPrefix = "release-v"
            }
        }
    }
}
```

The snippet restates defaults to show the DSL shape; ordinary setups should omit the `tagline` block. Policies apply per property in order: `all`, then `default` on the default branch, then matching `named` patterns in declaration order. `named` patterns support `*`.

### Top-level settings

| Setting | Default | Purpose |
| --- | --- | --- |
| `backend` | `Backend.AUTO` | Select `AUTO`, `GIT`, or `JGIT` tag/repository resolution. |
| `initialVersion` | `0.1.0` | Base when no matching tag exists; override with `-Ptagline.initialVersion=<semver>`. |
| `versioning.defaultBranch` | Auto-detected | Explicitly set the default branch name. |

### Branch settings

| Setting | Default for `all` | Purpose |
| --- | --- | --- |
| `tagPrefix` | `v` | Prefix required on matching SemVer tags; use an empty string for bare SemVer tags. |
| `increment` | `PATCH` | Increment `PATCH`, `MINOR`, or `MAJOR` from a historical base tag. |
| `tagLookup` | `HIGHEST_GLOBAL` | Select `HIGHEST_GLOBAL`, `HIGHEST_REACHABLE`, or `NEAREST_REACHABLE` as the base tag. |
| `versionCreator` | `VERSION_WITH_BRANCH` | Format untagged candidate versions; `VERSION`, `VERSION_WITH_BRANCH`, and `VERSION_WITH_COMMIT_SHA` are built in. |
| `snapshot.enabled` | `true` | Append the snapshot suffix on untagged commits; default branch sets this to `false`. |
| `snapshot.suffix` | `-SNAPSHOT` | Suffix used when snapshots are enabled. |
| `sanitize` | `true` | Replace unsupported characters in the final version with `-`. |
| `release` | `false` | Allow the `release` task; enabled by default on the default branch. |

## Resolved version in project build scripts

Tagline sets `project.version` for the root and subprojects. Each project also receives a read-only `tagline` extension:

| Property | Type | Meaning |
| --- | --- | --- |
| `currentVersion` | `String` | Final Gradle version, including decoration, snapshot suffix, and sanitization. |
| `nextVersion` | `com.github.zafarkhaja.semver.Version` | Candidate release version. |
| `versionInfo.baseVersion` | `Version` | Tag, historical base tag, or initial version used for calculation. |
| `versionInfo.releaseTag` | `String?` | Matching tag on the current commit, otherwise `null`. |
| `versionInfo.revision` | `String` | Commit SHA. |
| `versionInfo.branch` | `String?` | Branch name, or `null` for tag events/detached `HEAD`. |
| `versionInfo.snapshot` | `Boolean` | Whether the snapshot suffix was added. |

These values are available in project build scripts after settings evaluation, not inside the `tagline` settings block. The root project registers `currentVersion`; run `./gradlew -q currentVersion` for scriptable output.

## Release controls

The root project registers a `release` task. It creates and pushes a tag only on branches whose `release` policy is enabled. Useful command-line properties include:

- `-Ptagline.dryRun`: simulate a release without creating or pushing a tag.
- `-Ptagline.localOnly`: create the tag locally without pushing.
- `-Ptagline.forceVersion=<semver>`: choose a specific release version.
- `-Ptagline.git.auth.username=<user>` and `-Ptagline.git.auth.password=<password>`: override Git credentials.
- `-Ptagline.oldPrefix=<prefix>` or `TAGLINE_OLD_PREFIX`: read tags with a legacy prefix during migration.

Release behavior and tag creation are side effects: preserve existing release policy unless the user explicitly requests a change.