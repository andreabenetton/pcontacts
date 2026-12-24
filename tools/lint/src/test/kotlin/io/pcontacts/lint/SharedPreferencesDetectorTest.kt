// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.lint

import com.android.tools.lint.checks.infrastructure.LintDetectorTest
import com.android.tools.lint.checks.infrastructure.TestFile
import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.Issue

/** `LintDetectorTest` is JUnit 3: method names start with `test`. */
class SharedPreferencesDetectorTest : LintDetectorTest() {

    override fun getDetector(): Detector = SharedPreferencesDetector()
    override fun getIssues(): List<Issue> = listOf(SharedPreferencesDetector.ISSUE)

    private val contextStub: TestFile = java(
        """
        package android.content;
        public class Context {
            public static final int MODE_PRIVATE = 0;
            public Object getSharedPreferences(String name, int mode) { return null; }
        }
        """
    ).indented()

    private val preferenceManagerStub: TestFile = java(
        """
        package android.preference;
        public class PreferenceManager {
            public static Object getDefaultSharedPreferences(android.content.Context context) { return null; }
        }
        """
    ).indented()

    fun testFlagsAPreferencesFileOpenedInAFeatureModule() {
        lint().files(
            contextStub,
            kotlin(
                """
                package io.pcontacts.feature.settings
                import android.content.Context
                class Sneaky(context: Context) {
                    val prefs = context.getSharedPreferences("tokens", Context.MODE_PRIVATE)
                }
                """
            ).indented()
        )
            .issues(SharedPreferencesDetector.ISSUE)
            .run()
            .expectErrorCount(1)
    }

    fun testFlagsTheDefaultPreferencesAndJavaCallers() {
        lint().files(
            contextStub,
            preferenceManagerStub,
            java(
                """
                package io.pcontacts.app;
                import android.content.Context;
                import android.preference.PreferenceManager;
                class Sneaky {
                    Object a(Context c) { return PreferenceManager.getDefaultSharedPreferences(c); }
                    Object b(Context c) { return c.getSharedPreferences("x", 0); }
                }
                """
            ).indented()
        )
            .issues(SharedPreferencesDetector.ISSUE)
            .run()
            .expectErrorCount(2)
    }

    fun testAllowsTheStorageModule() {
        lint().files(
            contextStub,
            kotlin(
                """
                package io.pcontacts.core.storage
                import android.content.Context
                class Store(context: Context) {
                    val prefs = context.getSharedPreferences("pcontacts_auth_v2", Context.MODE_PRIVATE)
                }
                """
            ).indented(),
            kotlin(
                """
                package io.pcontacts.core.storage.db
                import android.content.Context
                class Flags(context: Context) {
                    val prefs = context.getSharedPreferences("flags", Context.MODE_PRIVATE)
                }
                """
            ).indented()
        )
            .issues(SharedPreferencesDetector.ISSUE)
            .run()
            .expectClean()
    }

    fun testAPackageThatOnlyStartsLikeTheStorageModuleIsNotExempt() {
        lint().files(
            contextStub,
            kotlin(
                """
                package io.pcontacts.core.storagex
                import android.content.Context
                class Store(context: Context) {
                    val prefs = context.getSharedPreferences("x", Context.MODE_PRIVATE)
                }
                """
            ).indented()
        )
            .issues(SharedPreferencesDetector.ISSUE)
            .run()
            .expectErrorCount(1)
    }

    fun testAMethodOfOurOwnWithTheSameNameIsLeftAlone() {
        lint().files(
            kotlin(
                """
                package io.pcontacts.feature.settings
                class Screen {
                    fun getPreferences(mode: Int): List<String> = emptyList()
                    fun show() = getPreferences(0)
                }
                """
            ).indented()
        )
            .issues(SharedPreferencesDetector.ISSUE)
            .run()
            .expectClean()
    }
}
