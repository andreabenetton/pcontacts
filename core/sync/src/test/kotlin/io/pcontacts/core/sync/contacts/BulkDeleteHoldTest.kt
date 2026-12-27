// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.sync.contacts

import io.pcontacts.core.protoncontacts.ContactSerializer
import io.pcontacts.core.protoncontacts.DecryptedContact
import io.pcontacts.core.storage.InMemoryMergeBaseStore
import io.pcontacts.core.storage.db.entity.OutboxEntity
import io.pcontacts.core.sync.contacts.merge.MergeBaseCodec
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * More than ten deletions due at once wait for the user (ADR-0017, 2026-12-24). Review
 * 2026-12-24: after the grace hour every queued deletion went to Proton, however many there
 * were and with nobody told, and a deletion on Proton cannot be undone.
 */
class BulkDeleteHoldTest {

    private val queuedAt = 1_700_000_000_000L
    private val afterGrace = queuedAt + ContactWriteEngine.GRACE_PERIOD_MS + 1

    private fun delete(n: Int, createdAt: Long = queuedAt, id: String = "ct-$n") = OutboxEntity(
        id = n.toLong(),
        protonContactId = id,
        opType = OutboxEntity.OpType.DELETE,
        payloadHash = "",
        createdAt = createdAt
    )

    private suspend fun push(
        outbox: WriteFakeOutboxDao,
        api: WriteFakeApi = WriteFakeApi(),
        now: Long = afterGrace
    ): WriteReport = ContactWriteEngine(
        contactsApi = api,
        serializer = ContactSerializer(encryptOp = { error("a delete encrypts nothing") }),
        outboxDao = outbox,
        contactMapDao = WriteFakeContactMapDao(),
        // Every contact is on Proton as it was at the last sync: the check before a delete passes.
        mergeBases = InMemoryMergeBaseStore().also { bases ->
            outbox.entries.values.forEach { entry ->
                MergeBaseCodec.save(bases, entry.protonContactId, unchanged(entry.protonContactId))
            }
        },
        fetchServerContact = { unchanged(it) },
        holdBulkDeletes = true,
        clock = { now }
    ).push()

    private fun unchanged(id: String) = DecryptedContact(
        protonContactId = id,
        protonUid = null,
        fullName = "Alice",
        emails = emptyList(),
        verified = true,
        cardCount = 2,
        unverifiedCardCount = 0
    )

    private suspend fun outboxOf(vararg entries: OutboxEntity) = WriteFakeOutboxDao().also { dao ->
        entries.forEach { dao.insert(it) }
    }

    @Test fun eleven_deletions_due_at_once_are_held_and_none_is_sent() = runTest {
        val api = WriteFakeApi()
        val outbox = outboxOf(*Array(11) { delete(it + 1) })

        val report = push(outbox, api)

        assertEquals(11, report.heldDeletes)
        assertEquals(0, report.deleted)
        assertNull(api.lastDeleteRequest)
        assertEquals("they stay queued", 11, outbox.entries.size)
    }

    @Test fun the_held_deletions_go_once_the_user_has_confirmed_them() = runTest {
        val api = WriteFakeApi()
        val outbox = outboxOf(*Array(11) { delete(it + 1) })
        push(outbox, api)

        BulkDeleteGuard.approve(outbox, outbox.entries.keys.toList(), afterGrace)
        val report = push(outbox, api)

        assertEquals(0, report.heldDeletes)
        assertEquals(11, report.deleted)
        assertTrue(outbox.entries.isEmpty())
    }

    @Test fun a_held_batch_stays_held_when_one_of_its_deletions_is_cancelled() = runTest {
        // Review 2026-12-27 (B): counted again on the next run, ten was no batch, and they went.
        val api = WriteFakeApi()
        val outbox = outboxOf(*Array(11) { delete(it + 1) })
        push(outbox, api)

        outbox.deleteById(outbox.entries.keys.first())
        val report = push(outbox, api)

        assertEquals(10, report.heldDeletes)
        assertNull("none of the ten is sent unasked", api.lastDeleteRequest)
        assertEquals(10, outbox.entries.size)
    }

