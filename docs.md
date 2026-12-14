# Tagline Gradle Plugin

Tagline (`pl.allegro.tech.build.tagline`) is a Gradle settings plugin that
resolves semantic versions from Git tags.

It is designed for modern Gradle builds and CI pipelines:

- **Settings-level resolution**: resolves the version once during settings
  evaluation and assigns `project.version` to every project before its build
  script runs.
- **CI-native**: reads workflow metadata and paginated tag APIs on GitHub
  Actions, GitLab CI, and Gitea Actions—working cleanly even with shallow
  checkouts or no `.git` directory on tag/release events.
- **Local fallback**: falls back automatically to the Git CLI, and then to JGit
  when `git` is unavailable.
- **Configuration-cache friendly**: wraps external repository and API reads in
  Gradle `ValueSource` inputs so cached builds are reused when nothing changes
  and invalidated when commits or tags change.

> **Status**: Read-only version resolution is implemented today. Release
> creation (`release` task, `releasing` / `git` execution, and release CLI flags)
> is part of the target API and marked as *(Planned)* below.

---

## Requirements

- **Gradle**: 9.6.1+ (current baseline)
- **Java**: 21+

---

## Quick Start

Apply the plugin in `settings.gradle.kts`:

```kotlin
plugins {
    id("pl.allegro.tech.build.tagline") version "<version>"
}

rootProject.name = "my-project"
```

With zero configuration, Tagline:

1. Resolves the current version from Git tags (default prefix `v`, initial
   version `0.1.0`).
2. Sets `project.version` on the root project and all subprojects before their
   build scripts are evaluated.
3. Registers the `currentVersion` task on the root project.

Check the resolved version from the command line:

```sh
./gradlew -q currentVersion
```

---

## How Versioning Works

Tagline calculates a build version in four steps:

### 1. Exact tag check

If one or more matching tags point directly at the built commit, **the exact tag
always wins**—overriding historical tags, increment rules, branch decorators,
and snapshot settings.

- On CI tag/release events, the event's tag is used directly without any API or
  Git lookup.
- On CI branch/manual events, exact tags are detected by matching each tag's
  commit SHA against the built revision.
- When multiple matching tags point at the built commit, the highest SemVer tag
  wins (ties broken deterministically by full tag name).
- A matching tag must start with the configured `tagPrefix` (default `v`)
  followed immediately by a valid SemVer version. Unrelated or non-SemVer
  historical tags are ignored. An invalid tag supplied by a CI tag/release event
  fails the build rather than silently falling back.

### 2. Historical base tag lookup (untagged commits)

When the built commit has no exact matching tag, Tagline selects a historical
base tag according to the branch's `tagLookup` strategy (default:
`HIGHEST_GLOBAL`).

- SemVer precedence determines ordering (build metadata is ignored; equal
  versions are ordered by full tag name).
- If no matching tag exists, `initialVersion` (default `0.1.0`) is used
  **without incrementing it**.

### 3. Increment

If a historical base tag was found, Tagline increments its `PATCH` (default),
`MINOR`, or `MAJOR` component and clears any prerelease or build metadata.

> Prerelease tags (e.g. `v2.0.0-rc.1`) are treated as ordinary version tags;
> incrementing `v2.0.0-rc.1` by `PATCH` produces `2.0.1`.

### 4. Decoration, snapshot suffix, and sanitization

For untagged commits:

1. Apply the branch's `versionCreator` (e.g. append `-<branch>` or
   `-<shortSha>`).
2. Append `snapshot.suffix` (default `-SNAPSHOT`) if `snapshot.enabled` is
   `true`.
3. If `sanitize` is `true` (default), replace any character outside
   `[A-Za-z0-9._-]` with `-`.

Uncommitted working-tree changes do not affect the resolved version.

### Resolution Examples (Default Configuration)

