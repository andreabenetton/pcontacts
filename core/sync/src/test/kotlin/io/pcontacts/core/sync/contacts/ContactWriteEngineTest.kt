// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.sync.contacts

import android.accounts.Account
import io.pcontacts.core.contactswriter.ContactPhoto
import io.pcontacts.core.contactswriter.ContactRow
import io.pcontacts.core.contactswriter.ContactsProviderUnavailableException
import io.pcontacts.core.contactswriter.DirtyContact
import io.pcontacts.core.logging.RedactingLogger
import io.pcontacts.core.proton.api.contacts.BulkDeleteRequest
import io.pcontacts.core.proton.api.contacts.BulkDeleteResponse
import io.pcontacts.core.proton.api.contacts.ContactCardBundle
import io.pcontacts.core.proton.api.contacts.ContactCardDto
import io.pcontacts.core.proton.api.contacts.ContactDto
import io.pcontacts.core.proton.api.contacts.ContactEmailDto
import io.pcontacts.core.proton.api.contacts.ContactEmailsPageResponse
import io.pcontacts.core.proton.api.contacts.ContactMetadataDto
import io.pcontacts.core.proton.api.contacts.ContactsPageResponse
import io.pcontacts.core.proton.api.contacts.CreateContactResponseBody
import io.pcontacts.core.proton.api.contacts.CreateContactResponseItem
import io.pcontacts.core.proton.api.contacts.CreateContactsRequest
import io.pcontacts.core.proton.api.contacts.CreateContactsResponse
import io.pcontacts.core.proton.api.contacts.DeleteResponseBody
import io.pcontacts.core.proton.api.contacts.DeleteResponseItem
import io.pcontacts.core.proton.api.contacts.GetContactResponse
import io.pcontacts.core.proton.api.contacts.LabelContactEmailsRequest
import io.pcontacts.core.proton.api.contacts.LabelContactEmailsResponse
import io.pcontacts.core.proton.api.contacts.LabelResponseItem
import io.pcontacts.core.proton.api.contacts.ProtonContactsApi
import io.pcontacts.core.proton.api.contacts.UpdateContactRequest
import io.pcontacts.core.proton.api.contacts.UpdateContactResponse
import io.pcontacts.core.proton.api.http.AppVersionRejectedException
import io.pcontacts.core.proton.api.http.ProtonApiException
import io.pcontacts.core.proton.api.http.SessionRevokedException
import io.pcontacts.core.protoncontacts.CardCryptoOutcome
import io.pcontacts.core.protoncontacts.CardCryptoRequest
import io.pcontacts.core.protoncontacts.CardEncryptOp
import io.pcontacts.core.protoncontacts.CardEncryptOutcome
import io.pcontacts.core.protoncontacts.CardEncryptRequest
import io.pcontacts.core.protoncontacts.CardType
import io.pcontacts.core.protoncontacts.ContactDecrypter
import io.pcontacts.core.protoncontacts.ContactProcessor
import io.pcontacts.core.protoncontacts.ContactSerializer
import io.pcontacts.core.protoncontacts.DecryptedContact
import io.pcontacts.core.protoncontacts.DecryptedContactJson
import io.pcontacts.core.protoncontacts.DecryptedEmail
import io.pcontacts.core.protoncontacts.DecryptedPhone
import io.pcontacts.core.protoncontacts.DecryptedPhoto
import io.pcontacts.core.protoncontacts.PhotoHash
import io.pcontacts.core.protoncontacts.ProtonAdjustment
import io.pcontacts.core.storage.InMemoryMergeBaseStore
import io.pcontacts.core.storage.MergeBaseStore
import io.pcontacts.core.storage.db.dao.ContactMapDao
import io.pcontacts.core.storage.db.dao.OutboxDao
import io.pcontacts.core.storage.db.entity.ContactMapEntity
import io.pcontacts.core.storage.db.entity.OutboxEntity
import io.pcontacts.core.sync.contacts.encrypt.NoEncryptionKeyException
import io.pcontacts.core.sync.contacts.merge.MergeBaseCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException

// Covers the write engine's many outbox paths (create/update/delete,
// merge, quarantine, backoff) in one place; large by subject, not by drift.
@Suppress("LargeClass")
@OptIn(ExperimentalCoroutinesApi::class)
class ContactWriteEngineTest {

    private val passThrough: CardEncryptOp = { request ->
        when (request) {
            is CardEncryptRequest.SignOnly ->
                CardEncryptOutcome(data = request.plaintext, signature = "sig-signed")
            is CardEncryptRequest.EncryptAndSign ->
                CardEncryptOutcome(data = request.plaintext, signature = "sig-encrypted")
        }
    }

    private val serializer = ContactSerializer(encryptOp = passThrough)

    /** The user changed something on the phone, so the push has a change to carry. */
    private fun Map<String, DecryptedContact>.locallyEdited() =
        mapValues { it.value.copy(notes = listOf("local edit")) }

    private fun sampleContact(id: String) = DecryptedContact(
        protonContactId = id,
        protonUid = null,
        fullName = "Alice",
        emails = listOf(DecryptedEmail("alice@proton.me", isPrimary = true)),
        verified = true,
        cardCount = 2,
        unverifiedCardCount = 0
    )

    @Test fun push_with_empty_outbox_returns_noop_report() = runTest {
        val engine = newEngine()
        val report = engine.push()
        assertTrue(report.isNoOp())
        assertEquals(WriteReport.EMPTY, report)
    }

    @Test fun push_drains_update_entry_and_calls_PUT() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val contacts = mutableMapOf("ct-1" to sampleContact("ct-1"))

        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.insert(OutboxEntity(
            protonContactId = "ct-1",
            opType = OutboxEntity.OpType.UPDATE,
            payloadHash = "hash-v2",
            createdAt = 1_000_000L
        ))

