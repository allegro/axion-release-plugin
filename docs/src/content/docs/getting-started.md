---
title: Getting Started
description: Install and run the Tagline Gradle settings plugin for semantic versioning from Git tags.
group: Guide
order: 1
---

Tagline (`pl.allegro.tech.build.tagline`) sets Gradle project versions from Git tags.

```sh
./gradlew -q currentVersion
```

## Requirements

- **Gradle**: `8+`
- **Java**: `21+`

## Next Steps

- Migrating from Axion Release v1? See the [Migration Guide](/docs/migrating-from-v1).
- Learn the four-step version calculation in [How Versioning Works](/docs/how-versioning-works).
- Customize branch policies, lookup strategies, and version creators in the [Configuration Reference](/docs/configuration).
- Read `tagline.versionInfo` and write configuration-cache safe tasks in [Build Scripts & Tasks](/docs/build-scripts).
- Configure GitHub Actions, GitLab CI, or Gitea Actions in [CI Provider Support](/docs/ci-providers).
