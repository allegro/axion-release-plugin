---
title: CI Provider Support
description: Use Tagline with GitHub Actions, GitLab CI, or Gitea Actions.
group: Integration
order: 5
---

When `backend = Backend.AUTO`, Tagline uses CI metadata and APIs when supported—falling back to local Git for tag lookups while publishing provider Releases directly via REST API when running `:release`.

```mermaid
flowchart TD
    Auto(["Backend.AUTO"]) --> Detect{"CI environment?"}
    Detect -->|"GITEA_ACTIONS=true"| Gitea["Gitea Actions"]
    Detect -->|"GITHUB_ACTIONS=true"| GitHub["GitHub Actions"]
    Detect -->|"GITLAB_CI=true"| GitLab["GitLab CI"]
    Detect -->|"None / unknown"| GitCli["Local Git"]

    Gitea --> Event{"Tag / release event?"}
    GitHub --> Event
    GitLab --> Event

    Event -->|"Yes"| Direct(["Use event tag directly<br/>no checkout or API call"])
    Event -->|"No"| Api["Look up repository tags"]
    Api -->|"Success"| Done(["Version resolved"])
    Api -->|"Unavailable"| GitCli

    GitCli -->|"Unavailable"| JGit["Local JGit"]
    GitCli -->|"Success"| LocalDone(["Resolved locally"])
    JGit --> LocalDone
```

## Releasing on CI (`:release`)

Under `Backend.AUTO` (when `-Ptagline.localOnly` is not set), running `./gradlew release` on a detected CI provider creates a **provider Release** via REST API pinned to the settings-resolved commit SHA:

- **Atomic server-side tag & Release**: The provider creates both the `<tagPrefix><nextVersion>` tag at the built commit (`target_commitish` on GitHub and Gitea; `ref` on GitLab) and the Release entry—even on shallow or `.git`-less checkouts.
- **Release notes & prereleases**: Uses `releasing.annotation.message` (`body` on GitHub and Gitea; both `description` and `tag_message` on GitLab so the auto-created tag is annotated), sets `draft = false`, and sets `prerelease = true` on GitHub and Gitea when the target SemVer has a prerelease identifier (e.g. `2.0.0-rc.1`).
- **Strict fail-fast policy**: Unlike tag reads, `:release` under `Backend.AUTO` never silently falls back to local `git push` on GitHub Actions, GitLab CI, or Gitea Actions. Missing CI credentials/coordinates, malformed CI event payloads, or HTTP errors (`401`/`403` permissions, `409`/`422` existing tag/release or invalid commit) fail the build immediately with secrets redacted.

To push Git tags directly instead of calling provider Release APIs on CI, set `backend = Backend.GIT` or `Backend.JGIT` (or pass `-Ptagline.localOnly` to tag locally without pushing).

## GitHub Actions

- **Events**: Tag pushes and published releases use the event's tag. Branch pushes and manual runs (`workflow_dispatch`) look up repository tags.
- **Tokens**: Reads `GH_TOKEN` first, falling back to `GITHUB_TOKEN`.
- **Permissions**: Grant `contents: read` for private repository tag lookups, and **`contents: write`** to run `./gradlew release` (`POST /repos/{owner}/{repo}/releases`):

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

## GitLab CI

- **Events**: Tag pipelines use `CI_COMMIT_TAG`. Branch pushes and manual/web/schedule/API pipelines look up repository tags; other pipeline sources (such as `merge_request_event`) fall back to local Git for reads and are rejected by `:release` under `Backend.AUTO`.
- **Tokens & Release Permissions**: Reads `GITLAB_TOKEN` (`PRIVATE-TOKEN`) first, falling back to `CI_JOB_TOKEN` (`JOB-TOKEN`). `:release` posts to `POST /projects/{id}/releases` with `tag_name`, `ref`, `tag_message`, and `description`. Because `CI_JOB_TOKEN` often lacks release write access (`401`/`403`) depending on GitLab version and project settings, provide a project, group, or personal access token with `api` / repository write permissions via `GITLAB_TOKEN` on release pipelines.

## Gitea Actions

- **Events**: Tag pushes and published releases use the event's tag (`GITEA_ACTIONS=true` is checked before `GITHUB_ACTIONS=true`). Branch pushes and manual runs look up repository tags.
- **Tokens & Release Permissions**: Reads `GITEA_TOKEN` first, falling back to `GITHUB_TOKEN`. Grant repository read access for private tag lookups and repository write access to run `./gradlew release` (`POST /repos/{owner}/{repo}/releases`).

## Fallback and Offline Mode

- **Version resolution (reads)**: Any unavailable CI tag lookup automatically falls back to local Git (`git` CLI, then JGit), including unsupported CI events, `HIGHEST_REACHABLE` / `NEAREST_REACHABLE` strategies, missing CI credentials or metadata, API errors, or Gradle `--offline` mode. If tag lookup falls back locally (for example, `HIGHEST_REACHABLE` on a full-history checkout) while the CI context itself is valid, `:release` under `Backend.AUTO` still publishes the provider Release via REST API.
- **Tag and release events**: Resolve offline without `.git` because the event provides the tag directly. Branch builds require either a CI API lookup or a local `.git` repository.
- **Releasing offline**: `:release` rejects `--offline` unless `-Ptagline.localOnly` or `-Ptagline.dryRun` is enabled.
- **Shallow checkouts & diagnostics**: Local fallback does not fetch missing tags or history—fetch them in advance (`fetch-depth: 0`) when using reachable strategies or local release checks. An empty tag list resolves `initialVersion`. Run `./gradlew --info` to inspect fallback reasons; credentials and tokens are redacted from all logs and error messages.