        val bases = InMemoryMergeBaseStore()
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts.locallyEdited(),
            serverContacts = contacts,
            bases = contacts,
            mergeBases = bases
        )
        val report = engine.push()

        assertEquals(1, report.pushed)
        assertEquals(1, report.updated)
        assertEquals(0, report.created)
        assertEquals(0, report.deleted)
        assertEquals("ct-1", api.lastUpdateId)
        assertNotNull(api.lastUpdateRequest)
        assertTrue(outbox.entries.isEmpty())
        val mapping = contactMap.findByProtonId("ct-1")!!
        assertEquals(ContactMapEntity.Status.CLEAN, mapping.syncStatus)
        assertNull(mapping.lastKnownServerPayloadHash)
        assertNotNull("the pushed payload becomes the merge base", bases.load("ct-1"))
    }

    @Test fun push_drains_create_entry_and_calls_POST() = runTest {
        val api = WriteFakeApi().apply {
            createResponse = CreateContactsResponse(
                code = 1000,
                responses = listOf(
                    CreateContactResponseItem(
                        index = 0,
                        response = CreateContactResponseBody(
                            code = 1000,
                            contact = ContactDto(
                                id = "server-ct-1",
                                uid = "server-uid-1",
                                cards = emptyList()
                            )
                        )
                    )
                )
            )
        }
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val contacts = mutableMapOf("local-1" to sampleContact("local-1"))

        contactMap.upsert(sampleMapping("local-1", rawId = 200L))
        outbox.insert(OutboxEntity(
            protonContactId = "local-1",
            opType = OutboxEntity.OpType.CREATE,
            payloadHash = "hash-new",
            createdAt = 1_000_000L
        ))

        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts.locallyEdited(),
            serverContacts = contacts,
            bases = contacts
        )
        val report = engine.push()

        assertEquals(1, report.pushed)
        assertEquals(1, report.created)
        assertTrue(api.lastCreateRequest != null)
        assertTrue(outbox.entries.isEmpty())
        assertNull(contactMap.findByProtonId("local-1"))
        val serverMapping = contactMap.findByProtonId("server-ct-1")
        assertNotNull(serverMapping)
        assertEquals("server-uid-1", serverMapping!!.protonUid)
    }

    @Test fun push_respects_delete_grace_period() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()

        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.insert(OutboxEntity(
            protonContactId = "ct-1",
            opType = OutboxEntity.OpType.DELETE,
            payloadHash = "hash-del",
            createdAt = 1_700_000_000L
        ))

        val engine = newEngine(
            api,
            outbox,
            contactMap,
            clock = { 1_700_000_000L + 1_000L }
        )
        val report = engine.push()

        assertEquals(1, report.skippedGrace)
        assertEquals(0, report.deleted)
        assertNull(api.lastDeleteRequest)
        assertEquals(1, outbox.entries.size)
    }

    @Test fun push_executes_delete_after_grace_period() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()

        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.insert(OutboxEntity(
            protonContactId = "ct-1",
            opType = OutboxEntity.OpType.DELETE,
            payloadHash = "hash-del",
            createdAt = 1_700_000_000L
        ))

        val engine = newEngine(
            api,
            outbox,
            contactMap,
            clock = { 1_700_000_000L + ContactWriteEngine.GRACE_PERIOD_MS + 1L },
            serverContacts = mapOf("ct-1" to sampleContact("ct-1")),
            bases = mapOf("ct-1" to sampleContact("ct-1"))
        )
        val report = engine.push()

        assertEquals(1, report.pushed)
        assertEquals(1, report.deleted)
        assertNotNull(api.lastDeleteRequest)
        assertTrue(outbox.entries.isEmpty())
        assertNull(contactMap.findByProtonId("ct-1"))
    }

    /** A queued update of ct-1 whose request ends with [failure]; returns what push threw. */
    private suspend fun pushEndingWith(failure: Exception, outbox: WriteFakeOutboxDao): Throwable? {
        val api = WriteFakeApi().apply { failWith = failure }
        val contactMap = WriteFakeContactMapDao()
        val contacts = mutableMapOf("ct-1" to sampleContact("ct-1"))
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, "hash-v2", 1_000_000L)
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts.locallyEdited(),
            serverContacts = contacts,
            bases = contacts
        )
        return runCatching { engine.push() }.exceptionOrNull()
    }

    @Test fun push_ends_the_run_on_a_revoked_session_and_leaves_the_change_queued_as_it_was() = runTest {
        // Review 2026-12-24 (M1): it was one contact's network failure, with a backoff, and the
        // run went on to fail the same way for every other change.
        val outbox = WriteFakeOutboxDao()

        val thrown = pushEndingWith(SessionRevokedException(httpStatus = 401), outbox)

        assertTrue("the adapter must see it to ask for a sign-in", thrown is SessionRevokedException)
        val entry = outbox.entries.values.single()
        assertEquals("not this change's failure", 0, entry.attempts)
        assertNull(entry.lastError)
        assertFalse(entry.quarantined)
    }

    @Test fun push_ends_the_run_when_proton_refuses_the_client_version() = runTest {
        // Review 2026-12-24 (M2): an IOException, so it read as "network error" and was retried.
        val outbox = WriteFakeOutboxDao()

        val thrown = pushEndingWith(AppVersionRejectedException(5003), outbox)

        assertTrue("the adapter must see it to ask for an update", thrown is AppVersionRejectedException)
        assertEquals(0, outbox.entries.values.single().attempts)
    }

    @Test fun push_ends_the_run_when_the_contacts_provider_gives_no_answer() = runTest {
        // Review 2026-12-24 (M4): a row that could not be read is not a row that is gone, and the
        // change is not a failed one.
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, "hash-v2", 1_000_000L)
        val engine = ContactWriteEngine(
            contactsApi = WriteFakeApi(),
            serializer = serializer,
            outboxDao = outbox,
            contactMapDao = contactMap,
            readContactRow = { _, _ -> throw ContactsProviderUnavailableException() },
            fetchServerContact = { sampleContact("ct-1") },
            clock = { 2_000_000_000L }
        )

        val thrown = runCatching { engine.push() }.exceptionOrNull()

        assertTrue(thrown is ContactsProviderUnavailableException)
        val entry = outbox.entries.values.single()
        assertEquals(0, entry.attempts)
        assertFalse(entry.quarantined)
    }

    @Test fun push_refuses_to_write_a_contact_whose_proton_copy_has_a_card_it_cannot_read() = runTest {
        // Review 2026-12-24 (M3): the unknown card was skipped on the way in and dropped on the way out.
        for (op in listOf(OutboxEntity.OpType.UPDATE, OutboxEntity.OpType.FORCE_UPDATE)) {
            val api = WriteFakeApi()
            val outbox = WriteFakeOutboxDao()
            val contactMap = WriteFakeContactMapDao()
            val contacts = mutableMapOf("ct-1" to sampleContact("ct-1"))
            contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
            outbox.enqueue("ct-1", op, "hash-v2", 1_000_000L)
            val engine = newEngine(
                api,
                outbox,
                contactMap,
                contacts.locallyEdited(),
                serverContacts = contacts.mapValues { it.value.copy(unknownCardTypes = listOf(7)) },
                bases = contacts
            )

            val report = engine.push()

            assertNull("nothing is sent", api.lastUpdateId)
            assertEquals(1, report.quarantined)
            val entry = outbox.entries.values.single()
            assertTrue(entry.quarantined)
            assertEquals("Proton's copy has a card of type 7 this version cannot read", entry.lastError)
        }
    }

    @Test fun push_records_failure_with_backoff_on_5xx() = runTest {
        val api = WriteFakeApi().apply { failWith = http(503) }
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val contacts = mutableMapOf("ct-1" to sampleContact("ct-1"))

        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.insert(OutboxEntity(
            protonContactId = "ct-1",
            opType = OutboxEntity.OpType.UPDATE,
            payloadHash = "hash-v2",
            createdAt = 1_000_000L
        ))

        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts.locallyEdited(),
            serverContacts = contacts,
            bases = contacts,
            clock = { 2_000_000_000L }
        )
        val report = engine.push()

        assertEquals(1, report.failed)
        assertEquals(0, report.quarantined)
        val entry = outbox.entries.values.single()
        assertEquals(1, entry.attempts)
        assertTrue(entry.nextAttemptAt > 2_000_000_000L)
    }

    @Test fun push_quarantine_reason_carries_protons_code_from_the_error_body() = runTest {
        val api = WriteFakeApi().apply {
            failWith = http(400, """{"Code":2002,"Error":"UID Field is missing"}""")
        }
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val contacts = mutableMapOf("ct-1" to sampleContact("ct-1"))

        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.insert(OutboxEntity(
            protonContactId = "ct-1",
            opType = OutboxEntity.OpType.UPDATE,
            payloadHash = "hash-v2",
            createdAt = 1_000_000L
        ))

        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts.locallyEdited(),
            serverContacts = contacts,
            bases = contacts
        )
        val report = engine.push()

        assertEquals(1, report.quarantined)
        val entry = outbox.entries.values.single()
        assertTrue(entry.quarantined)
        // The server's text never reaches the reason; its code does.
        assertEquals("HTTP 400, Proton code 2002", entry.lastError)
    }

    @Test fun push_quarantines_a_refusal_inside_a_2xx_not_retries_it_as_a_network_error() = runTest {
        // ProtonCodeInterceptor's exception is an IOException for OkHttp; it is still a refusal.
        val api = WriteFakeApi().apply { failWith = ProtonApiException(2011, null) }
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val contacts = mutableMapOf("ct-1" to sampleContact("ct-1"))

        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.insert(OutboxEntity(
            protonContactId = "ct-1",
            opType = OutboxEntity.OpType.UPDATE,
            payloadHash = "hash-v2",
            createdAt = 1_000_000L
        ))

        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts.locallyEdited(),
            serverContacts = contacts,
            bases = contacts
        )
        val report = engine.push()

        assertEquals(0, report.failed)
        assertEquals(1, report.quarantined)
        assertEquals("Proton code 2011", outbox.entries.values.single().lastError)
    }

    @Test fun push_quarantines_on_4xx() = runTest {
        val api = WriteFakeApi().apply { failWith = http(400) }
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val contacts = mutableMapOf("ct-1" to sampleContact("ct-1"))

        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.insert(OutboxEntity(
            protonContactId = "ct-1",
            opType = OutboxEntity.OpType.UPDATE,
            payloadHash = "hash-v2",
            createdAt = 1_000_000L
        ))

        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts.locallyEdited(),
            serverContacts = contacts,
            bases = contacts
        )
        val report = engine.push()

        assertEquals(0, report.failed)
        assertEquals(1, report.quarantined)
        val entry = outbox.entries.values.single()
        assertTrue(entry.quarantined)
        // Stable, R8-safe reason (not the minified exception class name).
        assertEquals("HTTP 400", entry.lastError)
    }

    @Test fun push_quarantines_when_local_contact_not_found() = runTest {
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()

        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.insert(OutboxEntity(
            protonContactId = "ct-1",
            opType = OutboxEntity.OpType.UPDATE,
            payloadHash = "hash-v2",
            createdAt = 1_000_000L
        ))

        val engine = newEngine(outbox = outbox, contactMap = contactMap)
        val report = engine.push()

        assertEquals(1, report.quarantined)
        assertTrue(outbox.entries.values.single().quarantined)
    }

    @Test fun push_create_writes_server_source_id_back_to_local_row() = runTest {
        // Prevents the create-orphan duplicate: the server id must be stamped
        // onto the local-<rawId> RawContact so the next pull matches it.
        val api = WriteFakeApi().apply {
            createResponse = CreateContactsResponse(
                code = 1000,
                responses = listOf(
                    CreateContactResponseItem(
                        index = 0,
                        response = CreateContactResponseBody(
                            code = 1000,
                            contact = ContactDto(id = "srv-99", uid = "uid-99")
                        )
                    )
                )
            )
        }
        val outbox = WriteFakeOutboxDao()
        val written = mutableListOf<Pair<Long, String>>()
        outbox.insert(
            OutboxEntity(
                protonContactId = "local-42",
                opType = OutboxEntity.OpType.CREATE,
                payloadHash = "h",
                createdAt = 1_000_000L
            )
        )
        val engine = newEngine(
            api = api,
            outbox = outbox,
            contacts = mapOf("local-42" to sampleContact("local-42")),
            writtenSourceIds = written
        )

        val report = engine.push(testAccount)

        assertEquals(1, report.created)
        assertEquals(listOf(42L to "srv-99"), written)
    }

    @Test fun push_create_without_account_skips_source_id_write() = runTest {
        val api = WriteFakeApi().apply {
            createResponse = CreateContactsResponse(
                code = 1000,
                responses = listOf(
                    CreateContactResponseItem(
                        index = 0,
                        response = CreateContactResponseBody(
                            code = 1000,
                            contact = ContactDto(id = "srv-1", uid = "uid-1")
                        )
                    )
                )
            )
        }
        val outbox = WriteFakeOutboxDao()
        val written = mutableListOf<Pair<Long, String>>()
        outbox.insert(
            OutboxEntity(
                protonContactId = "local-7",
                opType = OutboxEntity.OpType.CREATE,
                payloadHash = "h",
                createdAt = 1_000_000L
            )
        )
        val engine = newEngine(
            api = api,
            outbox = outbox,
            contacts = mapOf("local-7" to sampleContact("local-7")),
            writtenSourceIds = written
        )

        val report = engine.push()

        assertEquals(1, report.created)
        assertTrue(written.isEmpty())
    }

    @Test fun push_treats_429_as_transient() = runTest {
        val api = WriteFakeApi().apply { failWith = http(429) }
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val contacts = mutableMapOf("ct-1" to sampleContact("ct-1"))

        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.insert(OutboxEntity(
            protonContactId = "ct-1",
            opType = OutboxEntity.OpType.UPDATE,
            payloadHash = "hash-v2",
            createdAt = 1_000_000L
        ))

        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts.locallyEdited(),
            serverContacts = contacts,
            bases = contacts
        )
        val report = engine.push()

        assertEquals(1, report.failed)
        assertEquals(0, report.quarantined)
    }

    // --- detectChanges tests ---

    private val testAccount = Account("test@proton.me", "io.pcontacts")

    private fun sampleRow(sourceId: String, email: String = "alice@proton.me") =
        ContactRow(
            sourceId = sourceId,
            displayName = "Alice",
            emails = listOf(email)
        )

    @Test fun detectChanges_with_no_dirty_contacts_returns_zero() = runTest {
        val engine = newEngine()
        assertEquals(0, engine.detectChanges(testAccount))
    }

    @Test fun detectChanges_enqueues_update_for_dirty_contact_with_changed_hash() = runTest {
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val rows = mutableMapOf(100L to sampleRow("ct-1", email = "alice-new@proton.me"))
        val cleared = mutableListOf<Long>()

        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))

        val engine = newEngine(
            outbox = outbox,
            contactMap = contactMap,
            dirtyContacts = listOf(DirtyContact(100L, "ct-1", isDirty = true, isDeleted = false)),
            contactRows = rows,
            clearedFlags = cleared
        )
        val count = engine.detectChanges(testAccount)

        assertEquals(1, count)
        val entry = outbox.entries.values.single()
        assertEquals(OutboxEntity.OpType.UPDATE, entry.opType)
        assertEquals("ct-1", entry.protonContactId)
        assertTrue(cleared.contains(100L))
    }

    @Test fun detectChanges_an_edit_on_a_duplicate_row_makes_that_row_the_contact() = runTest {
        // Two rows carry ct-1 (an external duplicate cleanup): the mapped 100 and the edited 200.
        // The push reads the mapped row and the pull deletes the others, so the edited row must
        // become the mapped one, or the edit is pushed from 100 and deleted with 200.
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val rows = mutableMapOf(
            100L to sampleRow("ct-1"),
            200L to sampleRow("ct-1", email = "alice-edited@proton.me")
        )
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        val engine = newEngine(
            outbox = outbox,
            contactMap = contactMap,
            dirtyContacts = listOf(DirtyContact(200L, "ct-1", isDirty = true, isDeleted = false)),
            contactRows = rows
        )

        assertEquals(1, engine.detectChanges(testAccount))

        assertEquals(200L, contactMap.findByProtonId("ct-1")!!.androidRawContactId)
        assertEquals(OutboxEntity.OpType.UPDATE, outbox.entries.values.single().opType)
    }

    @Test fun an_edit_changed_back_after_its_push_is_seen_as_a_change_and_sent() = runTest {
        // Review 2026-12-24: the mapping kept the hash of the pulled state after a push, so a
        // contact changed back to that state read as unchanged and the pull undid the user.
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val pulled = sampleContact("ct-1")
        val pulledRow = DecryptedContactToRow.convert(pulled)!!.copy(sourceId = "ct-1")
        val editedRow = DecryptedContactToRow.convert(pulled.copy(notes = listOf("local edit")))!!
            .copy(sourceId = "ct-1")
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L).copy(contentHash = EmailSyncHash.compute(pulledRow)))
        val rows = mutableMapOf(100L to editedRow)
        val engine = newEngine(
            outbox = outbox,
            contactMap = contactMap,
            dirtyContacts = listOf(DirtyContact(100L, "ct-1", isDirty = true, isDeleted = false)),
            contactRows = rows,
            serverContacts = mapOf("ct-1" to pulled),
            bases = mapOf("ct-1" to pulled)
        )
        assertEquals(1, engine.detectChanges(testAccount))
        assertEquals(1, engine.push().updated)
        assertEquals(EmailSyncHash.compute(editedRow), contactMap.findByProtonId("ct-1")!!.contentHash)

        // Before any pull records the contact, the user puts it back as it was.
        rows[100L] = pulledRow

        assertEquals(1, engine.detectChanges(testAccount))
        assertEquals(OutboxEntity.OpType.UPDATE, outbox.findLive("ct-1")!!.opType)
    }

    @Test fun detectChanges_skips_update_when_hash_matches() = runTest {
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val row = sampleRow("ct-1")
        val hash = EmailSyncHash.compute(row)
        val rows = mutableMapOf(100L to row)

        contactMap.upsert(sampleMapping("ct-1", rawId = 100L).copy(contentHash = hash))

        val engine = newEngine(
            outbox = outbox,
            contactMap = contactMap,
            dirtyContacts = listOf(DirtyContact(100L, "ct-1", isDirty = true, isDeleted = false)),
            contactRows = rows
        )
        val count = engine.detectChanges(testAccount)

        assertEquals(0, count)
        assertTrue(outbox.entries.isEmpty())
    }

    @Test fun detectChanges_enqueues_delete_for_deleted_contact() = runTest {
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val cleared = mutableListOf<Long>()

        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))

        val engine = newEngine(
            outbox = outbox,
            contactMap = contactMap,
            dirtyContacts = listOf(DirtyContact(100L, "ct-1", isDirty = false, isDeleted = true)),
            clearedFlags = cleared
        )
        val count = engine.detectChanges(testAccount)

        assertEquals(1, count)
        val entry = outbox.entries.values.single()
        assertEquals(OutboxEntity.OpType.DELETE, entry.opType)
        assertEquals("ct-1", entry.protonContactId)
        assertTrue(cleared.contains(100L))
    }

    @Test fun detectChanges_enqueues_create_for_new_local_contact() = runTest {
        val outbox = WriteFakeOutboxDao()
        val rows = mutableMapOf(500L to sampleRow("local-500"))
        val cleared = mutableListOf<Long>()

        val engine = newEngine(
            outbox = outbox,
            dirtyContacts = listOf(DirtyContact(500L, null, isDirty = true, isDeleted = false)),
            contactRows = rows,
            clearedFlags = cleared
        )
        val count = engine.detectChanges(testAccount)

        assertEquals(1, count)
        val entry = outbox.entries.values.single()
        assertEquals(OutboxEntity.OpType.CREATE, entry.opType)
        assertEquals("local-500", entry.protonContactId)
        assertTrue(cleared.contains(500L))
    }

    @Test fun an_edit_on_a_row_whose_proton_id_has_no_mapping_follows_the_rows_mapping() = runTest {
        // "Use phone version" for a contact deleted on Proton: the mapping moved to local-102 and a
        // CREATE is queued, while the row still carries the deleted id (ADR-0017, 2026-10-15).
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("local-102", rawId = 102L))
        outbox.enqueue("local-102", OutboxEntity.OpType.CREATE, "", 1_000_000L)
        val engine = newEngine(
            outbox = outbox,
            contactMap = contactMap,
            dirtyContacts = listOf(DirtyContact(102L, "srv-gone", isDirty = true, isDeleted = false)),
            contactRows = mapOf(102L to sampleRow("srv-gone"))
        )

        engine.detectChanges(testAccount)

        val live = outbox.entries.values.single()
        assertEquals("local-102", live.protonContactId)
        assertEquals(OutboxEntity.OpType.CREATE, live.opType)
    }

    @Test fun an_update_for_a_row_the_pull_never_mapped_becomes_a_conflict_not_a_rewrite() = runTest {
        // The pull wrote the row and stopped before mapping it; then the user edited it. Before,
        // the update was quarantined and the next pull rewrote the edit away (ADR-0017, 2026-10-15).
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        outbox.enqueue("srv-5", OutboxEntity.OpType.UPDATE, "h", 1_000_000L)
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("srv-5" to sampleContact("srv-5")),
            serverContacts = mapOf("srv-5" to sampleContact("srv-5")),
            liveRawIds = mapOf("srv-5" to 105L)
        )

        val report = engine.push(testAccount)

        val mapping = contactMap.findByProtonId("srv-5")!!
        assertEquals(105L, mapping.androidRawContactId)
        assertEquals(ContactMapEntity.Status.CONFLICT, mapping.syncStatus)
        assertEquals(1, report.conflicted)
        assertNull(api.lastUpdateRequest)
    }

    @Test fun an_update_whose_row_is_mapped_under_another_id_is_stale_and_dropped() = runTest {
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("local-105", rawId = 105L))
        outbox.enqueue("srv-gone", OutboxEntity.OpType.UPDATE, "h", 1_000_000L)
        val engine = newEngine(outbox = outbox, contactMap = contactMap, liveRawIds = mapOf("srv-gone" to 105L))

        val report = engine.push(testAccount)

        assertTrue(outbox.entries.isEmpty())
        assertEquals(0, report.quarantined)
        assertNull(contactMap.findByProtonId("srv-gone"))
    }

    @Test fun detectChanges_skips_duplicate_delete() = runTest {
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))

        outbox.insert(OutboxEntity(
            protonContactId = "ct-1",
            opType = OutboxEntity.OpType.DELETE,
            payloadHash = "",
            createdAt = 1_000_000L
        ))

        val engine = newEngine(
            outbox = outbox,
            contactMap = contactMap,
            dirtyContacts = listOf(DirtyContact(100L, "ct-1", isDirty = false, isDeleted = true))
        )
        val count = engine.detectChanges(testAccount)

        assertEquals(0, count)
        assertEquals(1, outbox.entries.size)
    }

    @Test fun detectChanges_skips_duplicate_update_with_same_hash() = runTest {
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val row = sampleRow("ct-1", email = "new@proton.me")
        val hash = EmailSyncHash.compute(row)
        val rows = mutableMapOf(100L to row)

        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.insert(OutboxEntity(
            protonContactId = "ct-1",
            opType = OutboxEntity.OpType.UPDATE,
            payloadHash = hash,
            createdAt = 1_000_000L
        ))

        val engine = newEngine(
            outbox = outbox,
            contactMap = contactMap,
            dirtyContacts = listOf(DirtyContact(100L, "ct-1", isDirty = true, isDeleted = false)),
            contactRows = rows
        )
        val count = engine.detectChanges(testAccount)

        assertEquals(0, count)
        assertEquals(1, outbox.entries.size)
    }

    @Test fun detectChanges_re_enqueues_update_when_prior_entry_quarantined() = runTest {
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val row = sampleRow("ct-1", email = "new@proton.me")
        val hash = EmailSyncHash.compute(row)
        val rows = mutableMapOf(100L to row)

        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        val id = outbox.insert(OutboxEntity(
            protonContactId = "ct-1",
            opType = OutboxEntity.OpType.UPDATE,
            payloadHash = hash,
            createdAt = 1_000_000L
        ))
        outbox.quarantine(id, "HttpException: 400")

        val engine = newEngine(
            outbox = outbox,
            contactMap = contactMap,
            dirtyContacts = listOf(DirtyContact(100L, "ct-1", isDirty = true, isDeleted = false)),
            contactRows = rows
        )
        val count = engine.detectChanges(testAccount)

        assertEquals(1, count)
        val nonQuarantined = outbox.entries.values.filter { !it.quarantined }
        assertEquals(1, nonQuarantined.size)
        assertEquals(hash, nonQuarantined.single().payloadHash)
    }

    @Test fun detectChanges_skips_when_contact_row_unreadable() = runTest {
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))

        val engine = newEngine(
            outbox = outbox,
            contactMap = contactMap,
            dirtyContacts = listOf(DirtyContact(100L, "ct-1", isDirty = true, isDeleted = false)),
            contactRows = emptyMap()
        )
        val count = engine.detectChanges(testAccount)

        assertEquals(0, count)
        assertTrue(outbox.entries.isEmpty())
    }

    // --- conflict integration tests ---

    @Test fun push_no_conflict_when_server_matches_local() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()

        val localContact = sampleContact("ct-1").copy(fullName = "Alice Updated")
        val serverContact = sampleContact("ct-1").copy(fullName = "Alice Updated")

        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.insert(OutboxEntity(
            protonContactId = "ct-1",
            opType = OutboxEntity.OpType.UPDATE,
            payloadHash = "hash-v2",
            createdAt = 1_000_000L
        ))

        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("ct-1" to localContact),
            serverContacts = mapOf("ct-1" to serverContact),
            bases = mapOf("ct-1" to sampleContact("ct-1"))
        )
        val report = engine.push()

        assertEquals(1, report.pushed)
        assertEquals(1, report.updated)
        assertEquals(0, report.conflicted)
    }

    @Test fun push_detects_conflict_and_marks_mapping() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()

        val baseContact = sampleContact("ct-1")
        val localContact = sampleContact("ct-1").copy(fullName = "Alice Local")
        val serverContact = sampleContact("ct-1").copy(fullName = "Alice Server")

        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.insert(OutboxEntity(
            protonContactId = "ct-1",
            opType = OutboxEntity.OpType.UPDATE,
            payloadHash = "hash-v2",
            createdAt = 1_000_000L
        ))

        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("ct-1" to localContact),
            serverContacts = mapOf("ct-1" to serverContact),
            bases = mapOf("ct-1" to baseContact)
        )
        val report = engine.push()

        assertEquals(0, report.pushed)
        assertEquals(1, report.conflicted)
        assertNull("nothing is pushed on a conflict", api.lastUpdateId)
        val mapping = contactMap.findByProtonId("ct-1")!!
        assertEquals(ContactMapEntity.Status.CONFLICT, mapping.syncStatus)
        assertTrue(mapping.lastError!!.contains("fullName"))
        assertNull("the outbox row is consumed; the conflict lives on the mapping", outbox.findLive("ct-1"))
    }

    @Test fun push_update_without_base_marks_no_merge_base_conflict_and_never_calls_PUT() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val localContact = sampleContact("ct-1").copy(fullName = "Alice Updated")
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, "hash-v2", 1_000_000L)

        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("ct-1" to localContact),
            serverContacts = mapOf("ct-1" to sampleContact("ct-1").copy(fullName = "Alice Server"))
        )
        val report = engine.push()

        assertEquals(0, report.pushed)
        assertEquals(1, report.conflicted)
        assertNull(api.lastUpdateId)
        val mapping = contactMap.findByProtonId("ct-1")!!
        assertEquals(ContactMapEntity.Status.CONFLICT, mapping.syncStatus)
        assertEquals("conflict: no merge base", mapping.lastError)
        assertNull(outbox.findLive("ct-1"))
    }

    @Test fun push_update_with_base_server_only_deletion_auto_merges() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val twoEmails = sampleContact("ct-1").copy(
            emails = listOf(DecryptedEmail("alice@proton.me", isPrimary = true), DecryptedEmail("old@proton.me"))
        )
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, "hash-v2", 1_000_000L)
        val bases = InMemoryMergeBaseStore()

        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("ct-1" to twoEmails),
            serverContacts = mapOf("ct-1" to sampleContact("ct-1")), // the server dropped old@
            bases = mapOf("ct-1" to twoEmails),
            mergeBases = bases
        )
        val report = engine.push()

        assertEquals(1, report.pushed)
        assertEquals(0, report.conflicted)
        // The merge accepts the deletion; the server already has that state, so no PUT is needed.
        assertNull(api.lastUpdateRequest)
        val base = DecryptedContactJson.decode(bases.load("ct-1")!!)!!
        assertEquals(listOf("alice@proton.me"), base.emails.map { it.address })
    }

    @Test fun push_update_with_base_local_only_deletion_auto_merges() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val twoEmails = sampleContact("ct-1").copy(
            emails = listOf(DecryptedEmail("alice@proton.me", isPrimary = true), DecryptedEmail("old@proton.me"))
        )
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, "hash-v2", 1_000_000L)

        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("ct-1" to sampleContact("ct-1")), // the user removed old@ locally
            serverContacts = mapOf("ct-1" to twoEmails),
            bases = mapOf("ct-1" to twoEmails)
        )
        val report = engine.push()

        assertEquals(1, report.pushed)
        assertEquals(0, report.conflicted)
        assertFalse(
            "the local deletion is preserved, not resurrected",
            api.lastUpdateRequest!!.cards.any { it.data.contains("old@proton.me") }
        )
    }

    @Test fun push_update_with_base_one_sided_scalar_change_auto_merges() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, "hash-v2", 1_000_000L)
        val bases = InMemoryMergeBaseStore()

        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("ct-1" to sampleContact("ct-1").copy(fullName = "Alice Local")),
            serverContacts = mapOf("ct-1" to sampleContact("ct-1")),
            bases = mapOf("ct-1" to sampleContact("ct-1")),
            mergeBases = bases
        )
        val report = engine.push()

        assertEquals(1, report.pushed)
        assertEquals(0, report.conflicted)
        assertTrue(api.lastUpdateRequest!!.cards.any { it.data.contains("Alice Local") })
        assertEquals("the pushed payload is the new base", "Alice Local", MergeBaseCodec.load(bases, "ct-1")!!.fullName)
    }

    @Test fun push_update_server_fetch_failure_backs_off_instead_of_local_wins() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, "hash-v2", 1_000_000L)

        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("ct-1" to sampleContact("ct-1")),
            bases = mapOf("ct-1" to sampleContact("ct-1")),
            fetchServerContact = { throw http(503) }
        )
        val report = engine.push()

        assertEquals(1, report.failed)
        assertNull(api.lastUpdateId)
        val live = outbox.findLive("ct-1")!!
        assertEquals(1, live.attempts)
        assertEquals("HTTP 503", live.lastError)
    }

    @Test fun push_force_update_skips_the_merge_and_pushes_local() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.FORCE_UPDATE, "", 1_000_000L)

        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("ct-1" to sampleContact("ct-1").copy(notes = listOf("phone"))),
            serverContacts = mapOf("ct-1" to sampleContact("ct-1"))
        )
        val report = engine.push()

        assertEquals(1, report.pushed)
        assertEquals(0, report.conflicted)
        assertEquals("ct-1", api.lastUpdateId)
        assertNull(outbox.findLive("ct-1"))
    }

    @Test fun push_update_re_enqueues_when_the_contact_changed_during_the_push() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val rows = mutableMapOf(100L to sampleRow("ct-1"))
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, EmailSyncHash.compute(rows[100L]!!), 1_000_000L)
        api.onUpdate = { rows[100L] = sampleRow("ct-1", email = "changed@proton.me") }

        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contactRows = rows,
            serverContacts = mapOf("ct-1" to sampleContact("ct-1").copy(notes = listOf("base"))),
            bases = mapOf("ct-1" to sampleContact("ct-1").copy(notes = listOf("base")))
        )
        val report = engine.push()

        assertEquals(1, report.pushed)
        val live = outbox.findLive("ct-1")!!
        assertEquals(OutboxEntity.OpType.UPDATE, live.opType)
        assertEquals(EmailSyncHash.compute(rows[100L]!!), live.payloadHash)
    }

    @Test fun push_create_saves_the_merge_base_under_the_server_id() = runTest {
        val api = WriteFakeApi().apply {
            createResponse = CreateContactsResponse(
                code = 1000,
                responses = listOf(
                    CreateContactResponseItem(
                        index = 0,
                        response = CreateContactResponseBody(
                            code = 1000,
                            contact = ContactDto(id = "server-42", uid = "server-uid-42", cards = emptyList())
                        )
                    )
                )
            )
        }
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("local-42", rawId = 42L))
        outbox.enqueue("local-42", OutboxEntity.OpType.CREATE, "hash-v1", 1_000_000L)
        val bases = InMemoryMergeBaseStore()

        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("local-42" to sampleContact("local-42")),
            mergeBases = bases
        )
        val report = engine.push()

        assertEquals(1, report.created)
        assertNotNull(bases.load("server-42"))
        assertNull(contactMap.findByProtonId("local-42"))
        assertNotNull(contactMap.findByProtonId("server-42"))
        assertTrue(outbox.entries.isEmpty())
    }

    @Test fun detectChanges_cancels_pending_delete_when_contact_updated() = runTest {
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val row = sampleRow("ct-1", email = "alice-updated@proton.me")
        val rows = mutableMapOf(100L to row)

        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.insert(OutboxEntity(
            protonContactId = "ct-1",
            opType = OutboxEntity.OpType.DELETE,
            payloadHash = "",
            createdAt = 1_000_000L
        ))

        val engine = newEngine(
            outbox = outbox,
            contactMap = contactMap,
            dirtyContacts = listOf(DirtyContact(100L, "ct-1", isDirty = true, isDeleted = false)),
            contactRows = rows
        )
        val count = engine.detectChanges(testAccount)

        assertEquals(1, count)
        val entries = outbox.entries.values.toList()
        assertEquals(1, entries.size)
        assertEquals(OutboxEntity.OpType.UPDATE, entries[0].opType)
    }

    @Test fun detectChanges_a_restored_row_with_unchanged_content_cancels_its_pending_delete() = runTest {
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val row = sampleRow("ct-1")
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L).copy(contentHash = EmailSyncHash.compute(row)))
        outbox.insert(
            OutboxEntity(
                protonContactId = "ct-1",
                opType = OutboxEntity.OpType.DELETE,
                payloadHash = "",
                createdAt = 1_000_000L
            )
        )
        val engine = newEngine(
            outbox = outbox,
            contactMap = contactMap,
            // Undone delete: the row is live again and dirty, its content as Proton has it.
            dirtyContacts = listOf(DirtyContact(100L, "ct-1", isDirty = true, isDeleted = false)),
            contactRows = mapOf(100L to row)
        )

        engine.detectChanges(testAccount)

        assertTrue("the queued delete is cancelled", outbox.entries.isEmpty())
    }

    @Test fun detectChanges_a_deleted_row_awaiting_the_edited_on_proton_decision_queues_no_delete() = runTest {
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        contactMap.markConflict("ct-1", SERVER_EDITED_CONFLICT)
        // A run before the fix had already queued it again.
        outbox.enqueue("ct-1", OutboxEntity.OpType.DELETE, "", 1L)
        val engine = newEngine(
            outbox = outbox,
            contactMap = contactMap,
            // The tombstone is read again on every run (DELETED=1 stays until the user decides).
            dirtyContacts = listOf(DirtyContact(100L, "ct-1", isDirty = false, isDeleted = true))
        )

        engine.detectChanges(testAccount)

        assertTrue("no delete while the user has not answered", outbox.entries.isEmpty())
    }

    @Test fun detectChanges_a_deleted_row_whose_delete_failed_queues_no_second_delete() = runTest {
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.DELETE, "", 1L)
        outbox.quarantine(outbox.findLive("ct-1")!!.id, "HTTP 422, Proton code 2001")
        val engine = newEngine(
            outbox = outbox,
            contactMap = contactMap,
            dirtyContacts = listOf(DirtyContact(100L, "ct-1", isDirty = false, isDeleted = true))
        )

        engine.detectChanges(testAccount)

        assertNull("the failed delete waits for Retry or Discard", outbox.findLive("ct-1"))
        assertEquals(1, outbox.findByContact("ct-1").size)
    }

    @Test fun an_edit_landing_between_the_check_and_the_clear_of_dirty_is_still_queued() = runTest {
        // Review 2026-11-17, F5: the row read matched Proton, the user edited it, then DIRTY was
        // cleared with the edit's flag. Nothing was queued and later scans could not see it.
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val rows = mutableMapOf(100L to sampleRow("ct-1"))
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L).copy(contentHash = EmailSyncHash.compute(rows[100L]!!)))
        val engine = newEngine(
            outbox = outbox,
            contactMap = contactMap,
            dirtyContacts = listOf(DirtyContact(100L, "ct-1", isDirty = true, isDeleted = false)),
            contactRows = rows,
            onClearDirty = { rows[100L] = sampleRow("ct-1", email = "edited@proton.me") }
        )

        val queued = engine.detectChanges(testAccount)

        assertEquals(1, queued)
        assertEquals(OutboxEntity.OpType.UPDATE, outbox.findLive("ct-1")!!.opType)
    }

    @Test fun detectChanges_clears_dirty_flag_when_hash_unchanged() = runTest {
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val row = sampleRow("ct-1")
        val hash = EmailSyncHash.compute(row)
        val rows = mutableMapOf(100L to row)
        val cleared = mutableListOf<Long>()

        contactMap.upsert(sampleMapping("ct-1", rawId = 100L).copy(contentHash = hash))

        val engine = newEngine(
            outbox = outbox,
            contactMap = contactMap,
            dirtyContacts = listOf(DirtyContact(100L, "ct-1", isDirty = true, isDeleted = false)),
            contactRows = rows,
            clearedFlags = cleared
        )
        engine.detectChanges(testAccount)

        assertTrue(cleared.contains(100L))
    }

    @Test fun detectChanges_keeps_dirty_flag_when_contact_row_unreadable() = runTest {
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val cleared = mutableListOf<Long>()

        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))

        val engine = newEngine(
            outbox = outbox,
            contactMap = contactMap,
            dirtyContacts = listOf(DirtyContact(100L, "ct-1", isDirty = true, isDeleted = false)),
            contactRows = emptyMap(),
            clearedFlags = cleared
        )
        val count = engine.detectChanges(testAccount)

        assertEquals(0, count)
        assertFalse(cleared.contains(100L))
    }

    // --- helpers ---

    // --- one live row per contact (ADR-0017 §5 amendment) ---

    @Test fun detectChanges_two_different_hash_updates_yield_one_row_with_the_newest_hash() = runTest {
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val rows = mutableMapOf(100L to sampleRow("ct-1", email = "v1@proton.me"))
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        val dirty = listOf(DirtyContact(100L, "ct-1", isDirty = true, isDeleted = false))
        val engine = newEngine(outbox = outbox, contactMap = contactMap, dirtyContacts = dirty, contactRows = rows)

        engine.detectChanges(testAccount)
        rows[100L] = sampleRow("ct-1", email = "v2@proton.me")
        engine.detectChanges(testAccount)

        assertEquals(1, outbox.entries.size)
        assertEquals(EmailSyncHash.compute(rows[100L]!!), outbox.findLive("ct-1")!!.payloadHash)
    }

    @Test fun detectChanges_update_after_a_pending_create_keeps_the_create() = runTest {
        val outbox = WriteFakeOutboxDao()
        val rows = mutableMapOf(500L to sampleRow("local-500", email = "v1@proton.me"))
        val dirty = listOf(DirtyContact(500L, null, isDirty = true, isDeleted = false))
        val engine = newEngine(outbox = outbox, dirtyContacts = dirty, contactRows = rows)

        engine.detectChanges(testAccount)
        rows[500L] = sampleRow("local-500", email = "v2@proton.me")
        engine.detectChanges(testAccount)

        val live = outbox.findLive("local-500")!!
        assertEquals(1, outbox.entries.size)
        assertEquals(OutboxEntity.OpType.CREATE, live.opType)
        assertEquals(EmailSyncHash.compute(rows[500L]!!), live.payloadHash)
    }

    @Test fun a_create_deleted_before_it_reached_proton_sends_nothing() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val rows = mutableMapOf(500L to sampleRow("local-500"))
        val engine = newEngine(
            api = api,
            outbox = outbox,
            dirtyContacts = listOf(DirtyContact(500L, null, isDirty = true, isDeleted = false)),
            contactRows = rows
        )
        engine.detectChanges(testAccount)
        assertEquals(1, outbox.entries.size)

        val deleting = newEngine(
            api = api,
            outbox = outbox,
            dirtyContacts = listOf(DirtyContact(500L, null, isDirty = false, isDeleted = true)),
            contactRows = rows
        )
        deleting.detectChanges(testAccount)
        deleting.push()

        assertTrue(outbox.entries.isEmpty())
        assertNull(api.lastCreateRequest)
        assertNull("Proton holds no contact with the minted UID", api.lastDeleteRequest)
    }

    @Test fun a_create_deleted_before_it_was_confirmed_deletes_the_copy_proton_holds() = runTest {
        // The create committed on Proton and its acknowledgement was cut short; then the user
        // deleted the contact. Dropping the create brought the contact back (ADR-0017, 2026-10-15).
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        outbox.enqueue("local-500", OutboxEntity.OpType.CREATE, "h", 1_000_000L)
        api.listedContacts = listOf(untouchedCopy("srv-9", outbox.entries.values.single().createUid!!))
        val engine = newEngine(
            api = api,
            outbox = outbox,
            dirtyContacts = listOf(DirtyContact(500L, null, isDirty = false, isDeleted = true)),
            contactRows = mapOf(500L to sampleRow("local-500"))
        )

        engine.detectChanges(testAccount)
        val report = engine.push(testAccount)

        assertNull(api.lastCreateRequest)
        assertEquals(listOf("srv-9"), api.lastDeleteRequest!!.ids)
        assertEquals(1, report.deleted)
        assertTrue(outbox.entries.isEmpty())
    }

    @Test fun a_create_deleted_before_it_was_confirmed_leaves_a_copy_changed_on_proton_since() = runTest {
        // Review 2026-12-27 (D): the UID says the copy is this phone's create, not that nobody
        // edited it since. There is no base to compare it with, so it stays and the pull brings
        // it to the phone.
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        outbox.enqueue("local-500", OutboxEntity.OpType.CREATE, "h", 1_000_000L)
        val uid = outbox.entries.values.single().createUid!!
        api.listedContacts = listOf(ContactMetadataDto(id = "srv-9", uid = uid, createTime = 100L, modifyTime = 160L))
        val purged = mutableListOf<Long>()
        val tombstone = listOf(DirtyContact(500L, null, isDirty = false, isDeleted = true))
        val engine = newEngine(api = api, outbox = outbox, dirtyContacts = tombstone, purgedRows = purged)

        engine.detectChanges(testAccount)
        val report = engine.push(testAccount)
        engine.detectChanges(testAccount)

        assertNull("the copy edited on Proton is not deleted", api.lastDeleteRequest)
        assertEquals(0, report.deleted)
        assertTrue("nothing is left to send", outbox.entries.isEmpty())
        assertEquals("the deleted row goes; the pull inserts Proton's copy", listOf(500L), purged)
    }

    @Test fun a_copy_listed_without_a_creation_time_is_not_taken_for_untouched() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        outbox.enqueue("local-500", OutboxEntity.OpType.CREATE, "h", 1_000_000L)
        api.listedContacts = listOf(ContactMetadataDto(id = "srv-9", uid = outbox.entries.values.single().createUid!!))
        val tombstone = listOf(DirtyContact(500L, null, isDirty = false, isDeleted = true))
        val engine = newEngine(api = api, outbox = outbox, dirtyContacts = tombstone)

        engine.detectChanges(testAccount)
        engine.push(testAccount)

        assertNull(api.lastDeleteRequest)
    }

    @Test fun a_create_already_mapped_to_proton_is_deleted_the_ordinary_way() = runTest {
        // The create's recording got as far as the mapping; Proton's copy may have been edited
        // since. Its deletion keeps the grace period and the edited-on-Proton check
        // (ADR-0017, 2026-10-01 and 2026-10-15).
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("srv-5", rawId = 103L))
        outbox.enqueue("local-103", OutboxEntity.OpType.CREATE, "h", 1_000_000L)
        val engine = newEngine(
            outbox = outbox,
            contactMap = contactMap,
            dirtyContacts = listOf(DirtyContact(103L, null, isDirty = false, isDeleted = true))
        )

        engine.detectChanges(testAccount)

        val live = outbox.entries.values.single()
        assertEquals("srv-5" to OutboxEntity.OpType.DELETE, live.protonContactId to live.opType)
        assertEquals("the grace period starts now", 2_000_000_000L, live.createdAt)
    }

    @Test fun a_legacy_create_deleted_before_it_was_sent_just_leaves_the_queue() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        outbox.insert(legacyCreate("local-500", "h", 1_000_000L))
        val engine = newEngine(
            api = api,
            outbox = outbox,
            dirtyContacts = listOf(DirtyContact(500L, null, isDirty = false, isDeleted = true))
        )

        engine.detectChanges(testAccount)
        engine.push(testAccount)

        assertTrue(outbox.entries.isEmpty())
        assertNull(api.lastDeleteRequest)
    }

    @Test fun a_deleted_row_that_never_reached_proton_is_purged() = runTest {
        // Seen on two phones (#71, 2026-11-16): a row deleted before any create was queued for it
        // was read again on every run, since no pull removes a row without a SOURCE_ID.
        val api = WriteFakeApi()
        val purged = mutableListOf<Long>()
        val engine = newEngine(
            api = api,
            dirtyContacts = listOf(DirtyContact(500L, null, isDirty = false, isDeleted = true)),
            purgedRows = purged
        )

        engine.detectChanges(testAccount)
        engine.push(testAccount)

        assertEquals(listOf(500L), purged)
        assertNull(api.lastCreateRequest)
        assertNull(api.lastDeleteRequest)
    }

    @Test fun a_create_proton_refused_goes_with_its_deleted_row() = runTest {
        // It stayed among the failed changes, for a contact the user had deleted.
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        outbox.enqueue("local-500", OutboxEntity.OpType.CREATE, "h", 1_000_000L)
        outbox.quarantine(outbox.entries.keys.single(), "Proton code 2060")
        contactMap.upsert(sampleMapping("local-500", rawId = 500L))
        val purged = mutableListOf<Long>()
        val engine = newEngine(
            api = api,
            outbox = outbox,
            contactMap = contactMap,
            dirtyContacts = listOf(DirtyContact(500L, null, isDirty = false, isDeleted = true)),
            contactRows = mapOf(500L to sampleRow("local-500")),
            purgedRows = purged
        )

        engine.detectChanges(testAccount)
        engine.push(testAccount)

        assertEquals(listOf(500L), purged)
        assertTrue(outbox.entries.isEmpty())
        assertNull(contactMap.findByProtonId("local-500"))
        assertNull(api.lastCreateRequest)
    }

    @Test fun a_refused_delete_by_uid_keeps_its_row_until_retry_or_discard() = runTest {
        val outbox = WriteFakeOutboxDao()
        outbox.enqueue("local-500", OutboxEntity.OpType.DELETE, "", 1_000_000L)
        outbox.quarantine(outbox.entries.keys.single(), "Proton code 2001")
        val purged = mutableListOf<Long>()
        val engine = newEngine(
            outbox = outbox,
            dirtyContacts = listOf(DirtyContact(500L, null, isDirty = false, isDeleted = true)),
            purgedRows = purged
        )

        engine.detectChanges(testAccount)

        assertTrue(purged.isEmpty())
        assertEquals(1, outbox.entries.size)
    }

    @Test fun a_row_whose_delete_by_uid_was_sent_is_purged_on_the_next_run() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        outbox.enqueue("local-500", OutboxEntity.OpType.CREATE, "h", 1_000_000L)
        api.listedContacts = listOf(untouchedCopy("srv-9", outbox.entries.values.single().createUid!!))
        val purged = mutableListOf<Long>()
        val tombstone = listOf(DirtyContact(500L, null, isDirty = false, isDeleted = true))
        val engine = newEngine(api = api, outbox = outbox, dirtyContacts = tombstone, purgedRows = purged)

        engine.detectChanges(testAccount)
        engine.push(testAccount)
        assertTrue("the row stays while its delete is queued", purged.isEmpty())
        engine.detectChanges(testAccount)

        assertEquals(listOf("srv-9"), api.lastDeleteRequest!!.ids)
        assertEquals(listOf(500L), purged)
    }

    @Test fun detectChanges_delete_supersedes_a_pending_update() = runTest {
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val rows = mutableMapOf(100L to sampleRow("ct-1", email = "v2@proton.me"))
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        newEngine(
            outbox = outbox,
            contactMap = contactMap,
            dirtyContacts = listOf(DirtyContact(100L, "ct-1", isDirty = true, isDeleted = false)),
            contactRows = rows
        ).detectChanges(testAccount)

        newEngine(
            outbox = outbox,
            contactMap = contactMap,
            dirtyContacts = listOf(DirtyContact(100L, "ct-1", isDirty = false, isDeleted = true)),
            contactRows = rows,
            clock = { 7_000L }
        ).detectChanges(testAccount)

        val live = outbox.findLive("ct-1")!!
        assertEquals(1, outbox.entries.size)
        assertEquals(OutboxEntity.OpType.DELETE, live.opType)
        assertEquals("the grace period restarts at the delete", 7_000L, live.createdAt)
    }

    @Test fun push_two_legacy_create_rows_for_the_same_contact_post_once() = runTest {
        val api = WriteFakeApi().apply {
            createResponse = CreateContactsResponse(
                code = 1000,
                responses = listOf(
                    CreateContactResponseItem(
                        index = 0,
                        response = CreateContactResponseBody(
                            code = 1000,
                            contact = ContactDto(id = "server-42", uid = "server-uid-42", cards = emptyList())
                        )
                    )
                )
            )
        }
        val gate = CompletableDeferred<Unit>()
        var creates = 0
        api.onCreate = {
            creates++
            gate.await()
        }
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("local-42", rawId = 42L))
        // Two live rows as a pre-v3 database could hold them.
        outbox.insert(legacyCreate("local-42", "h1", createdAt = 1L))
        outbox.insert(legacyCreate("local-42", "h2", createdAt = 2L))
        val engine = newEngine(api, outbox, contactMap, contacts = mapOf("local-42" to sampleContact("local-42")))

        val job = launch { engine.push() }
        advanceUntilIdle()
        assertEquals("the second row must not POST while the first is in flight", 1, creates)
        gate.complete(Unit)
        job.join()

        assertEquals(1, creates)
        assertTrue(outbox.entries.isEmpty())
    }

    @Test fun push_different_contacts_still_run_concurrently() = runTest {
        val api = WriteFakeApi()
        val gate = CompletableDeferred<Unit>()
        var inFlight = 0
        var peak = 0
        api.onUpdate = {
            inFlight++
            peak = maxOf(peak, inFlight)
            gate.await()
            inFlight--
        }
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val contacts = mapOf("ct-1" to sampleContact("ct-1"), "ct-2" to sampleContact("ct-2"))
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        contactMap.upsert(sampleMapping("ct-2", rawId = 200L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, "h1", 1L)
        outbox.enqueue("ct-2", OutboxEntity.OpType.UPDATE, "h2", 2L)
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts.locallyEdited(),
            serverContacts = contacts,
            bases = contacts
        )

        val job = launch { engine.push() }
        advanceUntilIdle()
        gate.complete(Unit)
        job.join()

        assertEquals(2, peak)
        assertTrue(outbox.entries.isEmpty())
    }

    @Test fun push_counts_the_changes_it_sends_and_leaves_out_deletes_still_in_grace() = runTest {
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val contacts = mapOf("ct-1" to sampleContact("ct-1"), "ct-2" to sampleContact("ct-2"))
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        contactMap.upsert(sampleMapping("ct-2", rawId = 200L))
        contactMap.upsert(sampleMapping("ct-3", rawId = 300L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, "h1", 1L)
        outbox.enqueue("ct-2", OutboxEntity.OpType.UPDATE, "h2", 2L)
        outbox.enqueue("ct-3", OutboxEntity.OpType.DELETE, "", 2_000_000_000L)
        val progress = mutableListOf<Triple<SyncPhase, Int, Int>>()
        val engine = newEngine(
            outbox = outbox,
            contactMap = contactMap,
            contacts = contacts.locallyEdited(),
            serverContacts = contacts,
            bases = contacts,
            onProgress = { phase, done, total -> progress += Triple(phase, done, total) }
        )

        val report = engine.push()

        assertEquals(1, report.skippedGrace)
        assertEquals(
            listOf(
                Triple(SyncPhase.SENDING, 0, 2),
                Triple(SyncPhase.SENDING, 1, 2),
                Triple(SyncPhase.SENDING, 2, 2)
            ),
            progress
        )
    }

    // ---- a create is acknowledged once, by the UID minted for it (ADR-0017, 2026-10-14) ----

    private fun createdAs(id: String, uid: String) = CreateContactsResponse(
        code = 1000,
        responses = listOf(
            CreateContactResponseItem(
                index = 0,
                response = CreateContactResponseBody(code = 1000, contact = ContactDto(id = id, uid = uid))
            )
        )
    )

    @Test fun a_create_is_sent_with_the_uid_minted_for_its_outbox_row() = runTest {
        val api = WriteFakeApi().apply { createResponse = createdAs("srv-9", "any") }
        val outbox = WriteFakeOutboxDao()
        outbox.enqueue("local-200", OutboxEntity.OpType.CREATE, "h", 1_000_000L)
        val minted = outbox.entries.values.single().createUid!!
        val engine = newEngine(api, outbox, contacts = mapOf("local-200" to sampleContact("local-200")))

        engine.push(testAccount)

        val signed = api.lastCreateRequest!!.contacts.single().cards.single { it.type == CardType.SIGNED.wireValue }
        assertTrue(signed.data.contains("UID:$minted"))
    }

    @Test fun a_create_whose_minted_uid_is_already_on_proton_is_acknowledged_without_a_post() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        outbox.enqueue("local-200", OutboxEntity.OpType.CREATE, "h", 1_000_000L)
        api.listedContacts = listOf(ContactMetadataDto(id = "srv-9", uid = outbox.entries.values.single().createUid!!))
        val written = mutableListOf<Pair<Long, String>>()
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("local-200" to sampleContact("local-200")),
            serverContacts = mapOf("srv-9" to sampleContact("srv-9")),
            writtenSourceIds = written
        )

        val report = engine.push(testAccount)

        assertNull("a create Proton already holds is not sent again", api.lastCreateRequest)
        assertEquals(1, report.created)
        assertEquals(listOf(200L to "srv-9"), written)
        assertEquals(200L, contactMap.findByProtonId("srv-9")!!.androidRawContactId)
        // Found, not sent here: the row goes onto Proton's copy as an ordinary update.
        assertEquals(
            listOf("srv-9" to OutboxEntity.OpType.UPDATE),
            outbox.entries.values.map { it.protonContactId to it.opType }
        )
    }

    @Test fun a_row_edited_after_its_create_committed_reaches_proton_through_the_next_update() = runTest {
        // Before, the found copy was recorded with the row as its merge base; Proton held the older
        // content, and the pull then restored it over the edit (ADR-0017, 2026-10-15).
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val bases = InMemoryMergeBaseStore()
        outbox.enqueue("local-200", OutboxEntity.OpType.CREATE, "h", 1_000_000L)
        api.listedContacts = listOf(ContactMetadataDto(id = "srv-9", uid = outbox.entries.values.single().createUid!!))
        val onProton = sampleContact("srv-9")
        val edited = sampleContact("local-200").copy(notes = listOf("edited after the create"))
        newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("local-200" to edited),
            serverContacts = mapOf("srv-9" to onProton),
            mergeBases = bases
        ).push(testAccount)

        assertEquals(onProton.notes, MergeBaseCodec.load(bases, "srv-9")!!.notes)
        newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("srv-9" to edited),
            serverContacts = mapOf("srv-9" to onProton),
            mergeBases = bases
        ).push(testAccount)

        val cards = api.lastUpdateRequest!!.cards.joinToString { it.data }
        assertTrue(cards.contains("edited after the create"))
    }

    // ---- a photo sent to Proton is fitted as Proton's client fits it (ADR-0017, 2026-10-15) ----

    private val phonePhoto = DecryptedPhoto(byteArrayOf(1, 2, 3))
    private val fitted = DecryptedPhoto(byteArrayOf(9, 9), "image/jpeg")
    private var fits = 0
    private val fit: (DecryptedPhoto) -> DecryptedPhoto? = {
        fits += 1
        fitted
    }

    @Test fun a_created_contacts_photo_goes_fitted_and_its_digest_is_the_base() = runTest {
        val api = WriteFakeApi().apply { createResponse = createdAs("srv-9", "uid-9") }
        val outbox = WriteFakeOutboxDao()
        val bases = InMemoryMergeBaseStore()
        outbox.enqueue("local-200", OutboxEntity.OpType.CREATE, "h", 1_000_000L)
        val engine = newEngine(
            api,
            outbox,
            contacts = mapOf("local-200" to sampleContact("local-200").copy(photo = phonePhoto)),
            mergeBases = bases,
            fitPhoto = fit
        )

        engine.push(testAccount)

        val cards = api.lastCreateRequest!!.contacts.single().cards.joinToString { it.data }
        assertTrue(cards.contains("PHOTO:data:image/jpeg;base64,CQk="))
        assertEquals(PhotoHash.of(fitted.data), MergeBaseCodec.load(bases, "srv-9")!!.serverPhotoHash)
    }

    @Test fun a_photo_changed_on_the_phone_goes_fitted_in_the_update() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, "h", 1_000_000L)
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("ct-1" to sampleContact("ct-1").copy(photo = phonePhoto)),
            serverContacts = mapOf("ct-1" to sampleContact("ct-1")),
            bases = mapOf("ct-1" to sampleContact("ct-1")),
            fitPhoto = fit
        )

        engine.push(testAccount)

        val cards = api.lastUpdateRequest!!.cards.joinToString { it.data }
        assertTrue(cards.contains("CQk="))
        assertFalse("the phone's own bytes stay home", cards.contains("AQID"))
    }

    @Test fun a_photo_unchanged_on_the_phone_is_neither_fitted_nor_sent_again() = runTest {
        val onProton = DecryptedPhoto(byteArrayOf(5, 5), "image/jpeg")
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, "h", 1_000_000L)
        val base = sampleContact("ct-1").copy(
            photo = onProton,
            serverPhotoHash = PhotoHash.of(onProton.data),
            localPhotoHash = PhotoHash.of(phonePhoto.data)
        )
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("ct-1" to sampleContact("ct-1").copy(photo = phonePhoto, notes = listOf("edited"))),
            serverContacts = mapOf("ct-1" to sampleContact("ct-1").copy(photo = onProton)),
            bases = mapOf("ct-1" to base),
            fitPhoto = fit
        )

        engine.push(testAccount)

        assertEquals(0, fits)
        assertFalse(api.lastUpdateRequest!!.cards.joinToString { it.data }.contains("CQk="))
    }

    @Test fun use_phone_version_leaves_protons_photo_alone_when_the_phone_did_not_change_it() = runTest {
        // Review 2026-12-24: the phone holds a re-encoded copy, so its bytes never equal
        // Proton's, and "Use phone version" for a conflict about anything else replaced
        // Proton's original with that copy.
        val onProton = DecryptedPhoto(byteArrayOf(5, 5), "image/jpeg")
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.FORCE_UPDATE, "", 1_000_000L)
        val base = sampleContact("ct-1").copy(
            photo = onProton,
            serverPhotoHash = PhotoHash.of(onProton.data),
            localPhotoHash = PhotoHash.of(phonePhoto.data)
        )
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("ct-1" to sampleContact("ct-1").copy(photo = phonePhoto, notes = listOf("phone"))),
            serverContacts = mapOf("ct-1" to sampleContact("ct-1").copy(photo = onProton, notes = listOf("proton"))),
            bases = mapOf("ct-1" to base),
            fitPhoto = fit
        )

        engine.push(testAccount)

        val cards = api.lastUpdateRequest!!.cards.joinToString { it.data }
        assertTrue("the phone's fields go", cards.contains("NOTE:phone"))
        assertEquals("no photo is prepared for sending", 0, fits)
        assertFalse(cards.contains("CQk="))
        assertFalse(cards.contains("AQID"))
    }

    @Test fun use_phone_version_keeps_protons_photo_when_it_never_reached_the_phone() = runTest {
        val onProton = DecryptedPhoto(byteArrayOf(5, 5), "image/jpeg")
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.FORCE_UPDATE, "", 1_000_000L)
        val server = richServerContact(photoBase64 = "BQU=")
        val base = server.copy(serverPhotoHash = PhotoHash.of(onProton.data), localPhotoHash = null)
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("ct-1" to MergeBaseCodec.canonical(server)!!.copy(photo = null, notes = listOf("phone"))),
            serverContacts = mapOf("ct-1" to server),
            bases = mapOf("ct-1" to base),
            fitPhoto = fit
        )

        engine.push(testAccount)

        val encrypted = api.lastUpdateRequest!!.card(CardType.ENCRYPTED_AND_SIGNED)
        assertTrue(encrypted.contains("NOTE:phone"))
        assertTrue("Proton's photo is still in the card", encrypted.contains("base64,BQU="))
    }

    @Test fun use_phone_version_sends_a_photo_the_phone_changed_and_removes_one_the_phone_removed() = runTest {
        val onProton = DecryptedPhoto(byteArrayOf(5, 5), "image/jpeg")
        val server = richServerContact(photoBase64 = "BQU=")
        val base = server.copy(serverPhotoHash = PhotoHash.of(onProton.data), localPhotoHash = "old-phone-copy")
        for (photoOnPhone in listOf(phonePhoto, null)) {
            val api = WriteFakeApi()
            val outbox = WriteFakeOutboxDao()
            val contactMap = WriteFakeContactMapDao()
            contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
            outbox.enqueue("ct-1", OutboxEntity.OpType.FORCE_UPDATE, "", 1_000_000L)
            val engine = newEngine(
                api,
                outbox,
                contactMap,
                contacts = mapOf("ct-1" to MergeBaseCodec.canonical(server)!!.copy(photo = photoOnPhone)),
                serverContacts = mapOf("ct-1" to server),
                bases = mapOf("ct-1" to base),
                fitPhoto = fit
            )

            engine.push(testAccount)

            val encrypted = api.lastUpdateRequest!!.card(CardType.ENCRYPTED_AND_SIGNED)
            assertFalse("Proton's photo is replaced or removed", encrypted.contains("base64,BQU="))
            assertEquals(photoOnPhone != null, encrypted.contains("CQk="))
        }
    }

    @Test fun a_photo_changed_while_its_update_is_sent_goes_up_next() = runTest {
        // Review 2026-11-17, F4: Proton has A, the phone B; while B is sent the user picks C.
        // The base recorded C as the phone's photo already, so C read as unchanged and was lost.
        val photoA = DecryptedPhoto(byteArrayOf(1, 1, 1), "image/jpeg")
        val photoB = byteArrayOf(2, 2, 2)
        val photoC = byteArrayOf(3, 3, 3)
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val bases = InMemoryMergeBaseStore()
        val rows = mutableMapOf(100L to sampleRow("ct-1").copy(photo = ContactPhoto(photoB)))
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, EmailSyncHash.compute(rows[100L]!!), 1_000_000L)
        var proton = sampleContact("ct-1").copy(photo = photoA)
        api.onUpdate = { rows[100L] = sampleRow("ct-1").copy(photo = ContactPhoto(photoC)) }
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contactRows = rows,
            fetchServerContact = { proton },
            mergeBases = bases,
            bases = mapOf("ct-1" to proton.copy(serverPhotoHash = PhotoHash.of(photoA.data), localPhotoHash = null))
        )

        engine.push(testAccount)
        assertTrue(api.lastUpdateRequest!!.cards.joinToString { it.data }.contains("AgIC"))
        proton = sampleContact("ct-1").copy(photo = DecryptedPhoto(photoB, "image/jpeg"))
        api.onUpdate = {}
        engine.push(testAccount)

        val sent = api.lastUpdateRequest!!.cards.joinToString { it.data }
        assertTrue("C is sent, not taken as already synced", sent.contains("AwMD"))
        assertEquals(PhotoHash.of(photoC), MergeBaseCodec.load(bases, "ct-1")!!.localPhotoHash)
    }

    @Test fun a_photo_removed_right_after_the_pull_wrote_it_is_not_put_back_without_asking() = runTest {
        // Review 2026-11-18, R1: Proton has B and the pull writes it; before the base is saved the
        // user removes the photo. The base then held no phone photo, which read as "the phone never
        // had one": the removal looked like no change, and the push kept B.
        val vcard = "BEGIN:VCARD\nVERSION:4.0\nFN:Alice\nEMAIL:alice@proton.me\n" +
            "PHOTO;MEDIATYPE=image/jpeg:data:image/jpeg;base64,AgIC\nEND:VCARD"
        val bases = InMemoryMergeBaseStore()
        val pulled = DetailFakeContactMapDao()
        var removed = false
        io.pcontacts.core.sync.contacts.newEngine(
            DetailFakeApi(listOf(metaPage(meta("ct-1", 100L))), mapOf("ct-1" to contact("ct-1", 100L, vcard))),
            pulled,
            DetailFakeApplier(base = 100L),
            saveMergeBase = { id, base -> MergeBaseCodec.save(bases, id, base) },
            readLocalPhotoHash = {
                removed = true
                null
            },
            readDirtyRawIds = { if (removed) setOf(100L) else emptySet() }
        ).sync(testAccount)
        val onProton = carrierProcessor.process(contact("ct-1", 100L, vcard))
        assertNotNull("precondition: Proton's copy has the photo", onProton.photo)
        val row = DecryptedContactToRow.convert(onProton)!!.copy(sourceId = "ct-1", photo = null)
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(pulled.snapshot()["ct-1"]!!)
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, EmailSyncHash.compute(row), 1_000_000L)

        val report = newEngine(
            api,
            outbox,
            contactMap,
            contactRows = mapOf(100L to row),
            fetchServerContact = { onProton },
            mergeBases = bases
        ).push(testAccount)

        val sent = api.lastUpdateRequest?.cards.orEmpty().let(::unfolded)
        assertFalse("the photo is not sent back", sent.contains("PHOTO"))
        assertEquals("the user is asked: removed here, or never arrived?", 1, report.conflicted)
        assertEquals(ContactMapEntity.Status.CONFLICT, contactMap.findByProtonId("ct-1")!!.syncStatus)
    }

    @Test fun a_photo_removed_before_the_update_from_2_6_0_is_not_put_back_without_asking() = runTest {
        // Review 2026-11-18: 2.6.0 saved the base of a row edited during a pull without a phone
        // digest, in a version 2 envelope where that also meant "no photo". Read as it was
        // written, the removal still looked like no change after the update.
        val onProton = sampleContact("ct-1").copy(photo = DecryptedPhoto(byteArrayOf(2, 2, 2), "image/jpeg"))
        val bases = InMemoryMergeBaseStore()
        val savedBy260 = DecryptedContactJson.encode(
            MergeBaseCodec.canonical(onProton)!!.copy(serverPhotoHash = PhotoHash.of(byteArrayOf(2, 2, 2)))
        ).decodeToString().replaceFirst("\"v\":3", "\"v\":2")
        bases.save("ct-1", savedBy260.encodeToByteArray())
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, "h", 1_000_000L)

        val report = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("ct-1" to sampleContact("ct-1")),
            serverContacts = mapOf("ct-1" to onProton),
            mergeBases = bases
        ).push(testAccount)

        assertFalse(api.lastUpdateRequest?.cards.orEmpty().let(::unfolded).contains("PHOTO"))
        assertEquals(1, report.conflicted)
    }

    @Test fun a_photo_removed_after_a_create_an_earlier_run_sent_is_not_put_back_without_asking() = runTest {
        // Review 2026-11-18, R1: the create with its photo reached Proton, the run died, and the
        // user removed the photo before the next run found the copy by its UID.
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val bases = InMemoryMergeBaseStore()
        outbox.enqueue("local-200", OutboxEntity.OpType.CREATE, "h", 1_000_000L)
        api.listedContacts = listOf(ContactMetadataDto(id = "srv-9", uid = outbox.entries.values.single().createUid!!))
        val onProton = sampleContact("srv-9").copy(photo = DecryptedPhoto(byteArrayOf(7, 7, 7), "image/jpeg"))
        val onPhone = sampleContact("local-200")
        newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("local-200" to onPhone),
            serverContacts = mapOf("srv-9" to onProton),
            mergeBases = bases
        ).push(testAccount)

        val report = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("srv-9" to onPhone),
            serverContacts = mapOf("srv-9" to onProton),
            mergeBases = bases
        ).push(testAccount)

        assertFalse(api.lastUpdateRequest?.cards.orEmpty().let(::unfolded).contains("PHOTO"))
        assertEquals(1, report.conflicted)
    }

    // ---- a contact is fitted to Proton's editor rules before it is sent (ADR-0017, 2026-10-15, third) ----

    private val recorded = mutableListOf<Pair<String, Set<ProtonAdjustment>>>()

    // Like the bootstrap's store, an empty set records nothing.
    private val record: suspend (String, Set<ProtonAdjustment>) -> Unit = { id, kinds ->
        if (kinds.isNotEmpty()) recorded += id to kinds
    }

    /** The cards' text with vCard line folding undone. */
    private fun unfolded(cards: List<ContactCardDto>) = cards.joinToString { it.data.replace("\r\n ", "") }

    @Test fun a_created_contacts_long_name_goes_cut_to_190_and_is_recorded() = runTest {
        val api = WriteFakeApi().apply { createResponse = createdAs("srv-9", "uid-9") }
        val outbox = WriteFakeOutboxDao()
        outbox.enqueue("local-200", OutboxEntity.OpType.CREATE, "h", 1_000_000L)
        val engine = newEngine(
            api,
            outbox,
            contacts = mapOf("local-200" to sampleContact("local-200").copy(fullName = "n".repeat(250))),
            recordAdjustments = record
        )

        engine.push(testAccount)

        val cards = unfolded(api.lastCreateRequest!!.contacts.single().cards)
        assertTrue(cards.contains("FN:" + "n".repeat(190)))
        assertFalse(cards.contains("n".repeat(191)))
        assertEquals(listOf("srv-9" to setOf(ProtonAdjustment.NAME_SHORTENED)), recorded)
    }

    @Test fun an_update_sends_a_long_name_cut_once_and_never_again() = runTest {
        val phone = sampleContact("ct-1").copy(fullName = "n".repeat(250))
        val contactMap = WriteFakeContactMapDao().apply { upsert(sampleMapping("ct-1", rawId = 100L)) }
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao().apply { enqueue("ct-1", OutboxEntity.OpType.UPDATE, "h", 1_000_000L) }
        newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("ct-1" to phone),
            serverContacts = mapOf("ct-1" to sampleContact("ct-1")),
            bases = mapOf("ct-1" to sampleContact("ct-1")),
            recordAdjustments = record
        ).push(testAccount)

        val sent = unfolded(api.lastUpdateRequest!!.cards)
        assertTrue(sent.contains("FN:" + "n".repeat(190)))
        assertFalse(sent.contains("n".repeat(191)))
        assertEquals(listOf("ct-1" to setOf(ProtonAdjustment.NAME_SHORTENED)), recorded)

        // Proton now holds the cut name; the phone's longer one is neither sent nor reported again.
        val onProton = sampleContact("ct-1").copy(fullName = "n".repeat(190))
        val again = WriteFakeApi()
        val queue = WriteFakeOutboxDao().apply { enqueue("ct-1", OutboxEntity.OpType.UPDATE, "h2", 1_000_001L) }
        newEngine(
            again,
            queue,
            contactMap,
            contacts = mapOf("ct-1" to phone.copy(notes = listOf("edited"))),
            serverContacts = mapOf("ct-1" to onProton),
            bases = mapOf("ct-1" to onProton),
            recordAdjustments = record
        ).push(testAccount)

        val second = unfolded(again.lastUpdateRequest!!.cards)
        assertTrue(second.contains("edited"))
        assertFalse(second.contains("n".repeat(191)))
        assertEquals(1, recorded.size)
    }

    @Test fun an_email_type_changed_on_the_phone_is_pushed() = runTest {
        val onProton = sampleContact("ct-1")
        val phone = onProton.copy(emails = listOf(DecryptedEmail("alice@proton.me", listOf("work"), isPrimary = true)))
        val contactMap = WriteFakeContactMapDao().apply { upsert(sampleMapping("ct-1", rawId = 100L)) }
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao().apply { enqueue("ct-1", OutboxEntity.OpType.UPDATE, "h", 1_000_000L) }
        newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("ct-1" to phone),
            serverContacts = mapOf("ct-1" to onProton),
            bases = mapOf("ct-1" to onProton)
        ).push(testAccount)

        val email = unfolded(api.lastUpdateRequest!!.cards).lines().single { it.endsWith(":alice@proton.me") }
        assertTrue(email, email.contains("TYPE=work"))
    }

    @Test fun spaces_around_an_email_are_removed_before_a_create() = runTest {
        val api = WriteFakeApi().apply { createResponse = createdAs("srv-9", "uid-9") }
        val outbox = WriteFakeOutboxDao()
        outbox.enqueue("local-200", OutboxEntity.OpType.CREATE, "h", 1_000_000L)
        val email = DecryptedEmail(" bob@example.com ", isPrimary = true)
        val spaced = sampleContact("local-200").copy(emails = listOf(email))
        newEngine(api, outbox, contacts = mapOf("local-200" to spaced), recordAdjustments = record).push(testAccount)

        assertTrue(unfolded(api.lastCreateRequest!!.contacts.single().cards).contains(":bob@example.com\r\n"))
        assertEquals(listOf("srv-9" to setOf(ProtonAdjustment.EMAIL_TRIMMED)), recorded)
    }

    // ---- an update sent by a run that died before recording it (ADR-0017, 2026-10-15) ----

    private val withNumber = sampleContact("ct-1").copy(phones = listOf(DecryptedPhone("+15550111", listOf("work"))))

    @Test fun an_update_that_landed_before_the_run_died_is_the_base_of_the_next_merge() = runTest {
        // The update added the number on Proton and the run died before saving the base; then
        // the user removed the number. Before, the old base made the number read as Proton's own
        // addition and the removal was undone.
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val landed = MergeBaseCodec.stateHash(MergeBaseCodec.canonical(withNumber)!!)
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L).copy(pendingPushHash = landed))
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, "h", 1_000_000L)
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("ct-1" to sampleContact("ct-1")),
            serverContacts = mapOf("ct-1" to withNumber),
            bases = mapOf("ct-1" to sampleContact("ct-1"))
        )

        engine.push(testAccount)

        val cards = api.lastUpdateRequest!!.cards.joinToString { it.data }
        assertFalse("the removal reaches Proton", cards.contains("+15550111"))
        assertNull(contactMap.findByProtonId("ct-1")!!.pendingPushHash)
    }

    @Test fun an_update_is_marked_pending_while_it_is_sent_and_settled_after() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, "h", 1_000_000L)
        var pendingDuringRequest: String? = null
        api.onUpdate = { pendingDuringRequest = contactMap.findByProtonId("ct-1")!!.pendingPushHash }
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("ct-1" to withNumber),
            serverContacts = mapOf("ct-1" to sampleContact("ct-1")),
            bases = mapOf("ct-1" to sampleContact("ct-1"))
        )

        engine.push(testAccount)

        assertEquals(MergeBaseCodec.stateHash(MergeBaseCodec.canonical(withNumber)!!), pendingDuringRequest)
        assertNull(contactMap.findByProtonId("ct-1")!!.pendingPushHash)
    }

    @Test fun a_create_with_a_minted_uid_waits_while_the_contact_list_is_unreadable() = runTest {
        val api = WriteFakeApi().apply { listFailsWith = IOException("offline") }
        val outbox = WriteFakeOutboxDao()
        outbox.enqueue("local-200", OutboxEntity.OpType.CREATE, "h", 1_000_000L)
        val engine = newEngine(api, outbox, contacts = mapOf("local-200" to sampleContact("local-200")))

        val report = engine.push(testAccount)

        assertNull("no blind POST", api.lastCreateRequest)
        assertEquals(1, report.failed)
        assertEquals(1, outbox.entries.values.single().attempts)
    }

    @Test fun a_legacy_create_is_not_matched_by_its_derived_uid_before_posting() = runTest {
        // A UID derived from a raw id is shared by unrelated contacts (another device's raw id 200).
        val api = WriteFakeApi().apply {
            createResponse = createdAs("srv-new", "any")
            listedContacts = listOf(ContactMetadataDto(id = "srv-other", uid = ContactSerializer.fallbackUid("local-200")))
        }
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        outbox.insert(legacyCreate("local-200", "h", 1_000_000L))
        val engine = newEngine(api, outbox, contactMap, contacts = mapOf("local-200" to sampleContact("local-200")))

        engine.push(testAccount)

        assertNotNull(api.lastCreateRequest)
        assertNotNull(contactMap.findByProtonId("srv-new"))
        assertNull(contactMap.findByProtonId("srv-other"))
    }

    @Test fun a_created_contact_is_mapped_at_once_so_its_merge_base_is_kept() = runTest {
        val api = WriteFakeApi().apply { createResponse = createdAs("srv-9", "uid-9") }
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        outbox.enqueue("local-200", OutboxEntity.OpType.CREATE, "h", 1_000_000L)
        val engine = newEngine(api, outbox, contactMap, contacts = mapOf("local-200" to sampleContact("local-200")))

        engine.push(testAccount)

        val mapping = contactMap.findByProtonId("srv-9")!!
        assertEquals(200L, mapping.androidRawContactId)
        assertEquals("uid-9", mapping.protonUid)
        assertEquals(ContactMapEntity.Status.CLEAN, mapping.syncStatus)
        assertEquals("the next pull still fetches the contact", 0L, mapping.modifyTime)
    }

    @Test fun a_create_proton_confirmed_is_recorded_even_when_the_sync_is_stopped() = runTest {
        val api = WriteFakeApi().apply { createResponse = createdAs("srv-9", "uid-9") }
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        outbox.enqueue("local-200", OutboxEntity.OpType.CREATE, "h", 1_000_000L)
        val written = mutableListOf<Pair<Long, String>>()
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("local-200" to sampleContact("local-200")),
            writtenSourceIds = written
        )
        lateinit var run: Job
        // The system stops the sync while Proton commits the create.
        api.onCreate = { run.cancel() }

        run = launch { engine.push(testAccount) }
        run.join()

        assertTrue(run.isCancelled)
        assertEquals(listOf(200L to "srv-9"), written)
        assertNotNull(contactMap.findByProtonId("srv-9"))
        assertTrue("the create is not sent again on the next run", outbox.entries.isEmpty())
    }

    // ---- Proton item codes and the lost-response create (M4, A12) ----

    /** A create queued for RawContact 200: the local id carries the raw id, as the write engine mints it. */
    private suspend fun queuedCreate(outbox: WriteFakeOutboxDao, contactMap: WriteFakeContactMapDao) {
        contactMap.upsert(sampleMapping("local-200", rawId = 200L))
        outbox.insert(legacyCreate("local-200", "hash-new", 1_000_000L))
    }

    @Test fun push_create_whose_response_was_lost_recovers_the_contact_by_uid() = runTest {
        val uid = ContactSerializer.fallbackUid("local-200")
        val api = WriteFakeApi().apply {
            createFailsAfterCommit = IOException("connection reset")
            listedContacts = listOf(ContactMetadataDto(id = "srv-9", uid = uid))
        }
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        queuedCreate(outbox, contactMap)
        val written = mutableListOf<Pair<Long, String>>()
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("local-200" to sampleContact("local-200")),
            serverContacts = mapOf("srv-9" to sampleContact("srv-9")),
            writtenSourceIds = written
        )

        val report = engine.push(testAccount)

        assertEquals(1, report.created)
        assertEquals(0, report.failed)
        assertNull(contactMap.findByProtonId("local-200"))
        assertEquals(uid, contactMap.findByProtonId("srv-9")!!.protonUid)
        assertEquals(listOf(200L to "srv-9"), written)
        // Found, not sent here: the row goes onto Proton's copy as an ordinary update.
        assertEquals(
            listOf("srv-9" to OutboxEntity.OpType.UPDATE),
            outbox.entries.values.map { it.protonContactId to it.opType }
        )
    }

    @Test fun push_create_refused_by_item_code_is_quarantined_with_the_code_unless_the_uid_exists() = runTest {
        val refused = CreateContactsResponse(
            code = 1001,
            responses = listOf(CreateContactResponseItem(0, CreateContactResponseBody(code = 2001)))
        )
        val api = WriteFakeApi().apply { createResponse = refused }
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        queuedCreate(outbox, contactMap)
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("local-200" to sampleContact("local-200")),
            serverContacts = mapOf("srv-9" to sampleContact("srv-9"))
        )

        val report = engine.push(testAccount)

        assertEquals(1, report.quarantined)
        val row = outbox.entries.values.single()
        assertTrue(row.quarantined)
        assertEquals("Proton code 2001", row.lastError)

        // The same refusal with the contact already present under our UID is a success.
        api.listedContacts = listOf(ContactMetadataDto(id = "srv-9", uid = ContactSerializer.fallbackUid("local-2")))
        contactMap.upsert(sampleMapping("local-2", rawId = 201L))
        outbox.insert(legacyCreate("local-2", "hash-new", 1_000_000L))
        val engine2 = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("local-2" to sampleContact("local-2")),
            serverContacts = mapOf("srv-9" to sampleContact("srv-9"))
        )
        assertEquals(1, engine2.push(testAccount).created)
        assertNotNull(contactMap.findByProtonId("srv-9"))
    }

    @Test fun push_create_whose_response_carries_no_item_stays_queued_and_is_never_reported_created() = runTest {
        val api = WriteFakeApi().apply { createResponse = CreateContactsResponse(code = 1001, responses = emptyList()) }
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        queuedCreate(outbox, contactMap)
        val written = mutableListOf<Pair<Long, String>>()
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("local-200" to sampleContact("local-200")),
            writtenSourceIds = written
        )

        val report = engine.push(testAccount)

        assertEquals(0, report.created)
        assertEquals(1, report.failed)
        val row = outbox.entries.values.single()
        assertFalse(row.quarantined)
        assertEquals(1, row.attempts)
        assertNotNull(contactMap.findByProtonId("local-200"))
        assertTrue(written.isEmpty())
    }

    @Test fun push_create_accepted_without_a_contact_is_settled_by_the_uid_lookup_only() = runTest {
        val uid = ContactSerializer.fallbackUid("local-200")
        val api = WriteFakeApi().apply {
            createResponse = CreateContactsResponse(
                code = 1001,
                responses = listOf(CreateContactResponseItem(0, CreateContactResponseBody(code = 1000)))
            )
        }
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        queuedCreate(outbox, contactMap)
        val written = mutableListOf<Pair<Long, String>>()
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("local-200" to sampleContact("local-200")),
            serverContacts = mapOf("srv-9" to sampleContact("srv-9")),
            writtenSourceIds = written
        )

        // Nothing under our UID: the CREATE stays queued.
        assertEquals(1, engine.push(testAccount).failed)
        assertNotNull(contactMap.findByProtonId("local-200"))
        assertFalse(outbox.entries.values.single().quarantined)
        assertTrue(written.isEmpty())

        // The contact is there under our UID: recovered like a lost response.
        api.listedContacts = listOf(ContactMetadataDto(id = "srv-9", uid = uid))
        outbox.entries.values.single().let { outbox.entries[it.id] = it.copy(nextAttemptAt = 0L) }
        val report = engine.push(testAccount)
        assertEquals(1, report.created)
        assertNull(contactMap.findByProtonId("local-200"))
        assertEquals(uid, contactMap.findByProtonId("srv-9")!!.protonUid)
        assertEquals(listOf(200L to "srv-9"), written)
        // Found, not sent here: the row goes onto Proton's copy as an ordinary update.
        assertEquals(
            listOf("srv-9" to OutboxEntity.OpType.UPDATE),
            outbox.entries.values.map { it.protonContactId to it.opType }
        )
    }

    // ---- A queued delete meets a change on Proton (ADR-0017, 2026-10-01) ----

    private suspend fun queuedDelete(outbox: WriteFakeOutboxDao) = outbox.insert(
        OutboxEntity(
            protonContactId = "ct-1",
            opType = OutboxEntity.OpType.DELETE,
            payloadHash = "",
            createdAt = 0L
        )
    )

    @Test fun a_delete_of_a_contact_already_gone_on_proton_completes_without_a_request() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        queuedDelete(outbox)
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            fetchServerContact = { throw HttpException(Response.error<Any>(404, "".toResponseBody())) }
        )

        val report = engine.push(testAccount)

        assertEquals(1, report.deleted)
        assertEquals(0, report.quarantined)
        assertNull("nothing is sent for a contact Proton no longer has", api.lastDeleteRequest)
        assertNull(contactMap.findByProtonId("ct-1"))
        assertTrue(outbox.entries.isEmpty())
    }

    @Test fun a_delete_of_a_contact_edited_on_proton_is_held_back_as_a_conflict() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val mergeBases = InMemoryMergeBaseStore()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        queuedDelete(outbox)
        val base = sampleContact("ct-1")
        val edited = base.copy(notes = listOf("added on the web"))
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            serverContacts = mapOf("ct-1" to edited),
            bases = mapOf("ct-1" to base),
            mergeBases = mergeBases
        )

        val report = engine.push(testAccount)

        assertEquals(1, report.conflicted)
        assertNull("the delete is not sent", api.lastDeleteRequest)
        val mapping = contactMap.findByProtonId("ct-1")!!
        assertEquals(SERVER_EDITED_CONFLICT, mapping.lastError)
        assertTrue(outbox.entries.isEmpty())
        val newBase = MergeBaseCodec.load(mergeBases, "ct-1")!!
        assertEquals("Proton's state is the new base", listOf("added on the web"), newBase.notes)
    }

    /** A merge-base store that, like Room, keeps a transaction's writes only if it commits. */
    private class TransactionalBases : MergeBaseStore {
        private val committed = InMemoryMergeBaseStore()
        private var pending: MutableMap<String, ByteArray>? = null

        override suspend fun load(protonContactId: String): ByteArray? =
            pending?.get(protonContactId) ?: committed.load(protonContactId)

        override suspend fun save(protonContactId: String, plaintext: ByteArray) {
            val open = pending
            if (open != null) open[protonContactId] = plaintext else committed.save(protonContactId, plaintext)
        }

        suspend fun transaction(block: suspend () -> Unit) {
            val writes = mutableMapOf<String, ByteArray>().also { pending = it }
            try {
                block()
            } finally {
                pending = null
            }
            writes.forEach { (id, bytes) -> committed.save(id, bytes) }
        }
    }

    @Test fun a_run_stopped_while_it_holds_back_a_delete_does_not_send_that_delete_on_the_next_run() = runTest {
        // Review 2026-12-24 (H1): the new base was saved on its own, before the conflict was
        // recorded. Stopped in between, the next run compared Proton's edited contact with a
        // base that already held the edit, found no change, and deleted it unasked.
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val bases = TransactionalBases()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        queuedDelete(outbox)
        val base = sampleContact("ct-1")
        MergeBaseCodec.save(bases, "ct-1", base)
        val edited = base.copy(notes = listOf("added on the web"))
        val stoppedAtTheConflict = object : ContactMapDao by contactMap {
            override suspend fun markConflict(id: String, error: String) {
                throw CancellationException("process stopped")
            }
        }
        fun engine(dao: ContactMapDao) = ContactWriteEngine(
            contactsApi = api,
            serializer = serializer,
            outboxDao = outbox,
            contactMapDao = dao,
            mergeBases = bases,
            fetchServerContact = { edited },
            inTransaction = bases::transaction,
            clock = { 2_000_000_000L }
        )

        runCatching { engine(stoppedAtTheConflict).push(testAccount) }
        val report = engine(contactMap).push(testAccount)

        assertNull("the edit made on Proton is not deleted", api.lastDeleteRequest)
        assertEquals(1, report.conflicted)
        assertEquals(SERVER_EDITED_CONFLICT, contactMap.findByProtonId("ct-1")!!.lastError)
        assertTrue(outbox.entries.isEmpty())
    }

    @Test fun a_delete_with_no_merge_base_is_held_back_for_the_user() = runTest {
        // Review 2026-12-24 (H2): with nothing to compare, the delete used to go ahead.
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        queuedDelete(outbox)
        val engine = newEngine(api, outbox, contactMap, serverContacts = mapOf("ct-1" to sampleContact("ct-1")))

        val report = engine.push(testAccount)

        assertNull("the delete is not sent", api.lastDeleteRequest)
        assertEquals(1, report.conflicted)
        assertEquals(UNCHECKED_DELETE_CONFLICT, contactMap.findByProtonId("ct-1")!!.lastError)
        assertTrue(outbox.entries.isEmpty())
    }

    @Test fun a_delete_whose_merge_base_cannot_be_read_is_held_back_for_the_user() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val mergeBases = InMemoryMergeBaseStore()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        queuedDelete(outbox)
        mergeBases.save("ct-1", "not a stored contact".toByteArray())
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            serverContacts = mapOf("ct-1" to sampleContact("ct-1")),
            mergeBases = mergeBases
        )

        val report = engine.push(testAccount)

        assertNull("the delete is not sent", api.lastDeleteRequest)
        assertEquals(1, report.conflicted)
        assertEquals(UNCHECKED_DELETE_CONFLICT, contactMap.findByProtonId("ct-1")!!.lastError)
    }

    @Test fun a_delete_of_a_contact_whose_proton_copy_cannot_be_read_is_held_back_for_the_user() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        queuedDelete(outbox)
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            bases = mapOf("ct-1" to sampleContact("ct-1")),
            fetchServerContact = { null }
        )

        val report = engine.push(testAccount)

        assertNull("the delete is not sent", api.lastDeleteRequest)
        assertEquals(1, report.conflicted)
        assertEquals(UNCHECKED_DELETE_CONFLICT, contactMap.findByProtonId("ct-1")!!.lastError)
    }

    @Test fun a_delete_of_a_contact_with_a_card_this_version_cannot_read_is_held_back_for_the_user() = runTest {
        // Review 2026-12-27 (C): the fields this build reads equal the base, so the delete went
        // ahead, though a card it cannot read may be the change made on Proton.
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val base = sampleContact("ct-1")
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        queuedDelete(outbox)
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            serverContacts = mapOf("ct-1" to base.copy(unknownCardTypes = listOf(7))),
            bases = mapOf("ct-1" to base)
        )

        val report = engine.push(testAccount)

        assertNull("the delete is not sent", api.lastDeleteRequest)
        assertEquals(1, report.conflicted)
        assertEquals(UNCHECKED_DELETE_CONFLICT, contactMap.findByProtonId("ct-1")!!.lastError)
        assertTrue(outbox.entries.isEmpty())
    }

    @Test fun a_confirmed_delete_of_a_contact_with_a_card_this_version_cannot_read_is_sent() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val base = sampleContact("ct-1")
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.insert(
            OutboxEntity(
                protonContactId = "ct-1",
                opType = OutboxEntity.OpType.DELETE,
                payloadHash = OutboxEntity.CONFIRMED_DELETE,
                createdAt = 0L
            )
        )
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            serverContacts = mapOf("ct-1" to base.copy(unknownCardTypes = listOf(7))),
            bases = mapOf("ct-1" to base)
        )

        val report = engine.push(testAccount)

        assertEquals("the user was asked and chose to delete", 1, report.deleted)
        assertNotNull(api.lastDeleteRequest)
    }

    @Test fun a_delete_the_user_confirmed_is_sent_even_with_nothing_to_compare() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.insert(
            OutboxEntity(
                protonContactId = "ct-1",
                opType = OutboxEntity.OpType.DELETE,
                payloadHash = OutboxEntity.CONFIRMED_DELETE,
                createdAt = 0L
            )
        )
        val engine = newEngine(api, outbox, contactMap, serverContacts = mapOf("ct-1" to sampleContact("ct-1")))

        val report = engine.push(testAccount)

        assertEquals(1, report.deleted)
        assertNotNull(api.lastDeleteRequest)
    }

    @Test fun a_confirmed_delete_of_a_contact_edited_on_proton_since_is_still_held_back() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.insert(
            OutboxEntity(
                protonContactId = "ct-1",
                opType = OutboxEntity.OpType.DELETE,
                payloadHash = OutboxEntity.CONFIRMED_DELETE,
                createdAt = 0L
            )
        )
        val base = sampleContact("ct-1")
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            serverContacts = mapOf("ct-1" to base.copy(notes = listOf("added on the web"))),
            bases = mapOf("ct-1" to base)
        )

        val report = engine.push(testAccount)

        assertNull(api.lastDeleteRequest)
        assertEquals(1, report.conflicted)
        assertEquals(SERVER_EDITED_CONFLICT, contactMap.findByProtonId("ct-1")!!.lastError)
    }

    @Test fun detectChanges_logs_a_contact_by_a_tag_not_by_its_proton_id() = runTest {
        // Review 2026-12-24 (L1): the line wrote the Proton contact id as it is.
        val lines = mutableListOf<String>()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("proton-id-Zx81", rawId = 100L))
        val engine = ContactWriteEngine(
            contactsApi = WriteFakeApi(),
            serializer = serializer,
            outboxDao = WriteFakeOutboxDao(),
            contactMapDao = contactMap,
            readDirtyContacts = { listOf(DirtyContact(100L, "proton-id-Zx81", isDirty = false, isDeleted = true)) },
            logger = RedactingLogger(tag = "t", sink = { _, _, msg, _ -> lines += msg })
        )

        engine.detectChanges(testAccount)

        assertTrue(lines.any { it.contains("idTag=${"proton-id-Zx81".hashCode()}") })
        assertTrue(lines.none { it.contains("proton-id-Zx81") })
    }

    @Test fun detectChanges_a_deleted_row_awaiting_the_unchecked_delete_decision_queues_no_delete() = runTest {
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        contactMap.markConflict("ct-1", UNCHECKED_DELETE_CONFLICT)
        val engine = newEngine(
            outbox = outbox,
            contactMap = contactMap,
            dirtyContacts = listOf(DirtyContact(100L, "ct-1", isDirty = false, isDeleted = true))
        )

        engine.detectChanges(testAccount)

        assertTrue("the tombstone is the question, not a new deletion", outbox.entries.isEmpty())
    }

    @Test fun a_deleted_row_whose_mapping_was_lost_gets_one_so_its_held_delete_can_ask() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            dirtyContacts = listOf(DirtyContact(100L, "ct-1", isDirty = false, isDeleted = true)),
            serverContacts = mapOf("ct-1" to sampleContact("ct-1")),
            clock = { 1L + ContactWriteEngine.GRACE_PERIOD_MS + 1 }
        )
        engine.detectChanges(testAccount)
        outbox.entries.values.single().let { outbox.entries[it.id] = it.copy(createdAt = 0L) }

        val report = engine.push(testAccount)

        assertNull("the delete is not sent", api.lastDeleteRequest)
        assertEquals(1, report.conflicted)
        val mapping = contactMap.findByProtonId("ct-1")!!
        assertEquals(UNCHECKED_DELETE_CONFLICT, mapping.lastError)
        assertEquals(100L, mapping.androidRawContactId)
    }

    @Test fun a_run_whose_account_was_removed_does_not_record_a_held_delete() = runTest {
        // Review 2026-12-24 (H3): a run could outlive its account and write after the wipe.
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        queuedDelete(outbox)
        val engine = ContactWriteEngine(
            contactsApi = api,
            serializer = serializer,
            outboxDao = outbox,
            contactMapDao = contactMap,
            fetchServerContact = { sampleContact("ct-1") },
            runIsCurrent = { false },
            clock = { 2_000_000_000L }
        )

        runCatching { engine.push(testAccount) }

        assertNull("no conflict is written", contactMap.findByProtonId("ct-1")!!.lastError)
        assertEquals("the queue is left as it was", 1, outbox.entries.size)
        assertNull(api.lastDeleteRequest)
    }

    @Test fun a_run_whose_account_was_removed_does_not_record_the_create_it_sent() = runTest {
        val api = WriteFakeApi().apply {
            createResponse = CreateContactsResponse(
                code = 1000,
                responses = listOf(
                    CreateContactResponseItem(
                        index = 0,
                        response = CreateContactResponseBody(
                            code = 1000,
                            contact = ContactDto(id = "srv-99", uid = "uid-99")
                        )
                    )
                )
            )
        }
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val written = mutableListOf<Pair<Long, String>>()
        outbox.insert(
            OutboxEntity(
                protonContactId = "local-42",
                opType = OutboxEntity.OpType.CREATE,
                payloadHash = "h",
                createdAt = 1_000_000L
            )
        )
        val engine = newEngine(
            api = api,
            outbox = outbox,
            contactMap = contactMap,
            contacts = mapOf("local-42" to sampleContact("local-42")),
            writtenSourceIds = written,
            // The account goes while the create is on its way to Proton.
            runIsCurrent = { api.lastCreateRequest == null }
        )

        runCatching { engine.push(testAccount) }

        assertNotNull("the create did reach Proton", api.lastCreateRequest)
        assertNull("no mapping is written for the removed account", contactMap.findByProtonId("srv-99"))
        assertTrue("and no row is stamped", written.isEmpty())
    }

    @Test fun a_delete_undone_on_the_phone_is_dropped_without_a_request() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        queuedDelete(outbox)
        // An undo clears DELETED without DIRTY: only the live row tells.
        val engine = newEngine(api, outbox, contactMap, hasLiveRow = { _, id -> id == "ct-1" })

        val report = engine.push(testAccount)

        assertNull("nothing is deleted on Proton", api.lastDeleteRequest)
        assertTrue(outbox.entries.isEmpty())
        assertNotNull("the contact stays mapped", contactMap.findByProtonId("ct-1"))
        assertEquals(0, report.deleted)
    }

    @Test fun a_delete_of_a_contact_unchanged_on_proton_is_sent() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        queuedDelete(outbox)
        val base = sampleContact("ct-1")
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            serverContacts = mapOf("ct-1" to base),
            bases = mapOf("ct-1" to base)
        )

        val report = engine.push(testAccount)

        assertEquals(1, report.deleted)
        assertNotNull(api.lastDeleteRequest)
    }

    @Test fun a_delete_of_a_contact_with_a_photo_unchanged_on_proton_is_sent() = runTest {
        // The base keeps the photo bytes; only the photo digests may decide a photo change.
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        queuedDelete(outbox)
        val withPhoto = sampleContact("ct-1").copy(photo = DecryptedPhoto(data = byteArrayOf(1, 2, 3, 4)))
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            serverContacts = mapOf("ct-1" to withPhoto),
            bases = mapOf("ct-1" to withPhoto)
        )

        val report = engine.push(testAccount)

        assertEquals(0, report.conflicted)
        assertEquals(1, report.deleted)
        assertNotNull(api.lastDeleteRequest)
    }

    @Test fun a_delete_of_a_contact_whose_photo_changed_on_proton_is_held_back_as_a_conflict() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        queuedDelete(outbox)
        val base = sampleContact("ct-1").copy(photo = DecryptedPhoto(data = byteArrayOf(1, 2, 3, 4)))
        val newPhoto = base.copy(photo = DecryptedPhoto(data = byteArrayOf(5, 6, 7, 8)))
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            serverContacts = mapOf("ct-1" to newPhoto),
            bases = mapOf("ct-1" to base)
        )

        val report = engine.push(testAccount)

        assertEquals(1, report.conflicted)
        assertNull("the delete is not sent", api.lastDeleteRequest)
    }

    @Test fun push_update_of_a_contact_deleted_on_proton_becomes_a_server_deleted_conflict() = runTest {
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.insert(
            OutboxEntity(
                protonContactId = "ct-1",
                opType = OutboxEntity.OpType.UPDATE,
                payloadHash = "h",
                createdAt = 0L
            )
        )
        val engine = newEngine(
            outbox = outbox,
            contactMap = contactMap,
            contacts = mapOf("ct-1" to sampleContact("ct-1")),
            fetchServerContact = { throw HttpException(Response.error<Any>(404, "".toResponseBody())) }
        )

        val report = engine.push(testAccount)

        assertEquals(1, report.conflicted)
        assertEquals(0, report.quarantined)
        val mapping = contactMap.findByProtonId("ct-1")!!
        assertEquals(ContactMapEntity.Status.CONFLICT, mapping.syncStatus)
        assertEquals(SERVER_DELETED_CONFLICT, mapping.lastError)
        assertTrue(outbox.entries.isEmpty())
    }

    // Live 2026-10-01: Proton answers a fetch of a deleted contact with HTTP 422, Code 2501.
    private fun contactGone() = http(422, """{"Code":2501,"Error":"Contact does not exist"}""")

    @Test fun push_update_of_a_contact_proton_reports_as_not_existing_becomes_a_server_deleted_conflict() = runTest {
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.insert(
            OutboxEntity(
                protonContactId = "ct-1",
                opType = OutboxEntity.OpType.UPDATE,
                payloadHash = "h",
                createdAt = 0L
            )
        )
        val engine = newEngine(
            outbox = outbox,
            contactMap = contactMap,
            contacts = mapOf("ct-1" to sampleContact("ct-1")),
            fetchServerContact = { throw contactGone() }
        )

        val report = engine.push(testAccount)

        assertEquals(1, report.conflicted)
        assertEquals(0, report.quarantined)
        assertEquals(SERVER_DELETED_CONFLICT, contactMap.findByProtonId("ct-1")!!.lastError)
        assertTrue(outbox.entries.isEmpty())
    }

    @Test fun a_delete_of_a_contact_proton_reports_as_not_existing_completes_without_a_request() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        queuedDelete(outbox)
        val engine = newEngine(api, outbox, contactMap, fetchServerContact = { throw contactGone() })

        val report = engine.push(testAccount)

        assertEquals(1, report.deleted)
        assertEquals(0, report.quarantined)
        assertNull(api.lastDeleteRequest)
        assertTrue(outbox.entries.isEmpty())
    }

    @Test fun another_422_is_still_quarantined_with_its_proton_code() = runTest {
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.insert(
            OutboxEntity(
                protonContactId = "ct-1",
                opType = OutboxEntity.OpType.UPDATE,
                payloadHash = "h",
                createdAt = 0L
            )
        )
        val engine = newEngine(
            outbox = outbox,
            contactMap = contactMap,
            contacts = mapOf("ct-1" to sampleContact("ct-1")),
            fetchServerContact = { throw http(422, """{"Code":2001,"Error":"x"}""") }
        )

        val report = engine.push(testAccount)

        assertEquals(1, report.quarantined)
        assertEquals("HTTP 422, Proton code 2001", outbox.entries.values.single().lastError)
    }

    @Test fun push_delete_without_an_item_acknowledgement_stays_queued() = runTest {
        val api = WriteFakeApi().apply { deleteAckMissing = true }
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.insert(
            OutboxEntity(
                protonContactId = "ct-1",
                opType = OutboxEntity.OpType.DELETE,
                payloadHash = "",
                createdAt = 0L
            )
        )
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            serverContacts = mapOf("ct-1" to sampleContact("ct-1")),
            bases = mapOf("ct-1" to sampleContact("ct-1"))
        )

        val report = engine.push(testAccount)

        assertEquals(0, report.deleted)
        assertEquals(1, report.failed)
        assertFalse(outbox.entries.values.single().quarantined)
        assertNotNull(contactMap.findByProtonId("ct-1"))
    }

    @Test fun push_delete_refused_by_item_code_is_quarantined_with_the_code() = runTest {
        val api = WriteFakeApi().apply { deleteItemCode = 2501 }
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.insert(
            OutboxEntity(
                protonContactId = "ct-1",
                opType = OutboxEntity.OpType.DELETE,
                payloadHash = "",
                createdAt = 1L
            )
        )
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            clock = { 1L + ContactWriteEngine.GRACE_PERIOD_MS + 1 },
            serverContacts = mapOf("ct-1" to sampleContact("ct-1")),
            bases = mapOf("ct-1" to sampleContact("ct-1"))
        )

        val report = engine.push()

        assertEquals(1, report.quarantined)
        assertEquals("Proton code 2501", outbox.entries.values.single().lastError)
        assertNotNull("the mapping stays until Proton accepts the delete", contactMap.findByProtonId("ct-1"))
    }

    // ---- ADR-0017 §2 Choice 2C: an update patches the server's cards ----

    /** Decrypts nothing: the "server" cards are plaintext vCards tagged with their real types. */
    private val carrierProcessor = ContactProcessor(
        ContactDecrypter(
            cryptoOp = { request ->
                when (request) {
                    is CardCryptoRequest.VerifyOnly -> CardCryptoOutcome(request.data, verified = true)
                    is CardCryptoRequest.DecryptAndVerify -> CardCryptoOutcome(request.armored, verified = true)
                    is CardCryptoRequest.DecryptOnly -> CardCryptoOutcome(request.armored, verified = false)
                }
            }
        )
    )

    private fun richServerContact(
        id: String = "ct-1",
        note: String = "old",
        photoBase64: String? = null
    ): DecryptedContact {
        val signed = "BEGIN:VCARD\nVERSION:4.0\nFN:Alice\nUID:uid-1\nitem1.EMAIL;PREF=1:alice@proton.me\n" +
            "item1.KEY:data:application/pgp-keys;base64,AAAA\nEND:VCARD"
        val photoLine = photoBase64?.let { "PHOTO;MEDIATYPE=image/jpeg:data:image/jpeg;base64,$it\n" }.orEmpty()
        val encrypted = "BEGIN:VCARD\nVERSION:4.0\nTEL;TYPE=cell:+15550001\nBDAY:19800101\nCATEGORIES:Friends\n" +
            "NOTE:$note\n${photoLine}END:VCARD"
        return carrierProcessor.process(
            ContactDto(
                id = id,
                uid = "uid-1",
                cards = listOf(
                    ContactCardDto(type = CardType.SIGNED.wireValue, data = signed, signature = "s"),
                    ContactCardDto(type = CardType.ENCRYPTED_AND_SIGNED.wireValue, data = encrypted, signature = "s")
                )
            )
        )
    }

    private fun UpdateContactRequest.card(type: CardType) = cards.single { it.type == type.wireValue }.data

    @Test fun push_update_patches_the_server_cards_and_keeps_unowned_properties() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val server = richServerContact(note = "old")
        val local = MergeBaseCodec.canonical(server)!!.copy(notes = listOf("new"))
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, "h", 1_000_000L)
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("ct-1" to local),
            serverContacts = mapOf("ct-1" to server),
            bases = mapOf("ct-1" to server)
        )

        val report = engine.push()

        assertEquals(1, report.updated)
        val request = api.lastUpdateRequest!!
        assertEquals(2, request.cards.size)
        val signed = request.card(CardType.SIGNED)
        assertTrue(signed.contains("UID:uid-1"))
        assertTrue(signed.contains("item1.EMAIL;PREF=1:alice@proton.me"))
        assertTrue(signed.contains("item1.KEY:"))
        val encrypted = request.card(CardType.ENCRYPTED_AND_SIGNED)
        assertTrue(encrypted.contains("BDAY:19800101"))
        assertTrue(encrypted.contains("CATEGORIES:Friends"))
        assertTrue(encrypted.contains("TEL;TYPE=cell:+15550001"))
        assertTrue(encrypted.contains("NOTE:new"))
        assertFalse(encrypted.contains("NOTE:old"))
    }

    @Test fun an_update_without_an_encryption_key_is_set_aside_not_encrypted_to_another_key() = runTest {
        // Review 2026-11-17, F1: the primary ring has no key flagged for encryption.
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val server = richServerContact(note = "old")
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, "h", 1_000_000L)
        val noEncryptionKey: CardEncryptOp = { request ->
            when (request) {
                is CardEncryptRequest.SignOnly -> CardEncryptOutcome(data = request.plaintext, signature = "sig")
                is CardEncryptRequest.EncryptAndSign -> throw NoEncryptionKeyException()
            }
        }
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("ct-1" to MergeBaseCodec.canonical(server)!!.copy(notes = listOf("new"))),
            serverContacts = mapOf("ct-1" to server),
            bases = mapOf("ct-1" to server),
            serializer = ContactSerializer(encryptOp = noEncryptionKey)
        )

        val report = engine.push()

        assertEquals(1, report.quarantined)
        assertNull(api.lastUpdateRequest)
        assertEquals("no encryption key", outbox.entries.values.single().lastError)
    }

    /** Proton's copy as [richServerContact] builds it, with signatures that do not verify. */
    private fun tamperedServerContact(note: String = "old"): DecryptedContact {
        val failing = ContactProcessor(
            ContactDecrypter(
                cryptoOp = { request ->
                    when (request) {
                        is CardCryptoRequest.VerifyOnly -> CardCryptoOutcome(request.data, verified = false)
                        is CardCryptoRequest.DecryptAndVerify -> CardCryptoOutcome(request.armored, verified = false)
                        is CardCryptoRequest.DecryptOnly -> CardCryptoOutcome(request.armored, verified = false)
                    }
                }
            )
        )
        val signed = "BEGIN:VCARD\nVERSION:4.0\nFN:Alice\nUID:uid-1\nitem1.EMAIL;PREF=1:alice@proton.me\nEND:VCARD"
        val encrypted = "BEGIN:VCARD\nVERSION:4.0\nTEL;TYPE=cell:+15550001\nNOTE:$note\nEND:VCARD"
        return failing.process(
            ContactDto(
                id = "ct-1",
                uid = "uid-1",
                cards = listOf(
                    ContactCardDto(type = CardType.SIGNED.wireValue, data = signed, signature = "s"),
                    ContactCardDto(type = CardType.ENCRYPTED_AND_SIGNED.wireValue, data = encrypted, signature = "s")
                )
            )
        )
    }

    @Test fun an_edit_does_not_re_sign_a_copy_whose_signature_failed_until_the_user_chooses() = runTest {
        // Review 2026-11-17, F3: every card is signed again on the way out, so an unrelated edit
        // would have vouched for Proton's copy with the user's key. The mapping still says
        // "verified" (the pull has not seen the failure), and the user is asked once, not forever.
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val server = tamperedServerContact()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, "h", 1_000_000L)
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("ct-1" to MergeBaseCodec.canonical(server)!!.copy(notes = listOf("new"))),
            serverContacts = mapOf("ct-1" to server),
            bases = mapOf("ct-1" to server)
        )

        engine.push()

        assertNull("nothing is signed before the user decides", api.lastUpdateRequest)
        val parked = contactMap.findByProtonId("ct-1")!!
        assertEquals(UNVERIFIED_CONFLICT, parked.lastError)
        assertTrue(parked.isSigned)
        assertFalse(parked.isVerified)
        assertTrue(outbox.entries.isEmpty())

        resolveConflict(contactMap, outbox, "ct-1", useLocal = true, now = 1_000_000L) { it() }
        engine.push()

        assertNotNull("the user chose the phone version: it is signed and sent", api.lastUpdateRequest)
        assertTrue(outbox.entries.isEmpty())
    }

    @Test fun keeping_proton_version_of_a_copy_whose_signature_failed_sends_nothing() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val server = tamperedServerContact()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, "h", 1_000_000L)
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("ct-1" to MergeBaseCodec.canonical(server)!!.copy(notes = listOf("new"))),
            serverContacts = mapOf("ct-1" to server),
            bases = mapOf("ct-1" to server)
        )
        engine.push()

        resolveConflict(contactMap, outbox, "ct-1", useLocal = false, now = 1_000_000L) { it() }
        engine.push()

        assertNull(api.lastUpdateRequest)
        assertTrue(outbox.entries.isEmpty())
    }

    @Test fun an_edit_does_not_sign_what_an_unsigned_card_added_to_a_signed_contact() = runTest {
        // Review 2026-12-24: the signed cards verify, so the hold of 2026-11-17 saw nothing, and
        // the edit moved the key of the unsigned card into the signed card under the user's
        // signature. Now the user is asked first, and that key is sent in no case.
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val trusted = richServerContact()
        val planted = "BEGIN:VCARD\nVERSION:4.0\nitem1.KEY;PREF=1:data:application/pgp-keys;base64,UExBTlRFRA==\n" +
            "item1.X-PM-ENCRYPT:true\nTEL;TYPE=work:+15559999\nEND:VCARD"
        val server = carrierProcessor.process(
            ContactDto(
                id = "ct-1",
                uid = "uid-1",
                cards = trusted.cards.map { ContactCardDto(type = it.originalType.wireValue, data = it.plaintext, signature = "s") } +
                    ContactCardDto(type = CardType.CLEAR_TEXT.wireValue, data = planted, signature = null)
            )
        )
        assertFalse("the pull records such a copy as not verified", server.verified)
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, "h", 1_000_000L)
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("ct-1" to MergeBaseCodec.canonical(server)!!.copy(notes = listOf("new"))),
            serverContacts = mapOf("ct-1" to server),
            bases = mapOf("ct-1" to server)
        )

        engine.push()

        assertNull("nothing is signed before the user decides", api.lastUpdateRequest)
        val parked = contactMap.findByProtonId("ct-1")!!
        assertEquals(UNVERIFIED_CONFLICT, parked.lastError)
        assertFalse(parked.isVerified)

        resolveConflict(contactMap, outbox, "ct-1", useLocal = true, now = 1_000_000L) { it() }
        engine.push()

        val sent = api.lastUpdateRequest!!
        assertTrue("the phone version goes out", sent.card(CardType.ENCRYPTED_AND_SIGNED).contains("NOTE:new"))
        assertTrue("the key the signed card held stays", sent.card(CardType.SIGNED).contains("base64,AAAA"))
        assertTrue("the planted key is sent in no card", sent.cards.none { it.data.contains("UExBTlRFRA==") })
        assertTrue(sent.cards.none { it.data.contains("X-PM-ENCRYPT") })
    }

    @Test fun an_edit_of_a_contact_with_no_signature_is_signed_and_sent_as_before() = runTest {
        // Only a failed signature asks first; an unsigned contact is signed on save, as
        // Proton's web app does (owner's decision, 2026-11-17).
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val server = carrierProcessor.process(
            ContactDto(
                id = "ct-1",
                uid = "uid-1",
                cards = listOf(
                    ContactCardDto(
                        type = CardType.CLEAR_TEXT.wireValue,
                        data = "BEGIN:VCARD\nVERSION:4.0\nFN:Alice\nUID:uid-1\nEND:VCARD",
                        signature = null
                    ),
                    ContactCardDto(
                        type = CardType.ENCRYPTED.wireValue,
                        data = "BEGIN:VCARD\nVERSION:4.0\nNOTE:old\nEND:VCARD",
                        signature = null
                    )
                )
            )
        )
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L).copy(isSigned = false, isVerified = false))
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, "h", 1_000_000L)
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("ct-1" to MergeBaseCodec.canonical(server)!!.copy(notes = listOf("new"))),
            serverContacts = mapOf("ct-1" to server),
            bases = mapOf("ct-1" to server)
        )

        val report = engine.push()

        assertEquals(1, report.updated)
        assertNotNull(api.lastUpdateRequest)
    }

    @Test fun push_update_with_nothing_left_to_change_completes_without_a_PUT() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val server = richServerContact()
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, "h", 1_000_000L)
        val bases = InMemoryMergeBaseStore()
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("ct-1" to MergeBaseCodec.canonical(server)!!),
            serverContacts = mapOf("ct-1" to server),
            bases = mapOf("ct-1" to server),
            mergeBases = bases
        )

        val report = engine.push()

        assertEquals(1, report.updated)
        assertNull(api.lastUpdateRequest)
        assertTrue(outbox.entries.isEmpty())
        assertEquals(ContactMapEntity.Status.CLEAN, contactMap.findByProtonId("ct-1")!!.syncStatus)
        assertNotNull(bases.load("ct-1"))
    }

    @Test fun push_force_update_still_patches_the_server_cards() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val server = richServerContact(note = "server")
        val local = MergeBaseCodec.canonical(server)!!.copy(notes = listOf("phone"))
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.FORCE_UPDATE, "", 1_000_000L)
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("ct-1" to local),
            serverContacts = mapOf("ct-1" to server)
        )

        engine.push()

        val encrypted = api.lastUpdateRequest!!.card(CardType.ENCRYPTED_AND_SIGNED)
        assertTrue(encrypted.contains("NOTE:phone"))
        assertTrue(encrypted.contains("BDAY:19800101"))
        assertTrue(encrypted.contains("CATEGORIES:Friends"))
    }

    @Test fun push_update_keeps_a_newer_server_photo_through_an_unrelated_local_edit() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val photoA = byteArrayOf(1, 1, 1)
        val localA = byteArrayOf(1, 1, 2) // the provider's re-encoding of A
        val photoB = byteArrayOf(2, 2, 2)
        val b64 = java.util.Base64.getEncoder()
        val serverWithB = richServerContact(photoBase64 = b64.encodeToString(photoB))
        val base = richServerContact(photoBase64 = b64.encodeToString(photoA))
            .copy(localPhotoHash = PhotoHash.of(localA))
        val local = MergeBaseCodec.canonical(base)!!.copy(
            notes = listOf("edited"),
            photo = DecryptedPhoto(localA)
        )
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, "h", 1_000_000L)
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts = mapOf("ct-1" to local),
            serverContacts = mapOf("ct-1" to serverWithB),
            bases = mapOf("ct-1" to base)
        )

        val report = engine.push()

        assertEquals(0, report.conflicted)
        val encrypted = api.lastUpdateRequest!!.card(CardType.ENCRYPTED_AND_SIGNED)
        assertTrue(encrypted.contains(b64.encodeToString(photoB)))
        assertTrue(encrypted.contains("NOTE:edited"))
    }

    @Test fun push_cancelled_mid_flight_leaves_the_row_retryable_and_propagates() = runTest {
        val api = WriteFakeApi()
        val gate = CompletableDeferred<Unit>()
        api.onUpdate = { gate.await() }
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        val contacts = mapOf("ct-1" to sampleContact("ct-1"))
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L))
        outbox.enqueue("ct-1", OutboxEntity.OpType.UPDATE, "h1", 1L)
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contacts.locallyEdited(),
            serverContacts = contacts,
            bases = contacts
        )

        val job = launch { engine.push() }
        advanceUntilIdle()
        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
        val row = outbox.entries.values.single()
        assertFalse("a cancelled push is not a failure", row.quarantined)
        assertEquals(0, row.attempts)
    }

    // --- Contact groups (ADR-0027) ---

    private val groupLabels = mapOf(7L to "L-friends", 8L to "L-work")

    private fun email(id: String, vararg labels: String) =
        ContactEmailDto(id = id, email = "$id@proton.me", contactId = "ct-1", labelIds = labels.toList())

    /** An UPDATE whose cards match Proton's: only the phone's groups ([rowGroups]) can differ. */
    private suspend fun groupPush(
        api: WriteFakeApi,
        rowGroups: List<Long>,
        base: String?,
        outbox: WriteFakeOutboxDao = WriteFakeOutboxDao(),
        contactMap: WriteFakeContactMapDao = WriteFakeContactMapDao(),
        labelIds: Map<Long, String> = groupLabels
    ): WriteReport {
        val contacts = mapOf("ct-1" to sampleContact("ct-1"))
        contactMap.upsert(sampleMapping("ct-1", rawId = 100L).copy(serverLabelIds = base))
        outbox.insert(
            OutboxEntity(
                protonContactId = "ct-1",
                opType = OutboxEntity.OpType.UPDATE,
                payloadHash = "h",
                createdAt = 1L
            )
        )
        val row = DecryptedContactToRow.convert(sampleContact("ct-1"))!!
            .copy(sourceId = "ct-1", groupRowIds = rowGroups)
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contactRows = mapOf(100L to row),
            serverContacts = contacts,
            bases = contacts,
            groupLabelIds = labelIds
        )
        return engine.push(testAccount)
    }

    @Test fun a_group_joined_on_the_phone_labels_every_email_of_the_contact() = runTest {
        val api = WriteFakeApi().apply { serverEmails = listOf(email("e1", "L-work"), email("e2")) }
        val outbox = WriteFakeOutboxDao()

        val report = groupPush(api, rowGroups = listOf(7L, 8L), base = "L-work", outbox = outbox)

        assertEquals(listOf(LabelContactEmailsRequest("L-friends", listOf("e1", "e2"))), api.labelled)
        assertTrue(api.unlabelled.isEmpty())
        assertNull("the cards did not change, so nothing is PUT", api.lastUpdateRequest)
        assertEquals(1, report.pushed)
        assertTrue(outbox.entries.isEmpty())
    }

    @Test fun a_group_left_on_the_phone_unlabels_only_the_emails_that_carry_it() = runTest {
        val api = WriteFakeApi().apply { serverEmails = listOf(email("e1", "L-friends", "L-work"), email("e2", "L-work")) }

        groupPush(api, rowGroups = listOf(8L), base = "L-friends,L-work")

        assertEquals(listOf(LabelContactEmailsRequest("L-friends", listOf("e1"))), api.unlabelled)
        assertTrue(api.labelled.isEmpty())
    }

    @Test fun a_group_that_is_gone_from_the_phone_is_not_read_as_a_group_the_contact_left() = runTest {
        // Review 2026-12-24: a group deleted on the phone takes its memberships with it, and
        // every member was then unlabelled on Proton. Without the group on the phone, nobody
        // can have taken the contact out of it there. The group it really left still goes.
        val api = WriteFakeApi().apply {
            serverEmails = listOf(email("e1", "L-friends", "L-work", "L-club"))
        }

        groupPush(
            api,
            rowGroups = emptyList(),
            base = "L-club,L-friends,L-work",
            labelIds = mapOf(7L to "L-friends", 9L to "L-club")
        )

        assertEquals(listOf("L-club", "L-friends"), api.unlabelled.map { it.labelId }.sorted())
        assertTrue(api.labelled.isEmpty())
    }

    @Test fun groups_changed_on_proton_since_the_base_are_left_alone() = runTest {
        // Proton added L-other since the base; the phone only joined L-friends.
        val api = WriteFakeApi().apply { serverEmails = listOf(email("e1", "L-work", "L-other")) }

        groupPush(api, rowGroups = listOf(7L, 8L), base = "L-work")

        assertEquals(listOf("L-friends"), api.labelled.map { it.labelId })
        assertTrue(api.unlabelled.isEmpty())
    }

    @Test fun an_unknown_base_pushes_no_group_change() = runTest {
        val api = WriteFakeApi().apply { serverEmails = listOf(email("e1")) }
        val outbox = WriteFakeOutboxDao()

        groupPush(api, rowGroups = listOf(7L), base = null, outbox = outbox)

        assertTrue(api.labelled.isEmpty() && api.unlabelled.isEmpty())
        assertTrue("the rest of the update completes", outbox.entries.isEmpty())
    }

    @Test fun unreadable_phone_groups_never_read_as_leaving_every_group() = runTest {
        val api = WriteFakeApi().apply { serverEmails = listOf(email("e1", "L-work")) }

        groupPush(api, rowGroups = listOf(8L), base = "L-work", labelIds = emptyMap())

        assertTrue(api.unlabelled.isEmpty())
    }

    @Test fun joining_a_group_without_an_email_is_refused_and_the_contact_refetched() = runTest {
        val api = WriteFakeApi()
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()

        val report = groupPush(api, rowGroups = listOf(7L), base = "", outbox = outbox, contactMap = contactMap)

        assertEquals(1, report.quarantined)
        assertTrue(api.labelled.isEmpty())
        val entry = outbox.entries.values.single()
        assertTrue(entry.quarantined)
        assertEquals(GROUP_NEEDS_EMAIL, entry.lastError)
        val mapping = contactMap.findByProtonId("ct-1")!!
        assertEquals("marked for a refetch", 0L, mapping.modifyTime)
        assertEquals("", mapping.contentHash)
    }

    @Test fun a_refused_label_is_listed_with_protons_code() = runTest {
        val api = WriteFakeApi().apply {
            serverEmails = listOf(email("e1"))
            labelItemCode = 2001
        }
        val outbox = WriteFakeOutboxDao()

        groupPush(api, rowGroups = listOf(7L), base = "", outbox = outbox)

        val entry = outbox.entries.values.single()
        assertTrue(entry.quarantined)
        assertEquals("Proton code 2001", entry.lastError)
    }

    @Test fun a_contact_created_in_a_group_is_labelled_right_after_the_create() = runTest {
        val api = WriteFakeApi().apply {
            createResponse = CreateContactsResponse(
                code = 1000,
                responses = listOf(
                    CreateContactResponseItem(
                        index = 0,
                        response = CreateContactResponseBody(
                            code = 1000,
                            contact = ContactDto(id = "server-ct-1", uid = "server-uid-1")
                        )
                    )
                )
            )
            serverEmails = listOf(email("e1"))
        }
        val outbox = WriteFakeOutboxDao()
        val contactMap = WriteFakeContactMapDao()
        // A phone-created contact: its local id names the raw contact (local-1 → raw 1), no mapping yet.
        outbox.insert(
            OutboxEntity(
                protonContactId = "local-1",
                opType = OutboxEntity.OpType.CREATE,
                payloadHash = "h",
                createdAt = 1L
            )
        )
        val row = DecryptedContactToRow.convert(sampleContact("local-1"))!!
            .copy(sourceId = "local-1", groupRowIds = listOf(7L))
        val engine = newEngine(
            api,
            outbox,
            contactMap,
            contactRows = mapOf(1L to row),
            serverContacts = mapOf("server-ct-1" to sampleContact("server-ct-1")),
            groupLabelIds = groupLabels
        )

        val report = engine.push(testAccount)

        assertEquals(1, report.created)
        assertEquals(listOf(LabelContactEmailsRequest("L-friends", listOf("e1"))), api.labelled)
        assertTrue(outbox.entries.isEmpty())
        assertEquals("", contactMap.findByProtonId("server-ct-1")!!.serverLabelIds)
    }

    // Test factory: all seams optional, so the parameter count is by design.
    @Suppress("LongParameterList")
    private suspend fun newEngine(
        api: WriteFakeApi = WriteFakeApi(),
        outbox: WriteFakeOutboxDao = WriteFakeOutboxDao(),
        contactMap: WriteFakeContactMapDao = WriteFakeContactMapDao(),
        contacts: Map<String, DecryptedContact> = emptyMap(),
        dirtyContacts: List<DirtyContact> = emptyList(),
        contactRows: Map<Long, ContactRow> = emptyMap(),
        clearedFlags: MutableList<Long>? = null,
        purgedRows: MutableList<Long>? = null,
        onClearDirty: (Long) -> Unit = {},
        serverContacts: Map<String, DecryptedContact> = emptyMap(),
        writtenSourceIds: MutableList<Pair<Long, String>>? = null,
        clock: () -> Long = { 2_000_000_000L },
        bases: Map<String, DecryptedContact> = emptyMap(),
        runIsCurrent: () -> Boolean = { true },
        mergeBases: InMemoryMergeBaseStore = InMemoryMergeBaseStore(),
        fetchServerContact: suspend (String) -> DecryptedContact? = { id -> serverContacts[id] },
        hasLiveRow: suspend (Account, String) -> Boolean = { _, _ -> false },
        liveRawIds: Map<String, Long> = emptyMap(),
        fitPhoto: (DecryptedPhoto) -> DecryptedPhoto? = { it },
        onProgress: (SyncPhase, Int, Int) -> Unit = { _, _, _ -> },
        groupLabelIds: Map<Long, String> = emptyMap(),
        recordAdjustments: suspend (String, Set<ProtonAdjustment>) -> Unit = { _, _ -> },
        serializer: ContactSerializer = this.serializer
    ): ContactWriteEngine {
        bases.forEach { (id, contact) -> MergeBaseCodec.save(mergeBases, id, contact) }
        return ContactWriteEngine(
            contactsApi = api,
            serializer = serializer,
            outboxDao = outbox,
            contactMapDao = contactMap,
            mergeBases = mergeBases,
            readDirtyContacts = { dirtyContacts },
            // A row by raw id, or — for the push tests — the contact keyed by source id, projected to its row.
            readContactRow = { rawId, sourceId ->
                contactRows[rawId]
                    ?: contacts[sourceId]?.let { DecryptedContactToRow.convert(it)?.copy(sourceId = sourceId) }
            },
            clearDirtyFlag = { _, rawId ->
                clearedFlags?.add(rawId)
                onClearDirty(rawId)
            },
            purgeRow = { _, rawId -> purgedRows?.add(rawId) },
            // Like the provider write's withContext, it notices a cancelled run.
            writeSourceId = { _, rawId, sourceId ->
                currentCoroutineContext().ensureActive()
                writtenSourceIds?.add(rawId to sourceId)
            },
            fetchServerContact = fetchServerContact,
            hasLiveRow = hasLiveRow,
            liveRawId = { _, id -> liveRawIds[id] },
            fitPhoto = fitPhoto,
            onProgress = onProgress,
            groupLabelIds = { groupLabelIds },
            recordAdjustments = recordAdjustments,
            runIsCurrent = runIsCurrent,
            clock = clock
        )
    }

    private fun legacyCreate(contactId: String, hash: String, createdAt: Long) = OutboxEntity(
        protonContactId = contactId,
        opType = OutboxEntity.OpType.CREATE,
        payloadHash = hash,
        createdAt = createdAt
    )

    private fun sampleMapping(id: String, rawId: Long) = ContactMapEntity(
        protonContactId = id,
        protonUid = null,
        androidRawContactId = rawId,
        modifyTime = 1_700_000_000L,
        contentHash = "hash-v1",
        isVerified = true,
        deleted = false,
        syncStatus = ContactMapEntity.Status.CLEAN,
        lastError = null,
        lastSyncedAt = 1_700_000_001L
    )

    private fun http(code: Int, body: String = ""): HttpException =
        HttpException(Response.error<Unit>(code, body.toResponseBody(null)))
}

