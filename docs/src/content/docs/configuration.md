---
title: Configuration Reference
description: Full DSL reference for the tagline block in settings.gradle.kts, including branch policies, lookup strategies, version creators, and backends.
group: Reference
order: 3
---

Configure Tagline inside the `tagline` block in `settings.gradle.kts`:

```kotlin
import pl.allegro.tech.build.extension.Backend
import pl.allegro.tech.build.extension.Increment
import pl.allegro.tech.build.extension.TagLookup
import pl.allegro.tech.build.extension.VersionCreatorType

tagline {
    backend = Backend.AUTO
    initialVersion = "0.1.0"

    versioning {
        defaultBranch = "main"

        branches {
            all {
                tagPrefix = "v"
                increment = Increment.PATCH
                tagLookup = TagLookup.HIGHEST_GLOBAL
                sanitize = true
                versionCreator(VersionCreatorType.VERSION_WITH_BRANCH)
                snapshot {
                    enabled = true
                    suffix = "-SNAPSHOT"
                }
            }

            default {
                versionCreator(VersionCreatorType.VERSION)
                snapshot {
                    enabled = false
                }
            }

            named("maintenance/*") {
                tagPrefix = "maintenance-v"
                tagLookup = TagLookup.HIGHEST_REACHABLE
            }

            named("release/*") {
                tagPrefix = "rv"
            }
        }
    }

    releasing {
        annotation {
            message { position, version, previousVersion ->
                "Released version $version"
            }
        }
    }

    git {
        email = "ci@example.com"
        username = "ci-bot"
        password = System.getenv("GIT_PASSWORD")
        signing = true
        key {
            path = "/path/to/key"
            password = System.getenv("GIT_KEY_PASSWORD")
        }
        requireAheadOfRemote = true
    }

    github {}
    gitlab {}
    gitea {}
}
```

## Top-Level Options

| Property | Type | Default | Description |
| --- | --- | --- | --- |
| `backend` | `Backend` | `Backend.AUTO` | Tag and repository resolution backend: `AUTO`, `GIT`, or `JGIT`. |
| `initialVersion` | `String` | `"0.1.0"` | SemVer version used when no matching tags exist. Can be overridden via `-Ptagline.initialVersion=<semver>`. |
| `versioning.defaultBranch` | `String` | *(auto-detected)* | Explicit default branch name, overriding automatic detection. |

## Branch Policies (`versioning.branches`)

Branch configuration is resolved by layering policies in order, per property:

1. `all` — baseline defaults for every branch (and detached `HEAD` / tag events).
2. `default` — applied on top of `all` when building the default branch.
3. `named("<glob>")` — applied on top in declaration order for every pattern matching the current branch name. Glob patterns support `*` as a wildcard.

Later layers override earlier ones **individually per property**, so a `named` block only needs to set the properties it wants to change.

### Branch Options (`BranchSpec`)

| Property | Type | Default in `all` | Default in `default` | Description |
| --- | --- | --- | --- | --- |
| `tagPrefix` | `String` | `"v"` | *(inherited)* | Required prefix before the SemVer version in tag names. Use `""` for bare SemVer tags. |
| `increment` | `Increment` | `Increment.PATCH` | *(inherited)* | Component incremented from the base tag: `PATCH`, `MINOR`, or `MAJOR`. |
| `tagLookup` | `TagLookup` | `TagLookup.HIGHEST_GLOBAL` | *(inherited)* | Strategy for selecting the historical base tag on untagged commits. |
| `sanitize` | `Boolean` | `true` | *(inherited)* | Replaces characters outside `[A-Za-z0-9._-]` with `-` in the final `currentVersion`. |
| `versionCreator` | `VersionCreator` | `VERSION_WITH_BRANCH` | `VERSION` | Formats the candidate version before appending the snapshot suffix. |
| `snapshot.enabled` | `Boolean` | `true` | `false` | Whether to append `snapshot.suffix` on untagged commits. |
| `snapshot.suffix` | `String` | `"-SNAPSHOT"` | *(inherited)* | Suffix appended when `snapshot.enabled` is `true`. Must be non-blank when enabled. |
| `release` | `Boolean` | `false` | `true` | Whether the `release` task can run on this branch. |

