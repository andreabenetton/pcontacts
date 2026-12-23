// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.ksp)
}

android {
    namespace = "io.pcontacts.core.storage"
    compileSdk = libs.versions.android.compile.sdk.get().toInt()
    compileSdkMinor = libs.versions.android.compile.minor.get().toInt()

    defaultConfig {
        minSdk = libs.versions.android.min.sdk.get().toInt()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets {
        getByName("main") {
            java.directories.add("src/main/kotlin")
        }
        getByName("test") {
            java.directories.add("src/test/kotlin")
            assets.directories.add("schemas")
        }
        // The Keystore AEAD can only be exercised against a real AndroidKeyStore.
        getByName("androidTest") {
            java.directories.add("src/androidTest/kotlin")
        }
    }

    // Robolectric needs the merged manifest + resources on the test classpath
    // so it can boot a fake Android runtime and serve Room a Context.
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

// Room: export schemas to disk so MigrationTestHelper can diff v(N) → v(N+1).
// The JSON dumps live under :core:storage/schemas/ (1.json … 3.json);
// MigrationTest exercises every migration against them.
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    // ADR-0009: SecretStore seals every value with the Android Keystore
    // directly (KeystoreAesGcmKek); no androidx.security dependency.

    // ADR-0008: Room mapping store (ProtonID ↔ RawContactID, sync state).
    // 'api' because PcontactsDatabase extends RoomDatabase; downstream
    // consumers (e.g. :core:sync's SyncBootstrap) need that supertype
    // on their compile classpath even to *call* a DAO method.
    api(libs.bundles.room)
    ksp(libs.androidx.room.compiler)

    implementation(project(":core:logging"))

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.androidx.room.testing)

    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.junit)

    lintChecks(project(":tools:lint"))
}
