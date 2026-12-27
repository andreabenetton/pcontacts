// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.feature.settings

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A batch of deletions held for the user's confirmation (ADR-0017, 2026-12-24). */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelHeldDeletesTest {

    /** Eleven held, one still in its grace hour. */
    private fun heldBatch() =
        List(11) { PendingDelete("ct-$it", 1000L, held = true, outboxId = it + 1L) } +
            PendingDelete("fresh", 9000L, outboxId = FRESH_ROW)

    @Test fun confirming_a_held_batch_of_deletions_stores_the_confirmation_and_syncs() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val confirmations = mutableListOf<List<Long>>()
        var syncs = 0
        val cancelled = mutableListOf<String>()
        val vm = SettingsViewModel(
            syncNow = {
                syncs++
                SettingsActionResult.Success("requested")
            },
            signOut = { error("not used") },
            queryPendingDeletes = { heldBatch() },
            cancelDelete = { cancelled += it },
            confirmHeldDeletes = { confirmations += it },
            scope = TestScope(dispatcher),
            workDispatcher = dispatcher
        )
        advanceUntilIdle()

        vm.confirmHeldDeletes()
        advanceUntilIdle()

        // Review 2026-12-27 (B): the approval names the rows shown as held, not "all up to now".
        val elevenHeldRows = listOf((1L..11L).toList())
        assertEquals("without the one still in its grace hour", elevenHeldRows, confirmations)
        assertEquals(1, syncs)
        assertTrue("confirming cancels nothing", cancelled.isEmpty())
    }

    @Test fun keeping_a_held_batch_cancels_the_held_deletions_only_and_syncs() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var confirmations = 0
        var syncs = 0
        val cancelled = mutableListOf<String>()
        val vm = SettingsViewModel(
            syncNow = {
                syncs++
                SettingsActionResult.Success("requested")
            },
            signOut = { error("not used") },
            queryPendingDeletes = { heldBatch() },
            cancelDelete = { cancelled += it },
            confirmHeldDeletes = { confirmations++ },
            scope = TestScope(dispatcher),
            workDispatcher = dispatcher
        )
        advanceUntilIdle()

        vm.keepHeldDeletes()
        advanceUntilIdle()

        assertEquals(List(11) { "ct-$it" }, cancelled)
        assertEquals("the deletion still in its grace hour is not touched", false, "fresh" in cancelled)
        assertEquals(0, confirmations)
        assertEquals(1, syncs)
    }

    private companion object {
        const val FRESH_ROW = 99L
    }
}