// --- fakes ---

/** A contact as Proton lists it when nothing changed it since it was created: both times equal. */
internal fun untouchedCopy(id: String, uid: String) =
    ContactMetadataDto(id = id, uid = uid, createTime = 1_700_000_000L, modifyTime = 1_700_000_000L)

internal class WriteFakeApi : ProtonContactsApi {
    var failWith: Exception? = null
    var lastUpdateId: String? = null
    var lastUpdateRequest: UpdateContactRequest? = null
    var lastCreateRequest: CreateContactsRequest? = null
    var lastDeleteRequest: BulkDeleteRequest? = null
    var createResponse = CreateContactsResponse(code = 1000)

    /** What `listContacts` returns — the UID lookup after a lost or refused create reads it. */
    var listedContacts: List<ContactMetadataDto> = emptyList()

    /** Thrown by `createContacts` after the request "reached" Proton (the response was lost). */
    var createFailsAfterCommit: Exception? = null

    /** The per-item Code `deleteContacts` answers with. */
    var deleteItemCode: Int = 1000

    /** When true, `deleteContacts` answers the 1001 envelope with no item at all. */
    var deleteAckMissing: Boolean = false

    /** Runs inside a successful PUT — the hook for "the contact changed during the push" and for gating. */
    var onUpdate: (suspend () -> Unit)? = null

