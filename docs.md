<p align="center">
  <img src="docs/public/logo.svg" alt="Tagline logo" width="160">
</p>

# Tagline Gradle Plugin

Tagline (`pl.allegro.tech.build.tagline`) is a Gradle settings plugin that
resolves semantic versions from Git tags.

It sets `project.version` for every project and works with GitHub Actions, GitLab CI, and Gitea Actions. When CI lookup is unavailable, it reads tags from the local checkout.

---

## Requirements

- **Gradle**: 9.6.1+ (current baseline)
- **Java**: 21+

---

## Quick Start

Apply the plugin in `settings.gradle.kts`:

```kotlin
plugins {
    id("pl.allegro.tech.build.tagline") version "2.0.0"
}

rootProject.name = "my-project"
```

With zero configuration, Tagline:

1. Resolves the current version from Git tags (default prefix `v`, initial
   version `0.1.0`).
2. Sets `project.version` on the root project and all subprojects before their
   build scripts are evaluated.
3. Registers the `currentVersion` and `release` tasks on the root project.

Check the resolved version from the command line:

```sh
./gradlew -q currentVersion
```

Migrating from Axion Release v1? See the [migration guide](docs/src/content/docs/migrating-from-v1.md).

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

    // Provider-specific options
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
| `release`          | `Boolean`        | `false`                    | `true`               | Whether the `release` task can run on this branch.                                                             |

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

| Backend                    | Behavior                                                                                                                                                                                                                                                             |
|----------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `Backend.AUTO` *(default)* | Detects CI provider (Gitea Actions -> GitHub Actions -> GitLab CI). Reads tags via CI API (falling back to local `git` CLI, then JGit) and publishes `:release` via the CI provider Release REST API (failing fast on CI/HTTP errors). Outside supported CI—or with `-Ptagline.localOnly`—uses local `git` CLI, then JGit. |
| `Backend.GIT`              | Uses the local `git` CLI (falling back to JGit if `git` is not on `PATH`) for both tag lookups and creating/pushing release tags. Never calls CI tag or release APIs.                                                                                                |
| `Backend.JGIT`             | Uses pure-JVM JGit directly against `.git` for both tag lookups and creating/pushing release tags. Never calls CI APIs or spawns `git`.                                                                                                                              |

> **Explicit local backends on CI**: When `backend` is set to `GIT` or `JGIT`
> inside a CI environment, Tagline still uses valid CI metadata for `revision`,
> `branch`, and `defaultBranch` (so detached CI checkouts preserve their branch
> identity and `release` policy), while reading and pushing tags exclusively via
> the local `.git` repository.

### Releasing Configuration (`releasing`)

The `releasing` block configures the message used for annotated Git tags and CI
provider Release descriptions when running `:release`:

```kotlin
releasing {
    annotation {
        message { position, version, previousVersion ->
            "Released version $version"
        }
    }
}
```

| Property                       | Type                | Default                                            | Description                                                                                                                                                                  |
|--------------------------------|---------------------|----------------------------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `releasing.annotation.message` | `AnnotationMessage` | `{ _, version, _ -> "Released version $version" }` | Formats release notes and annotated tag messages using `(position: Position, version: String, previousVersion: String?)`, where `previousVersion` is the prior matching tag's SemVer string (or `null` on the first release). |

### Git Fallback Adapter (`git`)

The `git` block configures identity, authentication, signing, and remote safety
checks when `:release` creates and pushes annotated Git tags locally (outside
supported CI, when `backend` is `Backend.GIT` or `Backend.JGIT`, or when
`-Ptagline.localOnly` is set):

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