| Built source                | Matching tags                                      | `currentVersion`             | `nextVersion` |
|-----------------------------|----------------------------------------------------|------------------------------|---------------|
| Tagged commit on any branch | Exact `v1.2.3` (even if `v9.0.0` exists elsewhere) | `1.2.3`                      | `1.2.4`       |
| Untagged `feature/foo`      | Highest `v1.2.3`                                   | `1.2.4-feature-foo-SNAPSHOT` | `1.2.4`       |
| Untagged default branch     | Highest `v1.2.3`                                   | `1.2.4`                      | `1.2.4`       |
| Untagged default branch     | None                                               | `0.1.0`                      | `0.1.0`       |
| Untagged `feature/foo`      | Highest `v2.0.0-rc.1`                              | `2.0.1-feature-foo-SNAPSHOT` | `2.0.1`       |

---

## Configuration Reference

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

    // Planned: release tag annotation configuration
    releasing {
        annotation {
            message { position, version, previousVersion ->
                "Released version $version"
            }
        }
    }

    // Planned: Git fallback adapter configuration for release operations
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

    // Provider-specific blocks (reserved for upcoming provider options)
    github {}
    gitlab {}
    gitea {}
}
```

### Top-Level Options

| Property                   | Type      | Default           | Description                                                                                                 |
|----------------------------|-----------|-------------------|-------------------------------------------------------------------------------------------------------------|
| `backend`                  | `Backend` | `Backend.AUTO`    | Tag and repository resolution backend: `AUTO`, `GIT`, or `JGIT`.                                            |
| `initialVersion`           | `String`  | `"0.1.0"`         | SemVer version used when no matching tags exist. Can be overridden via `-Ptagline.initialVersion=<semver>`. |
| `versioning.defaultBranch` | `String`  | *(auto-detected)* | Explicit default branch name, overriding automatic detection.                                               |

### Branch Policies (`versioning.branches`)

Branch configuration is resolved by layering policies in order, per property:

1. `all` — baseline defaults for every branch (and detached HEAD / tag events).
2. `default` — applied on top of `all` when building the default branch.
3. `named("<glob>")` — applied on top in declaration order for every pattern
   matching the current branch name. Glob patterns support `*` as a wildcard.

Later layers override earlier ones **individually per property**, so a `named`
block only needs to set the properties it wants to change.

#### Branch Options (`BranchSpec`)

| Property           | Type             | Default in `all`           | Default in `default` | Description                                                                                                   |
|--------------------|------------------|----------------------------|----------------------|---------------------------------------------------------------------------------------------------------------|
| `tagPrefix`        | `String`         | `"v"`                      | *(inherited)*        | Required prefix before the SemVer version in tag names. Use `""` for bare SemVer tags.                        |
| `increment`        | `Increment`      | `Increment.PATCH`          | *(inherited)*        | Component incremented from the base tag: `PATCH`, `MINOR`, or `MAJOR`.                                        |
| `tagLookup`        | `TagLookup`      | `TagLookup.HIGHEST_GLOBAL` | *(inherited)*        | Strategy for selecting the historical base tag on untagged commits.                                           |
| `sanitize`         | `Boolean`        | `true`                     | *(inherited)*        | Replaces characters outside `[A-Za-z0-9._-]` with `-` in the final `currentVersion`.                          |
| `versionCreator`   | `VersionCreator` | `VERSION_WITH_BRANCH`      | `VERSION`            | Formats the candidate version before appending the snapshot suffix.                                           |
| `snapshot.enabled` | `Boolean`        | `true`                     | `false`              | Whether to append `snapshot.suffix` on untagged commits.                                                      |
| `snapshot.suffix`  | `String`         | `"-SNAPSHOT"`              | *(inherited)*        | Suffix appended when `snapshot.enabled` is `true`. Must be non-blank when enabled.                            |
| `release`          | `Boolean`        | `false`                    | `true`               | Whether the `release` task is allowed to create releases from this branch *(used by planned `release` task)*. |

#### Default Branch Detection

Tagline determines whether the current branch is the default branch in this
order:

1. Explicit `versioning.defaultBranch` if configured.
2. Detected default branch from CI metadata (`repository.default_branch` on
   GitHub/Gitea, `CI_DEFAULT_BRANCH` on GitLab) or local Git
   (`refs/remotes/origin/HEAD`).
3. If no default branch can be detected, `main` and `master` are treated as
   default.
4. Detached `HEAD` (no branch name) is never treated as the default branch.

GitHub and Gitea branch/manual builds require `repository.default_branch` in
the event payload (`GITHUB_EVENT_PATH`); if it is missing, Tagline falls back
to local Git for metadata and tags.

**Tag and release events have no branch identity.** They resolve only the `all`
policy: the `default` and `named(...)` layers never apply, so a branch-specific
`tagPrefix` cannot be inferred from a tag event. The event's tag must match the
`all` prefix or the build fails.

### Tag Lookup Strategies (`TagLookup`)

| Strategy            | Historical base selection                                                  | Local (`GIT` / `JGIT`) | CI API (`GitHub` / `GitLab` / `Gitea`) |
|---------------------|----------------------------------------------------------------------------|------------------------|----------------------------------------|
| `HIGHEST_GLOBAL`    | Highest matching SemVer tag across the entire repository                   | Supported              | Supported                              |
| `HIGHEST_REACHABLE` | Highest matching SemVer tag among commits reachable from `HEAD`            | Supported              | Falls back to local Git                |
| `NEAREST_REACHABLE` | Nearest matching SemVer tag in `HEAD`'s history (`git describe` semantics) | Supported              | Falls back to local Git                |

> **Choosing a strategy**: `HIGHEST_GLOBAL` works with shallow CI checkouts
> because it only needs the tag list from the provider API. However, publishing a
> newer tag on another branch can affect untagged commits on older branches. For
> parallel maintenance streams, either use distinct `tagPrefix` values per stream
> (e.g. `maintenance-v`) or configure a reachable strategy with a full-history
> checkout.

### Version Creators (`VersionCreator`)

Built-in creators in `pl.allegro.tech.build.extension.VersionCreatorType`:

- `VERSION` — returns the candidate version as-is (e.g. `1.2.4`).
- `VERSION_WITH_BRANCH` — appends `-$branch` when a branch is present (e.g.
  `1.2.4-feature/foo`), or returns `version` on detached `HEAD`.
- `VERSION_WITH_COMMIT_SHA` — appends `-${position.shortRevision}` (first 7
  characters of the commit SHA, e.g. `1.2.4-a1b2c3d`).

You can also provide a custom `VersionCreator` lambda receiving
`(version: String, position: Position)`:

```kotlin
versionCreator { version, position ->
    if (position.branch != null) "$version-${position.branch}-${position.shortRevision}" else version
}
```

`Position` exposes:

- `revision: String` — full commit SHA
- `shortRevision: String` — first 7 characters of `revision`
- `branch: String?` — current branch name, or `null` on detached `HEAD` / tag
  events
- `onTag: Boolean` — whether the commit has an exact matching tag

Custom version creators must return a non-blank string.

### Backends (`Backend`)

| Backend                    | Behavior                                                                                                                                      |
|----------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------|
| `Backend.AUTO` *(default)* | Detects CI provider (Gitea Actions -> GitHub Actions -> GitLab CI). If unavailable or a lookup fails, falls back to local Git CLI, then JGit. |
| `Backend.GIT`              | Reads tags from the local checkout using the `git` CLI (falling back to JGit if `git` is not on `PATH`). Never calls CI tag APIs.             |
| `Backend.JGIT`             | Reads tags directly from the local checkout using JGit. Never calls CI tag APIs or spawns `git`.                                              |

> **Explicit local backends on CI**: When `backend` is set to `GIT` or `JGIT`
> inside a CI environment, Tagline still uses valid CI metadata for `revision`,
> `branch`, and `defaultBranch` (so detached CI checkouts keep their branch
> identity), while reading tags exclusively from the local checkout.

### Releasing Configuration (`releasing`) *(Planned)*

The `releasing` block configures how release tags are created when running the
`release` task:

```kotlin
releasing {
    annotation {
        message { position, version, previousVersion ->
            "Released version $version"
        }
    }
}
```

| Property                       | Type                | Default                                            | Description                                                                                                |
|--------------------------------|---------------------|----------------------------------------------------|------------------------------------------------------------------------------------------------------------|
| `releasing.annotation.message` | `AnnotationMessage` | `{ _, version, _ -> "Released version $version" }` | Formats the annotated tag message using `(position: Position, version: String, previousVersion: String?)`. |

### Git Fallback Adapter (`git`) *(Planned)*

The `git` block configures authentication, signing, and safety checks when
pushing release tags through Git:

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

| Property                   | Type      | Default   | Description                                                                   |
|----------------------------|-----------|-----------|-------------------------------------------------------------------------------|
| `git.email`                | `String`  | *(unset)* | Committer/tagger email address for created tags.                              |
| `git.username`             | `String`  | *(unset)* | Username for HTTPS Git authentication.                                        |
| `git.password`             | `String`  | *(unset)* | Password or token for HTTPS Git authentication.                               |
| `git.signing`              | `Boolean` | `false`   | Enables signing for created tags.                                             |
| `git.key.path`             | `String`  | *(unset)* | Path to SSH/signing key file.                                                 |
| `git.key.password`         | `String`  | *(unset)* | Passphrase for the key file.                                                  |
| `git.requireAheadOfRemote` | `Boolean` | `true`    | Prevents releasing if the local branch is behind or diverged from the remote. |

### Provider Blocks (`github`, `gitlab`, `gitea`) *(Planned)*

Top-level `github {}`, `gitlab {}`, and `gitea {}` blocks are present in the DSL
and reserved for provider-specific release and API configuration.

---

## Using Version Information in Build Scripts

### Automatic `project.version`

Tagline sets `project.version = versionInfo.currentVersion` on the root project
and every subproject before their build scripts run. Standard plugins like
`maven-publish` automatically pick up the resolved version without extra wiring.

All projects in a multi-module build share the same resolved version. Setting
`version = ...` explicitly in a subproject build script overrides
`project.version` as usual without modifying Tagline's `versionInfo`.

### Reading `tagline` in `build.gradle.kts`

Every project receives a read-only `ProjectTaglineExtension` named `tagline`:

```kotlin
// In root build.gradle.kts (accessor generated or via extensions.getByType):
val current: String = tagline.currentVersion
val next: com.github.zafarkhaja.semver.Version = tagline.nextVersion
val info: pl.allegro.tech.build.VersionInfo = tagline.versionInfo
```

In subprojects where Gradle does not generate a Kotlin DSL accessor for
settings-added extensions, retrieve it with `extensions.getByType`:

```kotlin
import pl.allegro.tech.build.extension.ProjectTaglineExtension

