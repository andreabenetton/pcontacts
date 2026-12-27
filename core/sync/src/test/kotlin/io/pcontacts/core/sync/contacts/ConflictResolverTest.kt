// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.sync.contacts

import android.os.RemoteException
import io.pcontacts.core.storage.db.dao.ContactMapDao
import io.pcontacts.core.storage.db.dao.OutboxDao
import io.pcontacts.core.storage.db.entity.ContactMapEntity
import io.pcontacts.core.storage.db.entity.OutboxEntity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConflictResolverTest {

    private val contactMap = WriteFakeContactMapDao()
    private val outbox = WriteFakeOutboxDao()

    private var inTransaction = false
    private val writesOutside = mutableListOf<String>()
    private var transactions = 0

    /** Notes a write made outside the transaction. */
    private fun write(name: String) {
        if (!inTransaction) writesOutside += name
    }

    /** The resolver under test, over DAOs that check each of its writes for the one transaction. */
    private suspend fun resolveConflict(
        map: WriteFakeContactMapDao,
        box: WriteFakeOutboxDao,
        id: String,
        useLocal: Boolean,
        now: Long
    ) {
        val guardedMap = object : ContactMapDao by map {
            override suspend fun resolveConflict(id: String) = map.resolveConflict(id).also { write("resolveConflict") }
            override suspend fun deleteByProtonId(id: String) = map.deleteByProtonId(id).also { write("deleteMapping") }
            override suspend fun upsert(entry: ContactMapEntity) = map.upsert(entry).also { write("upsert") }
            override suspend fun forceRefetch(id: String) = map.forceRefetch(id).also { write("forceRefetch") }
        }
        val guardedBox = object : OutboxDao by box {
            override suspend fun deleteByContact(contactId: String) =
                box.deleteByContact(contactId).also { write("deleteQueued") }

            override suspend fun enqueue(contactId: String, opType: Int, payloadHash: String, now: Long) =
                box.enqueue(contactId, opType, payloadHash, now).also { write("enqueue") }
        }
        resolveConflict(guardedMap, guardedBox, id, useLocal, now) { block ->
            transactions++
            inTransaction = true
            try {
                block()
            } finally {
                inTransaction = false
            }
        }
        // Review 2026-12-24: the steps were separate writes; a stop between them orphaned the contact.
        assertEquals("writes outside the transaction", emptyList<String>(), writesOutside)
        assertEquals(1, transactions)
        transactions = 0
    }

    private suspend fun conflicted() {
        contactMap.upsert(
            ContactMapEntity(
                protonContactId = "ct-1",
                protonUid = null,
                androidRawContactId = 100L,
                modifyTime = 500L,
                contentHash = "v2:abc",
                isVerified = true,
                deleted = false,
                syncStatus = ContactMapEntity.Status.CONFLICT,
                lastError = "conflict: fullName",
                lastSyncedAt = 1L
            )
        )
    }

    @Test fun use_local_clears_the_conflict_and_queues_a_force_update() = runTest {
        conflicted()

        resolveConflict(contactMap, outbox, "ct-1", useLocal = true, now = 10L)

        val mapping = contactMap.findByProtonId("ct-1")!!
        assertEquals(ContactMapEntity.Status.CLEAN, mapping.syncStatus)
        assertNull(mapping.lastError)
        val live = outbox.findLive("ct-1")!!
        assertEquals(OutboxEntity.OpType.FORCE_UPDATE, live.opType)
        assertEquals("", live.payloadHash)
    }

    @Test fun removed_on_this_phone_and_use_local_queues_a_proton_delete() = runTest {
        conflicted()
        contactMap.markConflict("ct-1", LOCAL_REMOVED_CONFLICT)

        resolveConflict(contactMap, outbox, "ct-1", useLocal = true, now = 10L)

        assertEquals(OutboxEntity.OpType.DELETE, outbox.findLive("ct-1")!!.opType)
        assertNull(contactMap.findByProtonId("ct-1")!!.lastError)
    }

    @Test fun removed_on_this_phone_and_use_server_marks_the_contact_for_a_refetch() = runTest {
        conflicted()
        contactMap.markConflict("ct-1", LOCAL_REMOVED_CONFLICT)

        resolveConflict(contactMap, outbox, "ct-1", useLocal = false, now = 10L)

        assertNull(outbox.findLive("ct-1"))
        val mapping = contactMap.findByProtonId("ct-1")!!
        assertEquals("", mapping.contentHash)
        assertEquals(ContactMapEntity.Status.CLEAN, mapping.syncStatus)
    }

    @Test fun edited_on_proton_after_a_delete_here_and_use_local_deletes_anyway() = runTest {
        conflicted()
        contactMap.markConflict("ct-1", SERVER_EDITED_CONFLICT)

        val now = 10 * ContactWriteEngine.GRACE_PERIOD_MS
        resolveConflict(contactMap, outbox, "ct-1", useLocal = true, now = now)

        val queued = outbox.findLive("ct-1")!!
        assertEquals(OutboxEntity.OpType.DELETE, queued.opType)
        // The user has just confirmed it: the delete goes on the next run, no second grace hour.
        assertTrue(queued.createdAt + ContactWriteEngine.GRACE_PERIOD_MS <= now)
    }

    @Test fun a_delete_the_user_confirms_is_marked_as_confirmed() = runTest {
        conflicted()
        contactMap.markConflict("ct-1", SERVER_EDITED_CONFLICT)

        resolveConflict(contactMap, outbox, "ct-1", useLocal = true, now = 10L)

        assertEquals(OutboxEntity.CONFIRMED_DELETE, outbox.findLive("ct-1")!!.payloadHash)
    }

    @Test fun a_delete_that_could_not_be_checked_and_use_local_deletes_anyway() = runTest {
        conflicted()
        contactMap.markConflict("ct-1", UNCHECKED_DELETE_CONFLICT)

        val now = 10 * ContactWriteEngine.GRACE_PERIOD_MS
        resolveConflict(contactMap, outbox, "ct-1", useLocal = true, now = now)

        val queued = outbox.findLive("ct-1")!!
        assertEquals(OutboxEntity.OpType.DELETE, queued.opType)
        assertEquals(OutboxEntity.CONFIRMED_DELETE, queued.payloadHash)
        assertTrue(queued.createdAt + ContactWriteEngine.GRACE_PERIOD_MS <= now)
        assertNull(contactMap.findByProtonId("ct-1")!!.lastError)
    }

    @Test fun a_delete_that_could_not_be_checked_and_use_server_keeps_it() = runTest {
        conflicted()
        contactMap.markConflict("ct-1", UNCHECKED_DELETE_CONFLICT)

        resolveConflict(contactMap, outbox, "ct-1", useLocal = false, now = 10L)

        assertNull(outbox.findLive("ct-1"))
        assertEquals("", contactMap.findByProtonId("ct-1")!!.contentHash)
    }

    @Test fun edited_on_proton_after_a_delete_here_and_use_server_keeps_it() = runTest {
        conflicted()
        contactMap.markConflict("ct-1", SERVER_EDITED_CONFLICT)

        resolveConflict(contactMap, outbox, "ct-1", useLocal = false, now = 10L)

        assertNull(outbox.findLive("ct-1"))
        assertEquals("", contactMap.findByProtonId("ct-1")!!.contentHash)
    }

    @Test fun keeping_a_contact_deleted_here_brings_its_row_back_before_the_answer_is_recorded() = runTest {
        // Review 2026-12-27 (A): recorded first, the answer removed the question that held the
        // deletion back while the tombstone was still there to be queued as a deletion again.
        for (reason in listOf(SERVER_EDITED_CONFLICT, UNCHECKED_DELETE_CONFLICT)) {
            conflicted()
            contactMap.markConflict("ct-1", reason)
            var questionAtRestore: String? = null

            answerConflict(
                contactMap,
                outbox,
                "ct-1",
                useLocal = false,
                now = 10L,
                restoreTombstones = {
                    questionAtRestore = contactMap.findByProtonId(it)!!.lastError
                    1
                }
            ) { it() }

            assertEquals("the question is still open while the row is restored", reason, questionAtRestore)
            assertNull(contactMap.findByProtonId("ct-1")!!.lastError)
            assertEquals("Proton's copy is fetched again", "", contactMap.findByProtonId("ct-1")!!.contentHash)
        }
    }

    @Test fun when_the_row_cannot_be_brought_back_the_question_stays_open() = runTest {
        conflicted()
        contactMap.markConflict("ct-1", SERVER_EDITED_CONFLICT)

        val thrown = runCatching {
            answerConflict(
                contactMap,
                outbox,
                "ct-1",
                useLocal = false,
                now = 10L,
                restoreTombstones = { throw RemoteException("no provider") }
            ) { it() }
        }.exceptionOrNull()

        assertTrue(thrown is RemoteException)
        val mapping = contactMap.findByProtonId("ct-1")!!
        assertEquals(SERVER_EDITED_CONFLICT, mapping.lastError)
        assertEquals(ContactMapEntity.Status.CONFLICT, mapping.syncStatus)
        assertEquals("v2:abc", mapping.contentHash)
    }

    @Test fun only_keeping_a_contact_deleted_here_restores_a_row() = runTest {
        val restored = mutableListOf<String>()
        val restore: suspend (String) -> Int = {
            restored += it
            1
        }
        conflicted()
        contactMap.markConflict("ct-1", SERVER_EDITED_CONFLICT)
        answerConflict(contactMap, outbox, "ct-1", useLocal = true, now = 10L, restore) { it() }
        conflicted()
        answerConflict(contactMap, outbox, "ct-1", useLocal = false, now = 10L, restore) { it() }

        assertTrue("delete anyway, and an edit conflict, restore nothing", restored.isEmpty())
    }

    @Test fun deleted_on_proton_and_use_local_re_keys_the_row_and_queues_a_create() = runTest {
        conflicted()
        contactMap.markConflict("ct-1", SERVER_DELETED_CONFLICT)
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, "v2:local", 5L)
        outbox.findLive("ct-1")!!.let { outbox.quarantine(it.id, "HTTP 404") }

        resolveConflict(contactMap, outbox, "ct-1", useLocal = true, now = 10L)

        assertNull(contactMap.findByProtonId("ct-1"))
        val mapping = contactMap.findByProtonId("local-100")!!
        assertEquals(100L, mapping.androidRawContactId)
        assertEquals(ContactMapEntity.Status.CLEAN, mapping.syncStatus)
        assertNull(mapping.lastError)
        assertTrue(outbox.findByContact("ct-1").isEmpty())
        val queued = outbox.findLive("local-100")!!
        assertEquals(OutboxEntity.OpType.CREATE, queued.opType)
    }

    @Test fun deleted_on_proton_and_use_server_clears_every_queued_row_so_the_pull_can_delete() = runTest {
        conflicted()
        contactMap.markConflict("ct-1", SERVER_DELETED_CONFLICT)
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, "v2:local", 5L)
        outbox.findLive("ct-1")!!.let { outbox.quarantine(it.id, "HTTP 404") }

        resolveConflict(contactMap, outbox, "ct-1", useLocal = false, now = 10L)

        val mapping = contactMap.findByProtonId("ct-1")!!
        assertEquals(ContactMapEntity.Status.CLEAN, mapping.syncStatus)
        assertNull(mapping.lastError)
        assertTrue(outbox.findByContact("ct-1").isEmpty())
    }

    @Test fun use_server_drops_the_live_row_and_forces_the_next_pull_to_rewrite() = runTest {
        conflicted()
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, "v2:local", 5L)

        resolveConflict(contactMap, outbox, "ct-1", useLocal = false, now = 10L)

        val mapping = contactMap.findByProtonId("ct-1")!!
        assertEquals(ContactMapEntity.Status.CLEAN, mapping.syncStatus)
        assertEquals(0L, mapping.modifyTime)
        assertEquals("", mapping.contentHash)
        assertNull(outbox.findLive("ct-1"))
    }
}
