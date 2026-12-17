---
title: Configuration Cache
description: Use Tagline with Gradle's Configuration Cache.
group: Integration
order: 6
---

Tagline supports Gradle's Configuration Cache across both version resolution and `:release`. Gradle reuses the cached configuration when the commit, branch, CLI flags, and selected tags have not changed, and automatically invalidates the cache after `:release` publishes a new provider or local tag.

## Keeping Custom Tasks Compatible

For custom tasks, read version values from `tagline` during configuration. Do not access `project` or `tagline` inside `doFirst` or `doLast`.

See [Configuration-Cache Safe Custom Tasks](/docs/build-scripts#configuration-cache-safe-custom-tasks) for a complete `WriteProperties` example.
