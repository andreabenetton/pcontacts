// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.storage.db

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.pcontacts.core.storage.db.dao.OutboxDao
import io.pcontacts.core.storage.db.dao.OutboxEnqueue
import io.pcontacts.core.storage.db.entity.OutboxEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A deletion held back as part of a large batch carries that on its outbox row, and an approval
 * names the rows it covers (ADR-0017, 2026-12-27). Counted again on every run and approved by a
 * timestamp, a batch lost its hold when one deletion was cancelled, and an approval covered
 * deletions the user had not been shown (review 2026-12-27).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class OutboxHeldDeletesTest {

    private lateinit var db: PcontactsDatabase
    private lateinit var outboxDao: OutboxDao

    @Before fun setUp() {
        db = DatabaseFactory.createInMemory(ApplicationProvider.getApplicationContext<Context>())
        outboxDao = db.outboxDao()
    }

    @After fun tearDown() {
        db.close()
    }

    private suspend fun queuedDelete(contactId: String, mark: String = ""): Long {
        outboxDao.enqueue(contactId, OutboxEntity.OpType.DELETE, mark, now = 1_000L)
        return outboxDao.findLive(contactId)!!.id
    }

    @Test fun holding_deletes_marks_plain_and_confirmed_ones_and_leaves_an_approved_one_as_it_is() = runTest {
        val plain = queuedDelete("ct-1")
        val confirmed = queuedDelete("ct-2", OutboxEntity.CONFIRMED_DELETE)
        val approved = queuedDelete("ct-4", OutboxEntity.APPROVED_DELETE)
        outboxDao.enqueue("ct-3", OutboxEntity.OpType.UPDATE, "h1", now = 1_000L)
        val edit = outboxDao.findLive("ct-3")!!.id

        outboxDao.holdDeletes(listOf(plain, confirmed, approved, edit))

        assertEquals(OutboxEntity.HELD_DELETE, outboxDao.findLive("ct-1")!!.payloadHash)
        val deleteAnyway = outboxDao.findLive("ct-2")!!.payloadHash
        assertEquals("a delete-anyway is one of the batch", OutboxEntity.HELD_DELETE, deleteAnyway)
        assertEquals(OutboxEntity.APPROVED_DELETE, outboxDao.findLive("ct-4")!!.payloadHash)
        assertEquals("an edit is never held", "h1", outboxDao.findLive("ct-3")!!.payloadHash)
    }

    @Test fun a_held_delete_stays_held_when_its_tombstone_is_read_again() = runTest {
        val id = queuedDelete("ct-1")
        outboxDao.holdDeletes(listOf(id))

        val result = outboxDao.enqueue("ct-1", OutboxEntity.OpType.DELETE, "", now = 9_000L)

        assertEquals(OutboxEnqueue.UNCHANGED, result)
        assertEquals(OutboxEntity.HELD_DELETE, outboxDao.findLive("ct-1")!!.payloadHash)
    }

    @Test fun approving_covers_only_the_held_rows_that_are_named() = runTest {
        val shown = queuedDelete("ct-1")
        val alsoHeld = queuedDelete("ct-2")
        val neverHeld = queuedDelete("ct-3")
        outboxDao.holdDeletes(listOf(shown, alsoHeld))

        outboxDao.approveHeldDeletes(listOf(shown, neverHeld))

        assertEquals(OutboxEntity.APPROVED_DELETE, outboxDao.findLive("ct-1")!!.payloadHash)
        val notNamed = outboxDao.findLive("ct-2")!!.payloadHash
        assertEquals("held, but not among the rows approved", OutboxEntity.HELD_DELETE, notNamed)
        assertEquals("named, but it was never held", "", outboxDao.findLive("ct-3")!!.payloadHash)
    }

    @Test fun a_deletion_taken_back_and_made_again_is_not_covered_by_the_earlier_approval() = runTest {
        val id = queuedDelete("ct-1")
        outboxDao.holdDeletes(listOf(id))
        // An edit cancels the delete; deleting again makes it a new deletion on the same row.
        outboxDao.enqueue("ct-1", OutboxEntity.OpType.UPDATE, "h1", now = 2_000L)
        outboxDao.enqueue("ct-1", OutboxEntity.OpType.DELETE, "", now = 3_000L)

        outboxDao.approveHeldDeletes(listOf(id))

        assertEquals("", outboxDao.findLive("ct-1")!!.payloadHash)
    }

    @Test fun holding_and_approving_take_more_ids_than_one_statement_binds() = runTest {
        val ids = (1..950).map { queuedDelete("ct-$it") }

        outboxDao.holdDeletes(ids)
        outboxDao.approveHeldDeletes(ids)

        assertEquals(950, outboxDao.listPendingDeletes().count { it.payloadHash == OutboxEntity.APPROVED_DELETE })
    }
}