    /** Runs inside a successful POST, before the response — the hook for gating concurrent creates. */
    var onCreate: (suspend () -> Unit)? = null

    override suspend fun listContactEmails(page: Int, pageSize: Int, emailFilter: String?, labelIdFilter: String?) =
        ContactEmailsPageResponse(code = 1000)

    /** The ContactEmails `getContact` reports — the group push reads their IDs and labels. */
    var serverEmails: List<ContactEmailDto> = emptyList()
    val labelled = mutableListOf<LabelContactEmailsRequest>()
    val unlabelled = mutableListOf<LabelContactEmailsRequest>()

    /** The per-email Code the label calls answer with. */
    var labelItemCode: Int = 1000

    override suspend fun getContact(id: String) =
        GetContactResponse(code = 1000, contact = ContactDto(id = id, contactEmails = serverEmails))

    /** Thrown by `listContacts`: the contact list cannot be read. */
    var listFailsWith: Exception? = null

    override suspend fun listContacts(page: Int, pageSize: Int, labelIdFilter: String?): ContactsPageResponse {
        listFailsWith?.let { throw it }
        return ContactsPageResponse(code = 1000, contacts = listedContacts, total = listedContacts.size)
    }

    override suspend fun createContacts(request: CreateContactsRequest): CreateContactsResponse {
        failWith?.let { throw it }
        lastCreateRequest = request
        onCreate?.invoke()
        createFailsAfterCommit?.let { throw it }
        return createResponse
    }

