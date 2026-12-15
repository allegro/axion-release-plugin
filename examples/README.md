# Examples

Both examples apply Tagline in settings and expose the resolved version to project build scripts.

From the repository root, using an installed JDK 21 or newer supported by Gradle:

```sh
./gradlew -p examples/single-module currentVersion versionDetails generatePomFileForLibraryPublication
./gradlew -p examples/multi-module currentVersion versionDetails :library:versionDetails :library:generatePomFileForLibraryPublication
```

The commands print the resolved version and generate a properties file and Maven POM. Local runs use the enclosing Git repository; CI behavior is described in [CI Provider Support](../docs/src/content/docs/ci-providers.md).
