// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.android.lint)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// ADR-0015: the SensitiveLog rule runs here too. A pure-JVM module has no Android Lint of
// its own, so the rule never saw this module (review 2026-12-24); only that rule is run.
lint {
    checkOnly += "PcontactsSensitiveLog"
    abortOnError = true
}

dependencies {
    lintChecks(project(":tools:lint"))
    testImplementation(libs.junit)
}

// Pure-JVM module per ADR-0011 (testable without an emulator). The Android
// logcat bridge lives in :app under io.pcontacts.app.logging; the
// PcontactsSensitiveLog rule exempts both that package and this one.
// Android Lint isn't run on pure-JVM modules; the detekt equivalent for
// this module lands when its source surface grows beyond the redacting
// logger.
