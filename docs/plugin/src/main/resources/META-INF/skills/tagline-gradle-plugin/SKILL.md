---
name: tagline-gradle-plugin
description: Set up and configure the Tagline Gradle plugin, resolve project versions from Git tags, read version details in Gradle builds, or wire CI and local release workflows.
---

# Tagline Gradle plugin

Tagline sets Gradle project versions from Git tags and provides a `:release` workflow for CI providers and local Git repositories. Use this skill when adding the plugin, adjusting versioning or release rules, migrating tag prefixes, or consuming resolved version metadata in build logic.

## Start with the defaults

Apply `pl.allegro.tech.build.tagline` in `settings.gradle.kts`. Prefer the defaults unless the user asks for a specific versioning policy. Tagline uses the highest matching SemVer tag with the `v` prefix, starts at `0.1.0` if no matching tag exists, and sets `project.version` for every project.

```kotlin
plugins {
    id("pl.allegro.tech.build.tagline") version "2.0.0"
}
```

Run `./gradlew -q currentVersion` to check the resolved version. The plugin requires Gradle 8+ and Java 21+.

## References

- For runnable setup and build-script snippets, read [references/examples.md](references/examples.md).
- For supported settings, defaults, and version metadata, read [references/api-reference.md](references/api-reference.md).

Keep changes limited to the requested behavior. Do not change tag conventions, release settings, or CI configuration without a user requirement. Do not run `release` or create/push Git tags unless explicitly asked.