    override suspend fun updateContact(id: String, request: UpdateContactRequest): UpdateContactResponse {
        failWith?.let { throw it }
        lastUpdateId = id
        lastUpdateRequest = request
        onUpdate?.invoke()
        return UpdateContactResponse(code = 1000)
    }

    override suspend fun deleteContacts(request: BulkDeleteRequest): BulkDeleteResponse {
        failWith?.let { throw it }
        lastDeleteRequest = request
        return BulkDeleteResponse(
            code = 1001,
            responses = if (deleteAckMissing) {
                emptyList()
            } else {
                request.ids.map { DeleteResponseItem(it, DeleteResponseBody(code = deleteItemCode)) }
            }
        )
    }

    override suspend fun labelContactEmails(request: LabelContactEmailsRequest): LabelContactEmailsResponse {
        labelled += request
        return labelAnswer(request)
    }

    override suspend fun unlabelContactEmails(request: LabelContactEmailsRequest): LabelContactEmailsResponse {
        unlabelled += request
        return labelAnswer(request)
    }

    private fun labelAnswer(request: LabelContactEmailsRequest) = LabelContactEmailsResponse(
        code = 1001,
        responses = request.contactEmailIds.map { LabelResponseItem(it, DeleteResponseBody(code = labelItemCode)) }
    )
}