| Property                   | Type      | Default   | Description                                                                                                           |
|----------------------------|-----------|-----------|-----------------------------------------------------------------------------------------------------------------------|
| `git.email`                | `String`  | *(unset)* | Tagger email address for annotated tags (falls back to Git `user.email`, `GIT_COMMITTER_EMAIL`, or `GIT_AUTHOR_EMAIL`). |
| `git.username`             | `String`  | *(unset)* | Username for HTTPS Git authentication (overridable via `-Ptagline.git.auth.username`).                                |
| `git.password`             | `String`  | *(unset)* | Password or token for HTTPS Git authentication (overridable via `-Ptagline.git.auth.password`).                       |
| `git.signing`              | `Boolean` | `false`   | Signs created tags (`git tag -s`; requires Git CLI).                                                                  |
| `git.key.path`             | `String`  | *(unset)* | Path to an SSH deploy key or GPG/SSH signing key file (requires Git CLI).                                             |
| `git.key.password`         | `String`  | *(unset)* | Passphrase for the configured key or signing program.                                                                 |
| `git.requireAheadOfRemote` | `Boolean` | `true`    | Queries `origin` via `ls-remote` and fails if local `HEAD` is behind or diverged from `refs/heads/<branch>`.          |

Before creating a tag locally, Tagline verifies that `.git` exists, local `HEAD`
matches the settings-resolved `revision`, and `<tagPrefix><nextVersion>` does
not already exist locally or on `origin` (tags are never force-pushed). If
pushing `refs/tags/<tag>` to `origin` fails, the newly created local tag is
automatically rolled back (deleted).

#### `GIT` vs `JGIT` Capabilities

| Capability | Git CLI (`Backend.GIT` / `AUTO` with `git`) | JGit (`Backend.JGIT` / `AUTO` without `git`) |
| --- | --- | --- |
| Annotated tags, `git.email`, `requireAheadOfRemote`, push rollback | Supported | Supported |
| HTTPS authentication (`git.username`/`git.password`, `-Ptagline.git.auth.*`) | Supported (via `GIT_ASKPASS`) | Supported |
| Tag signing (`git.signing = true`) | Supported (GPG & SSH) | Fails fast with capability error |
| Custom key file (`git.key.path`) | Supported (with optional `git.key.password`) | Fails fast with capability error |
| SSH `origin` remotes (`git@...`, `ssh://...`) | Supported | Fails fast with capability error |

### Provider Blocks (`github`, `gitlab`, `gitea`)

Top-level `github {}`, `gitlab {}`, and `gitea {}` blocks are reserved zero-config blocks in `settings.gradle.kts`. Provider releases work out of the box using CI environment tokens and `releasing.annotation.message`.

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

| Task              | Description                                                                                                                                      |
|-------------------|--------------------------------------------------------------------------------------------------------------------------------------------------|
| `:currentVersion` | Registered on the root project (group `versioning`). Prints `currentVersion` to stdout. Use `./gradlew -q currentVersion` for scriptable output. |
| `:release`        | Registered on the root project (group `versioning`). Validates release eligibility and publishes `<tagPrefix><nextVersion>`—creating a provider Release via REST API on GitHub Actions, GitLab CI, and Gitea Actions under `Backend.AUTO`, or creating and pushing an annotated Git tag to `origin` locally. |

Before any API request or Git mutation, `:release` enforces three preflight checks:

1. **Branch policy**: `release` must be `true` on the resolved branch (`true` by default on `default`; `false` on feature branches, detached `HEAD`, and tag/release CI events unless configured).
2. **Already-tagged commit protection**: Fails if the built commit already has an exact matching release tag (`versionInfo.releaseTag != null`), unless `-Ptagline.forceVersion=<semver>` targets a distinct tag.
3. **Offline guard**: Rejects `--offline` unless `-Ptagline.localOnly` or `-Ptagline.dryRun` is enabled.

#### Hooking Into `release`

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

