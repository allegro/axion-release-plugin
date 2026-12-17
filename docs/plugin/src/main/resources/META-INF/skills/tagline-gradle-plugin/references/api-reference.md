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
| `backend` | `Backend.AUTO` | `AUTO` (CI APIs with local `git` CLI -> JGit read fallback; strict CI Release API on `:release`), `GIT` (local `git` CLI -> JGit fallback; never calls CI APIs), or `JGIT` (pure-JVM JGit; never calls CI APIs or spawns `git`). |
| `initialVersion` | `0.1.0` | Base when no matching tag exists; override with `-Ptagline.initialVersion=<semver>`. |
| `versioning.defaultBranch` | Auto-detected | Explicitly set the default branch name. |
| `releasing.annotation.message` | `"Released version $version"` | Lambda `(position: Position, version: String, previousVersion: String?) -> String` formatting provider Release notes and annotated Git tag messages (`previousVersion` is `null` on first release). |
| `github {}`, `gitlab {}`, `gitea {}` | Zero-config | Reserved blocks; CI releases automatically use environment tokens and `releasing.annotation.message`. |

### Local Git fallback settings (`git { ... }`)

Used when `:release` runs outside supported CI, when `backend` is `Backend.GIT` or `Backend.JGIT`, or when `-Ptagline.localOnly` is set:

| Setting | Default | Purpose |
| --- | --- | --- |
| `git.email` | Unset | Tagger email for annotated tags (falls back to Git `user.email`, `GIT_COMMITTER_EMAIL`, `GIT_AUTHOR_EMAIL`). |
| `git.username` / `git.password` | Unset | HTTPS Git credentials (overridable via `-Ptagline.git.auth.username` / `-Ptagline.git.auth.password`). |
| `git.signing` | `false` | Sign created tags (`git tag -s`; Git CLI only). |
| `git.key.path` / `git.key.password` | Unset | Custom SSH deploy key or GPG/SSH signing key and passphrase (Git CLI only). |
| `git.requireAheadOfRemote` | `true` | Query `origin` via `ls-remote` and fail if `HEAD` is behind or diverged from `refs/heads/<branch>`. |

**`GIT` vs `JGIT` capabilities**: Both support annotated tags, `git.email`, `requireAheadOfRemote`, HTTPS credentials, and automatic local-tag rollback when pushing to `origin` fails. `Backend.JGIT` (or `AUTO`/`GIT` without `git` on `PATH`) fails fast with a capability error if `git.signing = true`, `git.key.path`, or an SSH `origin` remote (`git@...`, `ssh://...`) is used.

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

The root project registers `:release` (group `versioning`). Before mutating anything, preflight checks verify that `release = true` on the resolved branch, the commit does not already have an exact matching release tag (unless `-Ptagline.forceVersion` specifies a distinct tag), and `--offline` is not active (unless `-Ptagline.localOnly` or `-Ptagline.dryRun` is set).

- **CI Provider Release API (`Backend.AUTO`, without `-Ptagline.localOnly`)**:
  - **GitHub Actions**: `POST /repos/{owner}/{repo}/releases` using `GH_TOKEN` or `GITHUB_TOKEN` (`contents: write`). Releases created with default `GITHUB_TOKEN` do not trigger downstream `on: release` or `on: push` workflows; use `GH_TOKEN` (PAT or GitHub App token) if downstream workflows must run.
  - **GitLab CI**: `POST /projects/{id}/releases` using `GITLAB_TOKEN` (preferred; grant `api` / repository write access since `CI_JOB_TOKEN` often lacks release write permissions) or `CI_JOB_TOKEN`.
  - **Gitea Actions**: `POST /repos/{owner}/{repo}/releases` using `GITEA_TOKEN` or `GITHUB_TOKEN` with repository write access.
  - Sets `prerelease = true` on GitHub and Gitea when the target SemVer has a prerelease identifier, and **fails fast** on missing CI credentials/metadata or HTTP errors instead of falling back to local `git push`.
- **Local Git/JGit fallback**: Used outside supported CI or when `Backend.GIT`, `Backend.JGIT`, or `-Ptagline.localOnly` is active; creates an annotated `<tagPrefix><nextVersion>` tag at `HEAD` and pushes to `origin` (rolling back the local tag if push fails).

Command-line properties and environment variables:

- `-Ptagline.dryRun` (`[=true|false]`): validate preflight and target credentials/remote (skipping `ls-remote` when `--offline` or `-Ptagline.localOnly` is set) without creating a release or pushing a tag.
- `-Ptagline.localOnly` (`[=true|false]`): create the annotated tag locally without calling CI Release APIs or pushing to `origin`.
- `-Ptagline.forceVersion=<semver>`: force the candidate and target release SemVer (without prefix) for prereleases, manual bumps, or promoting an already-tagged commit (e.g. `v2.0.0-rc.1` -> `v2.0.0`).
- `-Ptagline.oldPrefix=<prefix>` or `TAGLINE_OLD_PREFIX`: match existing tags under `tagPrefix` or `oldPrefix` (`-P` overrides `TAGLINE_OLD_PREFIX`; `tagPrefix` wins SemVer ties; new tags always use `tagPrefix`). Use `-Ptagline.oldPrefix=` or `TAGLINE_OLD_PREFIX=""` for bare SemVer tags (`1.2.3` -> `v1.2.4`).
- `-Ptagline.git.auth.username=<user>` and `-Ptagline.git.auth.password=<password>`: override local HTTPS Git credentials (redacted from logs and errors).

Release behavior and tag creation are side effects: preserve existing release policy unless the user explicitly requests a change.