internal class WriteFakeOutboxDao : OutboxDao {
    val entries = LinkedHashMap<Long, OutboxEntity>()
    private var nextId = 1L

    override suspend fun insert(entry: OutboxEntity): Long {
        val id = nextId++
        entries[id] = entry.copy(id = id)
        return id
    }

    override suspend fun listReady(now: Long): List<OutboxEntity> =
        entries.values.filter { !it.quarantined && it.nextAttemptAt <= now }
            .sortedBy { it.createdAt }

    override suspend fun findByContact(contactId: String): List<OutboxEntity> =
        entries.values.filter { it.protonContactId == contactId }

    override suspend fun recordFailure(id: Long, attempts: Int, error: String?, nextAt: Long) {
        entries[id]?.let {
            entries[id] = it.copy(attempts = attempts, lastError = error, nextAttemptAt = nextAt)
        }
    }

    override suspend fun quarantine(id: Long, error: String?) {
        entries[id]?.let {
            entries[id] = it.copy(quarantined = true, lastError = error)
        }
    }

    override suspend fun listQuarantined(): List<OutboxEntity> =
        entries.values.filter { it.quarantined }.sortedBy { it.createdAt }

    override suspend fun requeue(id: Long) {
        entries[id]?.takeIf { it.quarantined }?.let {
            entries[id] = it.copy(
                quarantined = false,
                attempts = 0,
                lastError = null,
                nextAttemptAt = 0L
            )
        }
    }