| Flag / Env Var                                                | Example                               | Description                                                                                                                                                                                                                              |
|---------------------------------------------------------------|---------------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `-Ptagline.initialVersion=<semver>`                           | `-Ptagline.initialVersion=0.0.1`      | Overrides `initialVersion` from the DSL. Must be valid SemVer (validated even when tags exist).                                                                                                                                          |
| `-Ptagline.oldPrefix=<prefix>` / `TAGLINE_OLD_PREFIX`         | `-Ptagline.oldPrefix=xyz-`            | Matches existing tags starting with either `tagPrefix` or `oldPrefix` across CI and local backends (`-P` overrides `TAGLINE_OLD_PREFIX`; `tagPrefix` wins SemVer ties; new tags always use `tagPrefix`). Use an empty value (`-Ptagline.oldPrefix=` or `TAGLINE_OLD_PREFIX=""`) for bare SemVer tags. |
| `-Ptagline.forceVersion=<semver>`                             | `-Ptagline.forceVersion=2.0.0-rc.1`   | Forces the candidate and target release SemVer (without tag prefix), updating `project.version`, `tagline.currentVersion`, and `tagline.nextVersion` for prereleases, manual bumps, or exact-tag promotions.                             |
| `-Ptagline.dryRun` (`[=true\|false]`)                         | `-Ptagline.dryRun`                    | Runs preflight and target validation (CI credentials/endpoint check, or local repository and `ls-remote` safety checks when online) and logs the planned release without creating releases or pushing tags.                              |
| `-Ptagline.localOnly` (`[=true\|false]`)                      | `-Ptagline.localOnly`                 | Forces local Git/JGit annotated tag creation without calling CI Release APIs or pushing to `origin`.                                                                                                                                     |
| `-Ptagline.git.auth.username` / `-Ptagline.git.auth.password` | `-Ptagline.git.auth.username=bot`     | Overrides `git.username` / `git.password` for local HTTPS Git operations from the command line (redacted from logs and error messages).                                                                                                  |

#### Prefix Migration & Forced Version Examples

Migrate from a legacy prefix (for example `xyz-1.2.3` -> `v1.2.4`) or bare SemVer tags (`1.2.3` -> `v1.2.4`) without retagging old commits:

```sh
# Read historical 'xyz-*' tags and publish 'v1.2.4' (subsequent builds no longer need oldPrefix)
./gradlew release -Ptagline.oldPrefix=xyz-
TAGLINE_OLD_PREFIX=xyz- ./gradlew release

# Read bare SemVer tags ('1.2.3') and publish 'v1.2.4'
./gradlew release -Ptagline.oldPrefix=
TAGLINE_OLD_PREFIX="" ./gradlew release
```

Cut a prerelease and later promote that same tagged commit to a final release:

```sh
# Publishes v2.0.0-rc.1 (sets prerelease=true on GitHub/Gitea and builds artifacts as 2.0.0-rc.1)
./gradlew release publish -Ptagline.forceVersion=2.0.0-rc.1

# Promotes the v2.0.0-rc.1 commit to v2.0.0 (sets prerelease=false and builds artifacts as 2.0.0)
./gradlew release publish -Ptagline.forceVersion=2.0.0
```

---

## CI Provider Support

When `backend = Backend.AUTO`, Tagline checks CI markers in order: **Gitea
Actions -> GitHub Actions -> GitLab CI** (Gitea Actions is checked first because
it also sets `GITHUB_ACTIONS=true`).

### Releasing on CI (`:release`)

Under `Backend.AUTO` (when `-Ptagline.localOnly` is not set), running `./gradlew release` on a detected CI provider creates a **provider Release** via REST API pinned to the settings-resolved commit SHA:

- **Atomic server-side tag & Release**: The provider creates both the `<tagPrefix><nextVersion>` tag at the built commit (`target_commitish` on GitHub and Gitea; `ref` on GitLab) and the Release entry—even on shallow or `.git`-less checkouts.
- **Release notes & prereleases**: Uses `releasing.annotation.message` (`body` on GitHub and Gitea; both `description` and `tag_message` on GitLab so the auto-created tag is annotated), sets `draft = false`, and sets `prerelease = true` on GitHub and Gitea when the target SemVer has a prerelease identifier (e.g. `2.0.0-rc.1`).
- **Strict fail-fast policy**: Unlike tag reads, `:release` under `Backend.AUTO` never silently falls back to local `git push` on GitHub Actions, GitLab CI, or Gitea Actions. Missing CI credentials/coordinates, malformed CI event payloads, or HTTP errors (`401`/`403` permissions, `409`/`422` existing tag/release or invalid commit) fail the build immediately with secrets redacted.

