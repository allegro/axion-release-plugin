@file:Suppress("UnstableApiUsage")

import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent

plugins {
    `kotlin-dsl`
    `java-library`
    `maven-publish`
    id("com.coditory.integration-test") version "2.2.6"
}

version = "0.1.0-SNAPSHOT"

dependencies {
    api("com.github.zafarkhaja:java-semver:0.10.2")
    implementation("org.eclipse.jgit:org.eclipse.jgit:7.8.1.202611041320-r")
    implementation("tools.jackson.core:jackson-databind:3.3.0")
    integrationImplementation("com.squareup.okhttp3:mockwebserver3:5.5.1")
    integrationImplementation("org.jetbrains.kotlin:kotlin-test:2.5.0")
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(21))
}

testing {
    suites {
        named<JvmTestSuite>("test") {
            useKotlinTest("2.5.0")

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

tasks.named<Test>("test") {
    systemProperty("junit.jupiter.execution.parallel.enabled", "true")
    systemProperty("junit.jupiter.execution.parallel.mode.default", "concurrent")
    systemProperty("junit.jupiter.execution.parallel.config.strategy", "fixed")
    systemProperty("junit.jupiter.execution.parallel.config.fixed.parallelism", "4")
}

tasks.withType<Test>().configureEach {
    systemProperty("junit.jupiter.execution.timeout.default", "20s")
    testLogging {
        events(TestLogEvent.FAILED)
        exceptionFormat = TestExceptionFormat.FULL
        showExceptions = true
        showCauses = true
        showStackTraces = true
        showStandardStreams = true
    }
}

