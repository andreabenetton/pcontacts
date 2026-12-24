// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.logging

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProcessLogSinkTest {

    @After fun tearDown() = ProcessLogSink.install(NoOpSink)

    @Test fun records_are_swallowed_until_a_sink_is_installed_and_forwarded_after() {
        val records = mutableListOf<String>()
        val logger = RedactingLogger(tag = "Http", sink = ProcessLogSink)

        logger.warn { "before" }
        assertTrue(records.isEmpty())

        ProcessLogSink.install { _, tag, msg, _ -> records += "$tag: $msg" }
        logger.warn { "after" }

        assertEquals(listOf("Http: after"), records)
    }
}