    @Test fun a_keep_all_stopped_after_its_first_contact_leaves_the_rest_held() = runTest {
        // No run had recorded the hold yet: the Settings card showed it from the count alone.
        val api = WriteFakeApi()
        val outbox = outboxOf(*Array(11) { delete(it + 1) })

        cancelPendingDelete(WriteFakeContactMapDao(), outbox, "ct-1", afterGrace) { 1 }
        val report = push(outbox, api)

        assertEquals(10, report.heldDeletes)
        assertNull(api.lastDeleteRequest)
    }

    @Test fun an_approval_covers_the_deletions_shown_and_no_other() = runTest {
        // The eleven shown are approved while eleven more are still in their grace hour.
        val young = afterGrace - 5
        val outbox = outboxOf(*Array(11) { delete(it + 1) }, *Array(11) { delete(it + 30, createdAt = young) })
        val shown = BulkDeleteGuard.hold(outbox, afterGrace).map { it.id }
        assertEquals(11, shown.size)

        BulkDeleteGuard.approve(outbox, shown, afterGrace)
        val sent = push(outbox)
        val later = push(outbox, now = young + ContactWriteEngine.GRACE_PERIOD_MS + 1)

        assertEquals(11, sent.deleted)
        assertEquals("the younger eleven were never shown: they wait for their own answer", 11, later.heldDeletes)
        assertEquals(0, later.deleted)
    }

    @Test fun an_approval_does_not_cover_a_row_that_was_not_held() = runTest {
        val outbox = outboxOf(*Array(3) { delete(it + 1) })

        BulkDeleteGuard.approve(outbox, outbox.entries.keys.toList(), afterGrace)

        assertTrue(outbox.entries.values.all { it.payloadHash == "" })
    }

    @Test fun a_delete_anyway_counts_as_one_of_the_batch_and_is_held_with_it() = runTest {
        val confirmed = delete(40).copy(payloadHash = OutboxEntity.CONFIRMED_DELETE)
        val outbox = outboxOf(*Array(10) { delete(it + 1) }, confirmed)

        val report = push(outbox)

        assertEquals(11, report.heldDeletes)
        assertTrue(outbox.entries.values.all { it.payloadHash == OutboxEntity.HELD_DELETE })
    }

    @Test fun ten_deletions_go_without_a_question() = runTest {
        val outbox = outboxOf(*Array(10) { delete(it + 1) })

        val report = push(outbox)

        assertEquals(0, report.heldDeletes)
        assertEquals(10, report.deleted)
    }

    @Test fun a_confirmation_does_not_cover_deletions_made_after_it() = runTest {
        val outbox = outboxOf(*Array(11) { delete(it + 1) })
        BulkDeleteGuard.approve(outbox, outbox.entries.keys.toList(), afterGrace)
        push(outbox)
        val later = afterGrace + 10
        repeat(11) { outbox.insert(delete(it + 50, createdAt = later)) }

        val report = push(outbox, now = later + ContactWriteEngine.GRACE_PERIOD_MS + 1)

        assertEquals(11, report.heldDeletes)
    }

    @Test fun other_changes_are_sent_while_the_deletions_wait() = runTest {
        val api = WriteFakeApi()
        val unsent = delete(12, id = LOCAL_ID_PREFIX + "7")
        val outbox = outboxOf(*Array(11) { delete(it + 1) }, unsent)

        val report = push(outbox, api)

        assertEquals("the delete of a contact that never reached Proton is not held", 11, report.heldDeletes)
        assertTrue(outbox.entries.values.none { it.protonContactId == unsent.protonContactId })
    }

    @Test fun deletions_waiting_for_a_retry_count_toward_the_batch() = runTest {
        val api = WriteFakeApi()
        val retrying = Array(5) { delete(it + 20).copy(attempts = 1, nextAttemptAt = afterGrace + 60_000) }
        val outbox = outboxOf(*Array(6) { delete(it + 1) }, *retrying)

        val report = push(outbox, api)

        assertEquals(11, report.heldDeletes)
        assertNull("the six that are ready are not sent on their own", api.lastDeleteRequest)
    }

    @Test fun deletions_still_in_their_grace_hour_do_not_count() {
        val due = List(10) { delete(it + 1) }
        val fresh = List(5) { delete(it + 20, createdAt = afterGrace - 5) }

        assertTrue(BulkDeleteGuard.held(due + fresh, now = afterGrace).isEmpty())
        assertEquals(11, BulkDeleteGuard.held(due + delete(11), now = afterGrace).size)
    }
}