To push Git tags directly instead of calling provider Release APIs on CI, set `backend = Backend.GIT` or `Backend.JGIT` (or pass `-Ptagline.localOnly` to tag locally without pushing).

### GitHub Actions

- **Events**: Tag pushes and published releases use the event's tag. Branch pushes and manual runs (`workflow_dispatch`) look up repository tags.
- **Tokens**: Reads `GH_TOKEN` first, falling back to `GITHUB_TOKEN`.
- **Permissions**: Expose `GITHUB_TOKEN` (or `GH_TOKEN`) to the Gradle step, granting `contents: read` for private repository tag lookups and **`contents: write`** to run `./gradlew release` (`POST /repos/{owner}/{repo}/releases`):

```yaml
permissions:
  contents: write # use 'contents: read' on non-release workflows

steps:
  - uses: actions/checkout@v4
  - name: Release and publish
    env:
      GITHUB_TOKEN: ${{ secrets.GITHUB_TOKEN }}
    run: ./gradlew release publish
```

> **Downstream workflow triggers (`GITHUB_TOKEN` vs `GH_TOKEN`)**: GitHub prevents releases and tags created with the default `GITHUB_TOKEN` from triggering downstream `on: release` or `on: push` (tags) workflows. Running `./gradlew release publish` inside a single workflow works with `GITHUB_TOKEN` (`contents: write`). If creating a release must trigger separate workflows, pass a Personal Access Token (PAT) or GitHub App installation token in `GH_TOKEN`.

### GitLab CI

- **Events**: Tag pipelines use `CI_COMMIT_TAG`. Branch pushes and manual/web/schedule/API pipelines look up repository tags; other pipeline sources (such as `merge_request_event`) fall back to local Git for reads and are rejected by `:release` under `Backend.AUTO`.
- **Tokens & Release Permissions**: Reads `GITLAB_TOKEN` (`PRIVATE-TOKEN`) first, falling back to `CI_JOB_TOKEN` (`JOB-TOKEN`). `:release` posts to `POST /projects/{id}/releases` with `tag_name`, `ref`, `tag_message`, and `description`. Because `CI_JOB_TOKEN` often lacks release write access (`401`/`403`) depending on GitLab version and project settings, provide a project, group, or personal access token with `api` / repository write permissions via `GITLAB_TOKEN` on release pipelines.

### Gitea Actions

- **Events**: Tag pushes and published releases use the event's tag. Branch pushes and manual runs look up repository tags.
- **Tokens & Release Permissions**: Reads `GITEA_TOKEN` first, falling back to `GITHUB_TOKEN`. Grant repository read access for private tag lookups and repository write access to run `./gradlew release` (`POST /repos/{owner}/{repo}/releases`).

### Fallback and Offline Mode

- **Version resolution (reads)**: Any unavailable CI tag lookup automatically falls back to local Git (`git` CLI, then JGit), including unsupported CI events, `HIGHEST_REACHABLE` / `NEAREST_REACHABLE` strategies, missing CI credentials or metadata, API errors, or Gradle `--offline` mode. If tag lookup falls back locally (for example, `HIGHEST_REACHABLE` on a full-history checkout) while the CI context itself is valid, `:release` under `Backend.AUTO` still publishes the provider Release via REST API.
- **Tag and release events**: Resolve offline without `.git` because the event provides the tag directly. Branch builds require either a CI API lookup or a local `.git` repository.
- **Releasing offline**: `:release` rejects `--offline` unless `-Ptagline.localOnly` or `-Ptagline.dryRun` is enabled.
- **Shallow checkouts & diagnostics**: Local fallback does not fetch missing tags or history—fetch them in advance (`fetch-depth: 0`) when using reachable strategies or local release checks. An empty tag list resolves `initialVersion`. Run `./gradlew --info` to inspect fallback reasons; credentials and tokens are redacted from all logs and error messages.

---

## Configuration Cache

Gradle reuses the cached configuration across both version resolution and `:release` when the commit, branch, CLI flags, and selected tags have not changed, and automatically invalidates the cache after `:release` publishes a new provider or local tag. For custom tasks, read version values during configuration rather than inside `doFirst` or `doLast`.