### Default Branch Detection

Tagline determines whether the current branch is the default branch in this order:

1. Explicit `versioning.defaultBranch` if configured.
2. Detected default branch from CI metadata (`repository.default_branch` on GitHub/Gitea, `CI_DEFAULT_BRANCH` on GitLab) or local Git (`refs/remotes/origin/HEAD`).
3. If no default branch can be detected, `main` and `master` are treated as default.
4. Detached `HEAD` (no branch name) is never treated as the default branch.

GitHub and Gitea branch/manual builds require `repository.default_branch` in the event payload (`GITHUB_EVENT_PATH`); if it is missing, Tagline falls back to local Git for metadata and tags.

> **Tag and release events have no branch identity.** They resolve only the `all` policy: the `default` and `named(...)` layers never apply, so a branch-specific `tagPrefix` cannot be inferred from a tag event. The event's tag must match the `all` prefix or the build fails.

## Tag Lookup Strategies (`TagLookup`)

| Strategy | Historical base selection | Local (`GIT` / `JGIT`) | CI API (`GitHub` / `GitLab` / `Gitea`) |
| --- | --- | --- | --- |
| `HIGHEST_GLOBAL` | Highest matching SemVer tag across the entire repository | Supported | Supported |
| `HIGHEST_REACHABLE` | Highest matching SemVer tag among commits reachable from `HEAD` | Supported | Falls back to local Git |
| `NEAREST_REACHABLE` | Nearest matching SemVer tag in `HEAD`'s history (`git describe` semantics) | Supported | Falls back to local Git |

> **Choosing a strategy**: `HIGHEST_GLOBAL` works with shallow CI checkouts because it only needs the tag list from the provider API. However, publishing a newer tag on another branch can affect untagged commits on older branches. For parallel maintenance streams, either use distinct `tagPrefix` values per stream (e.g. `maintenance-v`) or configure a reachable strategy with a full-history checkout.

## Version Creators (`VersionCreator`)

Built-in creators in `pl.allegro.tech.build.extension.VersionCreatorType`:

- `VERSION` — returns the candidate version as-is (e.g. `1.2.4`).
- `VERSION_WITH_BRANCH` — appends `-$branch` when a branch is present (e.g. `1.2.4-feature/foo`), or returns `version` on detached `HEAD`.
- `VERSION_WITH_COMMIT_SHA` — appends `-${position.shortRevision}` (first 7 characters of the commit SHA, e.g. `1.2.4-a1b2c3d`).

You can also provide a custom `VersionCreator` lambda receiving `(version: String, position: Position)`:

```kotlin
versionCreator { version, position ->
    if (position.branch != null) "$version-${position.branch}-${position.shortRevision}" else version
}
```

`Position` exposes:

- `revision: String` — full commit SHA
- `shortRevision: String` — first 7 characters of `revision`
- `branch: String?` — current branch name, or `null` on detached `HEAD` / tag events
- `onTag: Boolean` — whether the commit has an exact matching tag

Custom version creators must return a non-blank string.

## Backends (`Backend`)

| Backend | Behavior |
| --- | --- |
| `Backend.AUTO` *(default)* | Detects CI provider (`Gitea Actions` -> `GitHub Actions` -> `GitLab CI`). Reads tags via CI API (falling back to local `git` CLI, then JGit) and publishes `:release` via the CI provider Release REST API (failing fast on CI/HTTP errors). Outside supported CI—or with `-Ptagline.localOnly`—uses local `git` CLI, then JGit. |
| `Backend.GIT` | Uses the local `git` CLI (falling back to JGit if `git` is not on `PATH`) for both tag lookups and creating/pushing release tags. Never calls CI tag or release APIs. |
| `Backend.JGIT` | Uses pure-JVM JGit directly against `.git` for both tag lookups and creating/pushing release tags. Never calls CI APIs or spawns `git`. |

