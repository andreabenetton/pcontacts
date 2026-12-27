// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.app.settings

import android.os.RemoteException
import io.pcontacts.core.logging.RedactingLogger
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A "keep" that cannot reach the contacts leaves its entry in the list and says why in the log;
 * it neither takes the screen down nor hides any other failure (review 2026-12-27, A).
 */
class UnlessContactsAreUnreachableTest {

    private val lines = mutableListOf<String>()
    private val logger = RedactingLogger(tag = "t", sink = { _, _, msg, _ -> lines += msg })

    @Test fun an_unreachable_provider_is_logged_and_does_not_throw() = runTest {
        unlessContactsAreUnreachable(logger, "keep") { throw RemoteException("no provider") }

        assertEquals(listOf("keep: the contacts could not be reached; nothing was changed"), lines)
    }

    @Test fun missing_contacts_access_is_logged_and_does_not_throw() = runTest {
        unlessContactsAreUnreachable(logger, "discard") { throw SecurityException("no permission") }

        assertEquals(listOf("discard: no access to the contacts; nothing was changed"), lines)
    }

    @Test fun any_other_failure_goes_up() = runTest {
        val failure = IllegalStateException("a bug")

        val thrown = runCatching { unlessContactsAreUnreachable(logger, "keep") { throw failure } }.exceptionOrNull()

        assertTrue(thrown === failure)
        assertTrue(lines.isEmpty())
    }

    @Test fun an_action_that_succeeds_logs_nothing() = runTest {
        var ran = false

        unlessContactsAreUnreachable(logger, "keep") { ran = true }

        assertTrue(ran)
        assertTrue(lines.isEmpty())
    }
}
