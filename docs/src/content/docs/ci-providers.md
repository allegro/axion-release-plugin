---
title: CI Provider Support
description: Use Tagline with GitHub Actions, GitLab CI, or Gitea Actions.
group: Integration
order: 5
---

When `backend = Backend.AUTO`, Tagline uses CI metadata and tags when supported, then falls back to the local repository.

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

## GitHub Actions

- **Events**: Tag pushes and published releases use the event's tag. Branch pushes and manual runs look up repository tags.
- **Token**: Set `GITHUB_TOKEN` or `GH_TOKEN` for private repositories or rate-limited API access.
- **Permissions**: For private repositories, expose a token to the Gradle step and grant `contents: read`:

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

## GitLab CI

- **Events**: Tag pipelines use `CI_COMMIT_TAG`. Branch pushes and manual pipelines look up repository tags; other pipeline sources use local Git.
- **Token**: Uses `CI_JOB_TOKEN` by default; set `GITLAB_TOKEN` to use a personal or project token instead.

## Gitea Actions

- **Events**: Tag pushes and published releases use the event's tag. Branch pushes and manual runs look up repository tags.
- **Token**: Set `GITEA_TOKEN` or `GITHUB_TOKEN` for private repositories.

## Fallback and Offline Mode

Any unavailable CI operation automatically falls back to local Git (Git CLI, then JGit), including:

- Unsupported CI events or lookup strategies
- Missing CI credentials or metadata, API errors, or Gradle offline mode (`--offline`)

Tag and release events can resolve offline because they provide the tag directly. Branch builds need an API lookup or local Git.

- An empty tag list uses `initialVersion`.
- Local fallback does not fetch missing tags or history. Fetch them in advance if your checkout is shallow.
- Use `./gradlew --info` to see why Tagline fell back; credentials are not logged.