> **Explicit local backends on CI**: When `backend` is set to `GIT` or `JGIT` inside a CI environment, Tagline still uses valid CI metadata for `revision`, `branch`, and `defaultBranch` (so detached CI checkouts preserve their branch identity and `release` policy), while reading and pushing tags exclusively via the local `.git` repository.

## Releasing Configuration (`releasing`)

The `releasing` block configures the message used for annotated Git tags and CI provider Release descriptions when running `:release`:

```kotlin
releasing {
    annotation {
        message { position, version, previousVersion ->
            "Released version $version"
        }
    }
}
```

| Property | Type | Default | Description |
| --- | --- | --- | --- |
| `releasing.annotation.message` | `AnnotationMessage` | `{ _, version, _ -> "Released version $version" }` | Formats release notes and annotated tag messages using `(position: Position, version: String, previousVersion: String?)`, where `previousVersion` is the prior matching tag's SemVer string (or `null` on the first release). |

## Git Fallback Adapter (`git`)

The `git` block configures identity, authentication, signing, and remote safety checks when `:release` creates and pushes annotated Git tags locally (outside supported CI, when `backend` is `Backend.GIT` or `Backend.JGIT`, or when `-Ptagline.localOnly` is set):

```kotlin
git {
    email = "ci@example.com"
    username = "ci-bot"
    password = System.getenv("GIT_PASSWORD")
    signing = false
    key {
        path = "/path/to/private-key"
        password = System.getenv("GIT_KEY_PASSWORD")
    }
    requireAheadOfRemote = true
}
```

| Property | Type | Default | Description |
| --- | --- | --- | --- |
| `git.email` | `String` | *(unset)* | Tagger email address for annotated tags (falls back to Git `user.email`, `GIT_COMMITTER_EMAIL`, or `GIT_AUTHOR_EMAIL`). |
| `git.username` | `String` | *(unset)* | Username for HTTPS Git authentication (overridable via `-Ptagline.git.auth.username`). |
| `git.password` | `String` | *(unset)* | Password or token for HTTPS Git authentication (overridable via `-Ptagline.git.auth.password`). |
| `git.signing` | `Boolean` | `false` | Signs created tags (`git tag -s`; requires Git CLI). |
| `git.key.path` | `String` | *(unset)* | Path to an SSH deploy key or GPG/SSH signing key file (requires Git CLI). |
| `git.key.password` | `String` | *(unset)* | Passphrase for the configured key or signing program. |
| `git.requireAheadOfRemote` | `Boolean` | `true` | Queries `origin` via `ls-remote` and fails if local `HEAD` is behind or diverged from `refs/heads/<branch>`. |

Before creating a tag locally, Tagline verifies that `.git` exists, local `HEAD` matches the settings-resolved `revision`, and `<tagPrefix><nextVersion>` does not already exist locally or on `origin` (tags are never force-pushed). If pushing `refs/tags/<tag>` to `origin` fails, the newly created local tag is automatically rolled back (deleted).

### `GIT` vs `JGIT` Capabilities

| Capability | Git CLI (`Backend.GIT` / `AUTO` with `git`) | JGit (`Backend.JGIT` / `AUTO` without `git`) |
| --- | --- | --- |
| Annotated tags, `git.email`, `requireAheadOfRemote`, push rollback | Supported | Supported |
| HTTPS authentication (`git.username`/`git.password`, `-Ptagline.git.auth.*`) | Supported (via `GIT_ASKPASS`) | Supported |
| Tag signing (`git.signing = true`) | Supported (GPG & SSH) | Fails fast with capability error |
| Custom key file (`git.key.path`) | Supported (with optional `git.key.password`) | Fails fast with capability error |
| SSH `origin` remotes (`git@...`, `ssh://...`) | Supported | Fails fast with capability error |

## Provider Blocks (`github`, `gitlab`, `gitea`)

Top-level `github {}`, `gitlab {}`, and `gitea {}` blocks are reserved zero-config blocks in `settings.gradle.kts`. Provider releases work out of the box using CI environment tokens and `releasing.annotation.message`.
