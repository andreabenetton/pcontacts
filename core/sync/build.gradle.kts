// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "io.pcontacts.core.sync"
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
        // The OpenPGP code on a real Android runtime, against the vectors :core:crypto's JVM
        // tests use (a pure-JVM module cannot run on a device itself).
        getByName("androidTest") {
            java.directories.add("src/androidTest/kotlin")
            assets.directories.add("../crypto/src/test/resources")
        }
    }

    packaging {
        resources {
            // The test APK packs BouncyCastle's three jars, which ship identical files under
            // these paths; same rule as in :app.
            excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF", "META-INF/LICENSE.md")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.bundles.kotlinx.coroutines)
    implementation(project(":core:proton-api"))
    // HttpException for error classification in ContactWriteEngine.
    implementation(libs.retrofit)
    implementation(project(":core:crypto"))
    implementation(project(":core:storage"))
    implementation(project(":core:logging"))
    // ContactRow / RawContactOpIntent / ApplyResult appear in EmailSyncEngine's
    // public constructor surface; downstream :app callers (SyncBootstrap) need
    // them on their compile classpath → api scope.
    api(project(":core:contacts-writer"))
    // ContactProcessor / CardCryptoOp appear in the decrypt orchestrator's
    // public surface; same rationale as :core:contacts-writer above.
    api(project(":core:proton-contacts"))
    // implementation(libs.androidx.work.runtime.ktx)     — added when WorkManager scheduling lands.

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    // ContactDecryptBootstrapTest builds real PGP keys inline so the
    // end-to-end test exercises actual BouncyCastle crypto.
    testImplementation(libs.bundles.bouncycastle)

    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.junit)

    lintChecks(project(":tools:lint"))
}
