---
title: How Versioning Works
description: Understand the four-step semantic version resolution pipeline and default resolution examples.
group: Guide
order: 2
---

Tagline calculates a build version in four deterministic steps.

```mermaid
flowchart TD
    Exact{"Exact tag<br/>on commit?"}
    Exact -->|"Yes"| Tagged["Use exact tag"]
    Exact -->|"No"| Base{"Historical base tag?"}
    Base -->|"Yes"| Increment["Increment base tag"]
    Base -->|"No"| Initial["Use initialVersion"]
    Increment --> Format["Format untagged version"]
    Initial --> Format
    Tagged --> Version(["currentVersion"])
    Format --> Version
```

## 1. Exact Tag Check

If one or more matching tags point directly at the built commit, **the exact tag always wins**—overriding historical tags, increment rules, branch decorators, and snapshot settings.

- On CI tag/release events, the event's tag is used directly without any API or Git lookup.
- On CI branch/manual events, exact tags are detected by matching each tag's commit SHA against the built revision.
- When multiple matching tags point at the built commit, the highest SemVer tag wins (ties broken deterministically by full tag name).
- A matching tag must start with the configured `tagPrefix` (default `v`) followed immediately by a valid SemVer version. Unrelated or non-SemVer historical tags are ignored. An invalid tag supplied by a CI tag/release event fails the build rather than silently falling back.

## 2. Historical Base Tag Lookup (Untagged Commits)

When the built commit has no exact matching tag, Tagline selects a historical base tag according to the branch's `tagLookup` strategy (default: `HIGHEST_GLOBAL`).

- SemVer precedence determines ordering (build metadata is ignored; equal versions are ordered by full tag name).
- If no matching tag exists, `initialVersion` (default `0.1.0`) is used **without incrementing it**.

## 3. Increment

If a historical base tag was found, Tagline increments its `PATCH` (default), `MINOR`, or `MAJOR` component and clears any prerelease or build metadata.

> Prerelease tags (e.g. `v2.0.0-rc.1`) are treated as ordinary version tags; incrementing `v2.0.0-rc.1` by `PATCH` produces `2.0.1`.

## 4. Decoration, Snapshot Suffix, and Sanitization

For untagged commits:

1. Apply the branch's `versionCreator` (e.g. append `-<branch>` or `-<shortSha>`).
2. Append `snapshot.suffix` (default `-SNAPSHOT`) if `snapshot.enabled` is `true`.
3. If `sanitize` is `true` (default), replace any character outside `[A-Za-z0-9._-]` with `-`.

Uncommitted working-tree changes do not affect the resolved version.

## Resolution Examples (Default Configuration)

| Built source | Matching tags | `currentVersion` | `nextVersion` |
| --- | --- | --- | --- |
| Tagged commit on any branch | Exact `v1.2.3` (even if `v9.0.0` exists elsewhere) | `1.2.3` | `1.2.4` |
| Untagged `feature/foo` | Highest `v1.2.3` | `1.2.4-feature-foo-SNAPSHOT` | `1.2.4` |
| Untagged default branch | Highest `v1.2.3` | `1.2.4` | `1.2.4` |
| Untagged default branch | None | `0.1.0` | `0.1.0` |
| Untagged `feature/foo` | Highest `v2.0.0-rc.1` | `2.0.1-feature-foo-SNAPSHOT` | `2.0.1` |