val tagline = extensions.getByType<ProjectTaglineExtension>()
```

### `VersionInfo` Properties

| Property         | Type      | Description                                                                                                                                                                                                       |
|------------------|-----------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `currentVersion` | `String`  | Final Gradle build version (including any decoration, snapshot suffix, and sanitization).                                                                                                                         |
| `nextVersion`    | `Version` | Undecorated candidate release SemVer (`com.github.zafarkhaja.semver.Version`). On an exact tag, this is the next configured increment; on an untagged commit, it is the candidate underlying the current version. |
| `baseVersion`    | `Version` | Exact tag version, historical base tag version, or initial version used as the calculation base.                                                                                                                  |
| `releaseTag`     | `String?` | Exact matching tag name on the built commit, or `null` for untagged commits.                                                                                                                                      |
| `revision`       | `String`  | Commit SHA of the built source.                                                                                                                                                                                   |
| `branch`         | `String?` | Branch name, or `null` on tag events / detached `HEAD`.                                                                                                                                                           |
| `snapshot`       | `Boolean` | `true` if the snapshot suffix was applied.                                                                                                                                                                        |

`Version` is `com.github.zafarkhaja.semver.Version` (exposed as a public `api`
dependency), so you can inspect components directly (e.g.
`tagline.nextVersion.majorVersion()`) or convert with `.toString()`.

`tagline.versionInfo`, `currentVersion` and `nextVersion` are available only
after settings evaluation resolves the version (i.e. from project build
scripts), not inside the `tagline { ... }` block that defines the rules. The
version is read-only once resolved. The resolved version is trusted to describe
the checked-out source: building a different revision than the CI event
reports is unsupported.

### Configuration-Cache Safe Custom Tasks

Capture values from `tagline` as task inputs during configuration rather than
referencing `project` or `tagline` inside task execution actions:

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

### Tasks

| Task              | Status      | Description                                                                                                                                      |
|-------------------|-------------|--------------------------------------------------------------------------------------------------------------------------------------------------|
| `:currentVersion` | Implemented | Registered on the root project (group `versioning`). Prints `currentVersion` to stdout. Use `./gradlew -q currentVersion` for scriptable output. |
| `:release`        | *(Planned)* | Creates and pushes the release tag for `nextVersion` on branches where `release = true`.                                                         |

#### Hooking Into `release` *(Planned)*

Instead of custom plugin-specific hook DSLs, Tagline integrates with Gradle's
native task graph (`dependsOn` / `finalizedBy`):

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

### Command-Line Properties & Environment Variables

| Flag / Env Var                                                | Example                               | Status      | Description                                                                                     |
|---------------------------------------------------------------|---------------------------------------|-------------|-------------------------------------------------------------------------------------------------|
| `-Ptagline.initialVersion=<semver>`                           | `-Ptagline.initialVersion=0.0.1`      | Implemented | Overrides `initialVersion` from the DSL. Must be valid SemVer (validated even when tags exist). |
| `-Ptagline.oldPrefix=<prefix>` / `TAGLINE_OLD_PREFIX`         | `-Ptagline.oldPrefix=v`               | *(Planned)* | Legacy tag prefix to read during prefix migrations.                                             |
| `-Ptagline.forceVersion=<semver>`                             | `-Ptagline.forceVersion=1.0.0-beta.1` | *(Planned)* | Forces a specific release version (e.g. prereleases or manual major bumps).                     |
| `-Ptagline.dryRun`                                            | `-Ptagline.dryRun`                    | *(Planned)* | Simulates a release without creating or pushing tags.                                           |
| `-Ptagline.localOnly`                                         | `-Ptagline.localOnly`                 | *(Planned)* | Creates the release tag locally without pushing to the remote.                                  |
| `-Ptagline.git.auth.username` / `-Ptagline.git.auth.password` | `-Ptagline.git.auth.username=bot`     | *(Planned)* | Overrides Git credentials for release operations from the command line.                         |

---

## CI Provider Support

When `backend = Backend.AUTO`, Tagline checks CI markers in order: **Gitea
Actions -> GitHub Actions -> GitLab CI** (Gitea Actions is checked first because
it also sets `GITHUB_ACTIONS=true`).

### GitHub Actions

- **Detection**: `GITHUB_ACTIONS=true`
- **Supported events**:
    - **Tag push** (`GITHUB_EVENT_NAME=push`, `GITHUB_REF_TYPE=tag`): uses
      `GITHUB_REF_NAME` directly. No checkout, token, or API call required.
    - **Published release** (`GITHUB_EVENT_NAME=release`, payload
      `action == "published"`): uses `release.tag_name` from
      `GITHUB_EVENT_PATH`. No checkout, token, or API call required.
    - **Branch push / manual dispatch** (`push` on a branch,
      `workflow_dispatch`): queries
      `GET {GITHUB_API_URL}/repos/{GITHUB_REPOSITORY}/tags` with pagination
      (`per_page=100`).
- **Environment variables**:
    - `GITHUB_SHA`, `GITHUB_EVENT_NAME`, `GITHUB_REF_TYPE`, `GITHUB_REF_NAME`,
      `GITHUB_EVENT_PATH`
    - `GITHUB_REPOSITORY`, `GITHUB_API_URL` (defaults to
      `https://api.github.com`; supports GitHub Enterprise)
    - `GH_TOKEN` or `GITHUB_TOKEN` (`GH_TOKEN` takes precedence; sent as
      `Authorization: Bearer <token>`)
