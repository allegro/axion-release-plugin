---
title: Migration guide
description: Move a basic Axion Release v1 build to Tagline with default settings.
group: Guide
order: 7
---

## From v1 to v2

For a basic v1 setup that uses `v`-prefixed SemVer tags and sets the same version on every project, start with Tagline's defaults.

Apply Tagline in `settings.gradle.kts`:

```kotlin
plugins {
    id("pl.allegro.tech.build.tagline") version "2.0.0"
}
```

Remove the v1 plugin application, default `scmVersion {}` configuration, and manual `project.version = scmVersion.version` assignment. Tagline reads existing tags such as `v1.2.3` and sets `project.version` on all projects automatically.

If your tags use another prefix, either configure `tagPrefix` in the [Configuration Reference](/docs/configuration) or pass `-Ptagline.oldPrefix=<prefix>` / `TAGLINE_OLD_PREFIX` on your first `./gradlew release` to migrate legacy tags (such as `xyz-1.2.3` or bare `1.2.3`) to `v1.2.4`; see [Build Scripts & Tasks](/docs/build-scripts#prefix-migration--forced-version-examples). For other custom v1 behavior—such as custom version rules, release hooks, or separate module versions—review the [versioning rules](/docs/how-versioning-works), [configuration](/docs/configuration), and [task integration](/docs/build-scripts); v1 settings do not transfer directly.

Before switching release automation, compare `./gradlew -q currentVersion` on a tagged commit and an untagged branch, and preview `./gradlew release -Ptagline.dryRun`. Tagline's defaults may resolve tags and decorate branch versions differently from your v1 configuration.