    override suspend fun findLive(contactId: String): OutboxEntity? =
        entries.values.firstOrNull { it.protonContactId == contactId && !it.quarantined }
    override suspend fun replaceLive(id: Long, opType: Int, payloadHash: String, createdAt: Long) {
        entries[id]?.let {
            entries[id] = it.copy(
                opType = opType,
                payloadHash = payloadHash,
                attempts = 0,
                lastError = null,
                nextAttemptAt = 0L,
                createdAt = createdAt
            )
        }
    }
    override suspend fun deleteIfUnchanged(id: Long, opType: Int, payloadHash: String) {
        entries[id]?.takeIf { it.opType == opType && it.payloadHash == payloadHash }?.let { entries.remove(id) }
    }
    override suspend fun deleteById(id: Long) { entries.remove(id) }
    override suspend fun deleteByContact(contactId: String) {
        entries.entries.removeIf { it.value.protonContactId == contactId }
    }
    override suspend fun deleteAll() { entries.clear() }
    override suspend fun countPending(): Int = entries.values.count { !it.quarantined }
    override suspend fun countQuarantined(): Int = entries.values.count { it.quarantined }
    override suspend fun listPendingDeletes(): List<OutboxEntity> =
        entries.values.filter { it.opType == OutboxEntity.OpType.DELETE && !it.quarantined }