- **Permissions**: Expose `GITHUB_TOKEN` (or `GH_TOKEN`) to the Gradle step and
  grant `contents: read` for private repositories:

```yaml
permissions:
  contents: read

steps:
  - uses: actions/checkout@v4
  - name: Build
    env:
      GITHUB_TOKEN: ${{ secrets.GITHUB_TOKEN }}
    run: ./gradlew build
```

### GitLab CI

- **Detection**: `GITLAB_CI=true`
- **Supported events**:
    - **Tag pipeline** (`CI_COMMIT_TAG` is set): uses `CI_COMMIT_TAG` directly.
      No API call required.
    - **Branch push & manual pipelines** (`CI_PIPELINE_SOURCE` in `push`, `web`,
      `api`, `trigger`): queries
      `GET {CI_API_V4_URL}/projects/{CI_PROJECT_ID}/repository/tags` with
      pagination (`per_page=100`).
    - Other pipeline sources (e.g. merge request pipelines) fall back to local
      Git.
- **Environment variables**:
    - `CI_COMMIT_SHA`, `CI_COMMIT_TAG`, `CI_PIPELINE_SOURCE`,
      `CI_COMMIT_REF_NAME`, `CI_DEFAULT_BRANCH`
    - `CI_PROJECT_ID`, `CI_API_V4_URL`
    - `GITLAB_TOKEN` (takes precedence, sent as `PRIVATE-TOKEN`) or
      `CI_JOB_TOKEN` (sent as `JOB-TOKEN`)

