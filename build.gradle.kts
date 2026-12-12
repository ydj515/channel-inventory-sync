import dev.detekt.gradle.Detekt
import kotlinx.kover.gradle.plugin.dsl.CoverageUnit

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.spring.dependency.management)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.detekt)
    alias(libs.plugins.kover)
}

group = "com.channelsync"
version = "0.1.0"
description = "Multi-channel reservation intake that prevents and detects overbooking"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    implementation(libs.spring.boot.starter.webmvc)
    implementation(libs.spring.boot.starter.jdbc)
    implementation(libs.spring.boot.starter.flyway)
    implementation(libs.spring.boot.starter.validation)
    implementation(libs.spring.boot.starter.thymeleaf)
    implementation(libs.flyway.database.postgresql)
    implementation(libs.jackson.module.kotlin)
    implementation(libs.kotlin.reflect)

    runtimeOnly(libs.postgresql)

    testImplementation(libs.spring.boot.starter.webmvc.test)
    testImplementation(libs.spring.boot.starter.jdbc.test)
    testImplementation(libs.spring.boot.starter.flyway.test)
    testImplementation(libs.spring.boot.testcontainers)
    testImplementation(libs.testcontainers.junit.jupiter)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.konsist)
    testRuntimeOnly(libs.junit.platform.launcher)
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict", "-Xannotation-default-target=param-property")
    }
}

ktlint {
    // ktlint-gradle turns libs.versions.ktlint into a group accessor; asProvider() reads the "ktlint" entry itself.
    version.set(libs.versions.ktlint.asProvider())
    ignoreFailures.set(false)
    outputToConsole.set(true)

    filter {
        exclude("**/generated/**")
    }
}

// buildUponDefaultConfig keeps every default rule active; config/detekt/detekt.yml only overrides them.
detekt {
    buildUponDefaultConfig = true
    config.setFrom(files("$rootDir/config/detekt/detekt.yml"))
    parallel = true
}

// Spring dependency management pins org.jetbrains.kotlin to the project version on every
// configuration; detekt must run on the compiler it was built with instead.
configurations
    .matching { it.name == "detekt" }
    .configureEach {
        resolutionStrategy.eachDependency {
            if (requested.group == "org.jetbrains.kotlin") {
                useVersion(
                    libs.versions.detekt.kotlin
                        .get(),
                )
            }
        }
    }

tasks.withType<Detekt>().configureEach {
    jvmTarget.set("21")
    reports {
        html.required.set(true)
        sarif.required.set(true)
    }
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // Konsist reads Kotlin sources, so source-only changes must invalidate the test task.
    inputs.files(fileTree("src/main/kotlin") { include("**/*.kt") })
    systemProperty("architecture.sources", file("src/main/kotlin").absolutePath)
}

// New-project thresholds from the dev-standards Kover guide.
kover {
    reports {
        filters {
            excludes {
                // Only the generated file facade holding main(): it just launches Spring and has no
                // behavior to test. ReservationApplication itself stays measured.
                classes("com.channelsync.reservation.ReservationApplicationKt")
            }
        }
        total {
            html {
                onCheck = true
            }
            xml {
                onCheck = true
            }
            verify {
                rule {
                    minBound(80, CoverageUnit.LINE)
                    minBound(70, CoverageUnit.BRANCH)
                }
            }
        }
    }
}

tasks.named("check") {
    dependsOn("ktlintCheck", "detektMain", "detektTest", "koverVerify")
}
