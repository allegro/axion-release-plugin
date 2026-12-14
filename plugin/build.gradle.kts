@file:Suppress("UnstableApiUsage")

plugins {
    `kotlin-dsl`
    `java-library`
    `maven-publish`
    id("com.coditory.integration-test") version "2.2.6"
}

version = "0.1.0-SNAPSHOT"

dependencies {
    api("com.github.zafarkhaja:java-semver:0.10.2")
    implementation("org.eclipse.jgit:org.eclipse.jgit:7.8.0.202609011348-r")
    implementation("tools.jackson.core:jackson-databind:3.2.2")
    integrationImplementation("com.squareup.okhttp3:mockwebserver3:5.5.1")
    integrationImplementation("org.jetbrains.kotlin:kotlin-test:2.3.21")
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(21))
}

testing {
    suites {
        named<JvmTestSuite>("test") {
            useKotlinTest("2.3.21")

            dependencies {
                implementation(project())
            }

            targets.configureEach {
                testTask.configure {
                    inputs.files(fileTree("../examples") {
                        include("**/*.gradle.kts", "**/gradle.properties")
                        exclude("**/build/**", "**/.gradle/**")
                    }).withPropertyName("exampleBuilds").withPathSensitivity(PathSensitivity.RELATIVE)
                }
            }
        }
    }
}

gradlePlugin {
    testSourceSets(sourceSets["integration"])
    plugins.create("tagline") {
        id = "pl.allegro.tech.build.tagline"
        implementationClass = "pl.allegro.tech.build.TaglinePlugin"
    }
}