### Gitea Actions

- **Detection**: `GITEA_ACTIONS=true` (checked before GitHub Actions)
- **Supported events**:
    - **Tag push** (`GITHUB_EVENT_NAME=push`, `GITHUB_REF_TYPE=tag`): uses
      `GITHUB_REF_NAME` directly.
    - **Published release** (`GITHUB_EVENT_NAME=release`, payload
      `action == "published"`): uses `release.tag_name` from
      `GITHUB_EVENT_PATH`.
    - **Branch push / manual dispatch** (`push` on a branch,
      `workflow_dispatch`): queries
      `GET {GITHUB_API_URL}/repos/{GITHUB_REPOSITORY}/tags` with pagination
      (`limit=50`).
- **Environment variables**:
    - `GITHUB_SHA`, `GITHUB_EVENT_NAME`, `GITHUB_REF_TYPE`, `GITHUB_REF_NAME`,
      `GITHUB_EVENT_PATH`
    - `GITHUB_REPOSITORY`, `GITHUB_API_URL`
    - `GITEA_TOKEN` or `GITHUB_TOKEN` (`GITEA_TOKEN` takes precedence; sent as
      `Authorization: token <token>`)

### Fallback, Timeouts, and Offline Mode

Any unavailable CI operation automatically falls back to local Git (Git CLI,
then JGit), including:

