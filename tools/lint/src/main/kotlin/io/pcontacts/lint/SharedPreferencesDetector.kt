// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.lint

import com.android.tools.lint.client.api.UElementHandler
import com.android.tools.lint.detector.api.Category
import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.Implementation
import com.android.tools.lint.detector.api.Issue
import com.android.tools.lint.detector.api.JavaContext
import com.android.tools.lint.detector.api.Scope
import com.android.tools.lint.detector.api.Severity
import com.android.tools.lint.detector.api.SourceCodeScanner
import org.jetbrains.uast.UCallExpression
import org.jetbrains.uast.UElement
import org.jetbrains.uast.getContainingUFile

/**
 * Enforces ADR-0009: a `SharedPreferences` file is opened only in `:core:storage`
 * (`io.pcontacts.core.storage`), where every secret is sealed under the Keystore key before
 * it is written. Any other module goes through `SecretStore` or `UserPreferences`.
 *
 * The rule the project instructions named was never written (review 2026-12-24); this is it.
 * It matches the three method names Android opens a preferences file with. A call that
 * resolves to a class of our own is left alone; one that does not resolve is reported, so an
 * unresolved call cannot slip through.
 *
 * Fires at severity ERROR — fails the build.
 */
class SharedPreferencesDetector : Detector(), SourceCodeScanner {

    override fun getApplicableUastTypes(): List<Class<out UElement>> = listOf(UCallExpression::class.java)

    override fun createUastHandler(context: JavaContext): UElementHandler = object : UElementHandler() {
        override fun visitCallExpression(node: UCallExpression) {
            if (node.methodName !in OPENERS) return
            // A method of our own that merely shares the name is not Android's.
            val owner = node.resolve()?.containingClass?.qualifiedName
            if (owner != null && !owner.startsWith("android.") && !owner.startsWith("androidx.")) return
            val pkg = node.getContainingUFile()?.packageName.orEmpty()
            if (pkg == STORAGE_PACKAGE || pkg.startsWith("$STORAGE_PACKAGE.")) return
            context.report(
                issue = ISSUE,
                scope = node,
                location = context.getLocation(node),
                message = "A SharedPreferences file is opened only in :core:storage. " +
                    "Use `SecretStore` or `UserPreferences` (ADR-0009)."
            )
        }
    }

    companion object {
        private const val STORAGE_PACKAGE = "io.pcontacts.core.storage"

        /** Context.getSharedPreferences, PreferenceManager.getDefaultSharedPreferences, Activity.getPreferences. */
        private val OPENERS = setOf("getSharedPreferences", "getDefaultSharedPreferences", "getPreferences")

        val ISSUE: Issue = Issue.create(
            id = "PcontactsSharedPreferences",
            briefDescription = "SharedPreferences opened outside :core:storage",
            explanation = """
                ADR-0009 keeps every secret behind the `SecretStore` interface in
                `:core:storage`, sealed under the Keystore AEAD key before it reaches a
                preferences file. A preferences file opened anywhere else is a place where a
                token, a passphrase or key material can be written in the clear.

                Use `SecretStore` for secrets and `UserPreferences` for settings; both live in
                `io.pcontacts.core.storage`.
            """.trimIndent(),
            category = Category.SECURITY,
            priority = 10,
            severity = Severity.ERROR,
            implementation = Implementation(
                SharedPreferencesDetector::class.java,
                Scope.JAVA_FILE_SCOPE
            )
        )
    }
}