    override suspend fun holdUpToOneStatementOfDeletes(ids: List<Long>) =
        remark(ids, from = setOf("", OutboxEntity.CONFIRMED_DELETE), to = OutboxEntity.HELD_DELETE)

    override suspend fun approveUpToOneStatementOfHeldDeletes(ids: List<Long>) =
        remark(ids, from = setOf(OutboxEntity.HELD_DELETE), to = OutboxEntity.APPROVED_DELETE)

    private fun remark(ids: List<Long>, from: Set<String>, to: String) {
        ids.mapNotNull { entries[it] }
            .filter { it.opType == OutboxEntity.OpType.DELETE && !it.quarantined && it.payloadHash in from }
            .forEach { entries[it.id] = it.copy(payloadHash = to) }
    }
}

internal class WriteFakeContactMapDao : ContactMapDao {
    private val rows = HashMap<String, ContactMapEntity>()

    override suspend fun upsert(entry: ContactMapEntity) { rows[entry.protonContactId] = entry }
    override suspend fun upsertAll(entries: List<ContactMapEntity>) {
        entries.forEach { rows[it.protonContactId] = it }
    }
    override suspend fun findByProtonId(id: String) = rows[id]
    override suspend fun findByRawContactId(rawId: Long) =
        rows.values.firstOrNull { it.androidRawContactId == rawId }
    override suspend fun findByProtonUid(uid: String) =
        rows.values.firstOrNull { it.protonUid == uid }
    override suspend fun listLiveProtonIds(): List<String> =
        rows.values.filter { !it.deleted }.map { it.protonContactId }
    override suspend fun listLive(): List<ContactMapEntity> =
        rows.values.filter { !it.deleted }
    override suspend fun countLive(): Int = rows.values.count { !it.deleted }
    override suspend fun countUnverified(): Int =
        rows.values.count { !it.deleted && it.isSigned && !it.isVerified }
    override suspend fun listUnverified(): List<ContactMapEntity> =
        rows.values.filter { !it.deleted && it.isSigned && !it.isVerified }
    override suspend fun markSignatureFailed(id: String) {
        rows[id]?.let { rows[id] = it.copy(isSigned = true, isVerified = false) }
    }
    override suspend fun countUnsigned(): Int =
        rows.values.count { !it.deleted && !it.isSigned }
    override suspend fun listUnsigned(): List<ContactMapEntity> =
        rows.values.filter { !it.deleted && !it.isSigned }
    override suspend fun markDeleted(id: String) {
        rows[id]?.let { rows[id] = it.copy(deleted = true) }
    }
    override suspend fun listConflicts(): List<ContactMapEntity> =
        rows.values.filter { it.syncStatus == ContactMapEntity.Status.CONFLICT && !it.deleted }
    override suspend fun resolveConflict(id: String) {
        rows[id]?.let { rows[id] = it.copy(syncStatus = ContactMapEntity.Status.CLEAN, lastError = null) }
    }
    override suspend fun maxLastSyncedAt(): Long? =
        rows.values.filter { !it.deleted }.maxOfOrNull { it.lastSyncedAt }
    override suspend fun deleteByProtonId(id: String) { rows.remove(id) }
    override suspend fun deleteUpToOneStatementOfProtonIds(ids: List<String>) { ids.forEach { rows.remove(it) } }
    override suspend fun setMergeBase(id: String, sealed: ByteArray?) {
        rows[id]?.let { rows[id] = it.copy(lastKnownServerPayload = sealed) }
    }
    override suspend fun mergeBase(id: String): ByteArray? = rows[id]?.lastKnownServerPayload
    override suspend fun setServerLabelIds(id: String, labelIds: String?) {
        rows[id]?.let { rows[id] = it.copy(serverLabelIds = labelIds) }
    }
    override suspend fun markClean(id: String, now: Long) {
        rows[id]?.let {
            rows[id] = it.copy(syncStatus = ContactMapEntity.Status.CLEAN, lastError = null, lastSyncedAt = now)
        }
    }
    override suspend fun markConflict(id: String, error: String) {
        rows[id]?.let { rows[id] = it.copy(syncStatus = ContactMapEntity.Status.CONFLICT, lastError = error) }
    }
    override suspend fun forceRefetch(id: String) {
        rows[id]?.let { rows[id] = it.copy(modifyTime = 0L, contentHash = "") }
    }
    override suspend fun deleteAll() { rows.clear() }
}