- Missing CI credentials or metadata
- Unsupported CI events or pipeline sources (e.g. pull/merge request events,
  Jenkins, unknown CI systems)
- Reachable lookup strategies (`HIGHEST_REACHABLE`, `NEAREST_REACHABLE`)
- Gradle offline mode (`--offline`) on branch builds (exact tag/release events
  still work offline)
- HTTP errors, transport failures, malformed responses, or invalid pagination
  links

Key behaviors to keep in mind:

- **Diagnostics**: Fallback reasons are logged at info level
  (`./gradlew --info ...`). Credential values are never logged.
- **Timeouts & pagination**: CI API requests use a 2-second connect and request
  timeout. Pagination follows `Link` `rel="next"` headers, verifies every page
  stays on the same repository tags endpoint, and rejects pagination cycles.
- **Empty tag list vs error**: A successful HTTP 200 empty array `[]` means the
  repository has no tags yet and resolves `initialVersion`—it does not trigger
  fallback.
- **Shallow clones on fallback**: Tagline never runs `git fetch` or unshallows a
  repository. If local fallback runs on a shallow single-branch clone
  (`fetch-depth: 1`) where tags are missing, Tagline will not see those tags and
  will resolve `initialVersion`. Ensure tags/history are fetched if you rely on
  local fallback.
