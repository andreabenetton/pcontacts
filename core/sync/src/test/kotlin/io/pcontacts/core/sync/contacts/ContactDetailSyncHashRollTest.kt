// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.sync.contacts

import android.accounts.Account
import io.pcontacts.core.contactswriter.ContactRow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The roll of the content hash to v5 (review 2026-12-24, L2) changes how a contact is hashed, not
 * the contact: the first pull after the upgrade fetches each contact once and rewrites none that
 * did not change. A rewrite deletes what the phone holds beyond the fields Proton carries.
 */
class ContactDetailSyncHashRollTest {
    private val account = Account("alice@proton.me", "io.pcontacts.account")
    private val alice = "BEGIN:VCARD\nVERSION:4.0\nFN:Alice\nEMAIL:alice@proton.me\nEND:VCARD"
    private val aliceRow = ContactRow(sourceId = "c1", displayName = "Alice", emails = listOf("alice@proton.me"))

    private suspend fun pullOverAHashOf270(secondRound: String): Triple<SyncReport, DetailFakeContactMapDao, DetailFakeApplier> {
        val api = DetailFakeApi(
            metadataPages = listOf(metaPage(meta("c1", 100L)), metaPage(meta("c1", 100L))),
            contacts = mapOf("c1" to contact("c1", 100L, alice)),
            secondRoundContacts = mapOf("c1" to contact("c1", 100L, secondRound))
        )
        val dao = DetailFakeContactMapDao()
        val applier = DetailFakeApplier(base = 1L)
        val engine = newEngine(api, dao, applier)
        engine.sync(account)
        val stored = dao.snapshot().getValue("c1")
        // The premise: the row the test hashes is the row the pull wrote.
        assertEquals(EmailSyncHash.compute(aliceRow), stored.contentHash)
        dao.upsert(stored.copy(contentHash = EmailSyncHash.v4(aliceRow)))

        return Triple(engine.sync(account), dao, applier)
    }

    @Test fun an_unchanged_contact_is_hashed_again_and_not_rewritten() = runTest {
        val (report, dao, applier) = pullOverAHashOf270(secondRound = alice)

        assertEquals(0, report.updated)
        assertEquals("no write to the Contacts provider", 1, applier.applyCallCount)
        assertEquals(EmailSyncHash.compute(aliceRow), dao.snapshot().getValue("c1").contentHash)
    }

    @Test fun a_contact_that_did_change_is_rewritten() = runTest {
        val (report, dao, applier) = pullOverAHashOf270(secondRound = alice.replace("FN:Alice", "FN:Alice B"))

        assertEquals(1, report.updated)
        assertEquals(2, applier.applyCallCount)
        val changed = aliceRow.copy(displayName = "Alice B")
        assertEquals(EmailSyncHash.compute(changed), dao.snapshot().getValue("c1").contentHash)
    }
}