- **Double failure**: If both the CI provider and local fallback fail, Gradle
  reports the local failure with the CI provider failure attached as a
  suppressed exception.

---

## Configuration Cache

Tagline reads repository metadata and tags through Gradle `ValueSource`
implementations (`RepositoryMetadataSource` and `TagsSource`).

- Tag lookup runs once per build during settings evaluation and is shared across
  all projects.
- On subsequent builds, Gradle validates the `ValueSource` inputs: if the
  resolved metadata and tags are unchanged, the configuration cache entry is
  reused; if the commit, branch, or selected tags change, the cache entry is
  invalidated and recalculated.
- Credential environment variables are read only as needed and are redacted from
  diagnostic output.

---

## Supported Scenarios

Each scenario below is covered by automated tests (Gradle TestKit integration
tests against real temporary repositories and recording fake provider APIs, plus
pure resolver tests without mocks).

| Scenario                                                            | Outcome                                                                                                                           | Evidence                                                     |
|---------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------|--------------------------------------------------------------|
| GitHub tag push without checkout/token                              | Exact tag version; no API call                                                                                                    | Integration test: single-module example, generated Maven POM |
| GitHub published release without checkout/token                     | Payload tag version                                                                                                               | Same test, published-release event                           |
| GitHub branch push on an already tagged commit                      | Exact version wins over a higher repository tag                                                                                   | Paginated HTTP fixture, multi-project build, generated POM   |
| Untagged GitHub feature branch                                      | Highest version incremented, sanitized branch suffix, `-SNAPSHOT`                                                                 | Same multi-project test                                      |
| GitHub manual build on default branch                               | Incremented version without branch or `-SNAPSHOT` suffix                                                                          | Same multi-project test                                      |
| GitLab branch pipeline                                              | `HIGHEST_GLOBAL` lookup over paginated `/projects/{id}/repository/tags` with `JOB-TOKEN` (or `PRIVATE-TOKEN` from `GITLAB_TOKEN`) | Recording fake API                                           |
| GitLab tag pipeline                                                 | `CI_COMMIT_TAG` used directly; no API call                                                                                        | Recording fake API                                           |
| GitLab unsupported pipeline source                                  | Falls back to local Git                                                                                                           | Recording fake API                                           |
| Gitea Actions (also sets `GITHUB_ACTIONS`)                          | Detected before GitHub; paginated `/api/v1` tags lookup with `token` authorization                                                | Recording fake API                                           |
| Shared version in root/subproject                                   | Project API and publication version agree                                                                                         | Multi-module example run by TestKit                          |
| Configuration-cache reuse and invalidation                          | Unchanged lookup reused; changed built revision recalculated                                                                      | GitHub and local integration tests                           |
| Local annotated tag, then new commit                                | Exact tag version, then incremented version without `-SNAPSHOT` on the default branch                                             | Real repositories, Git CLI and JGit                          |
| Local `NEAREST_REACHABLE` / `HIGHEST_REACHABLE` / `HIGHEST_GLOBAL`  | Distinct historical versions; an exact tag wins under all strategies                                                              | Older/newer tags plus a separate branch, both local backends |
| Unknown CI, missing GitHub credentials, unsupported event/strategy  | Falls back to Git CLI, then JGit if Git is unavailable                                                                            | Real repository with populated/empty `PATH`                  |
| Provider HTTP failure or offline build                              | Resolves local tags; `--offline` skips the API                                                                                    | HTTP 503 fixture                                             |
| Explicit `GIT`/`JGIT` on a detached CI checkout                     | Keeps CI branch/revision, reads local tags, skips CI API; publication and configuration cache work                                | Real repository plus HTTP fixture                            |
| Unavailable CI metadata or inactive providers                       | Uses local context                                                                                                                | Environment conversion tests                                 |
| Failed provider lookup and failed local fallback                    | Local failure reported with provider failure attached; fallback reasons visible with `--info`                                     | Fallback tests and integration coverage                      |
| Malformed GitHub payload or failed tag API transport                | Provider failures are normalized before local fallback                                                                            | Conversion and HTTP fixture tests                            |
| Clone from a real `git://` remote (CLI and JGit clones)             | Tags and `origin/HEAD` default branch resolved by both local backends; zero provider calls                                        | In-process JGit daemon                                       |
| Shallow single-branch clone (`fetch-depth: 1`)                      | Tags absent, so `initialVersion` is used without a warning (behavior pinned, not endorsed)                                        | Same Git server test                                         |
| Initial versions, major/minor/patch, prereleases, custom formatting | As described in [How Versioning Works](#how-versioning-works)                                                                     | Pure resolver tests                                          |
| Provider environment conversion                                     | Shared domain metadata, native endpoints, ordered token aliases, redacted credentials                                             | GitHub/GitLab conversion tests                               |

---

## Implementation Status & Roadmap

| Area                                                                                     | Status      | Notes                                                                                                                                                                        |
|------------------------------------------------------------------------------------------|-------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Settings-level version resolution & `project.version` wiring                             | Implemented | Single shared version across root and subprojects; `ProjectTaglineExtension` on every project.                                                                               |
| Branch policies (`all`, `default`, `named`), `TagLookup`, `VersionCreator`, sanitization | Implemented | Full `versioning` DSL and `-Ptagline.initialVersion` override.                                                                                                               |
| CI providers: GitHub Actions, GitLab CI, Gitea Actions                                   | Implemented | Tag/release events without checkout; paginated `HIGHEST_GLOBAL` tag API for branch/manual events; automatic Git CLI -> JGit fallback.                                        |
| Configuration cache (`ValueSource` inputs)                                               | Implemented | Reuses cache when metadata/tags are unchanged; invalidates on change.                                                                                                        |
| `:release` task, `releasing` & `git` execution, release CLI flags                        | *(Planned)* | DSL blocks exist (`releasing`, `git`, `github`, `gitlab`, `gitea`); execution and CLI flags (`oldPrefix`, `forceVersion`, `dryRun`, `localOnly`, `git.auth.*`) are upcoming. |
| PR/MR CI events, Jenkins provider, Gitea `GITEA_*` aliases                               | *(Planned)* | Currently fall back to local Git.                                                                                                                                            |
| Independent per-module versioning & composite builds                                     | *(Planned)* | All projects in a build currently share one version.                                                                                                                         |
| Prerelease promotion/counters & API rate-limit retries                                   | *(Planned)* | Prerelease tags are treated as ordinary SemVer tags; v1 `-alpha` markers are not supported.                                                                                  |

> **Out of scope by design**: Dirty working-tree versioning (uncommitted changes
> never alter the resolved version) and automatic `git fetch` / unshallowing.
