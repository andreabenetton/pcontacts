// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.sync.contacts

import io.pcontacts.core.contactswriter.ContactPhoto
import io.pcontacts.core.contactswriter.ContactRow
import io.pcontacts.core.contactswriter.EmailType
import io.pcontacts.core.contactswriter.ImAccount
import io.pcontacts.core.contactswriter.ImProtocol
import io.pcontacts.core.contactswriter.Organization
import io.pcontacts.core.contactswriter.PhoneEntry
import io.pcontacts.core.contactswriter.PhoneType
import io.pcontacts.core.contactswriter.PostalAddress
import io.pcontacts.core.contactswriter.PostalAddressType
import io.pcontacts.core.contactswriter.StructuredName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EmailSyncHashTest {

    private val full = ContactRow(
        sourceId = "ct-1",
        displayName = "Ada Byron",
        structuredName = StructuredName(given = "Ada", family = "Byron", prefix = "Dr"),
        emails = listOf("ada@example.org", "ada.work@example.org"),
        phones = listOf(PhoneEntry("+39 0432 000111", PhoneType.MOBILE, isPrimary = true), PhoneEntry("0432 000222")),
        addresses = listOf(
            PostalAddress(street = "Via Roma 1", city = "Udine", postcode = "33100", type = PostalAddressType.HOME)
        ),
        organization = Organization(company = "Analytical Engines", title = "Engineer"),
        notes = listOf("first note", "second\nnote"),
        imAccounts = listOf(ImAccount("ada", ImProtocol.JABBER)),
        birthday = "1815-12-10",
        anniversary = "1835-07-08",
        nicknames = listOf("Countess", "AAL"),
        websites = listOf("https://example.org"),
        photo = ContactPhoto(byteArrayOf(1, 2, 3, 31, 44)),
        groupRowIds = listOf(7L, 9L),
        emailTypes = mapOf("ada.work@example.org" to EmailType.WORK)
    )

    private val solo = ContactRow(sourceId = "ct-2", displayName = "Solo", emails = emptyList())

    // The two hashes 2.7.0 computed for these rows, taken from its code before the roll to v5.
    private val fullAsV4 = "v4:5b17b38876a921c07acfceb13fa43d0089374e30eaf0bc2ecfbb7aa793d8709a"
    private val soloAsV4 = "v4:0dacb4252e8b000c4dd662c887f608fcc8502f62d5eaedd8f5d0f46f0524c335"

    @Test fun a_hash_stored_by_the_previous_format_still_matches_its_unchanged_row() {
        assertTrue(EmailSyncHash.matches(fullAsV4, full))
        assertTrue(EmailSyncHash.matches(soloAsV4, solo))
        assertFalse(EmailSyncHash.matches(fullAsV4, full.copy(birthday = "1815-12-11")))
        assertFalse(EmailSyncHash.matches(soloAsV4, full))
    }

    @Test fun a_current_hash_matches_its_row_and_no_other() {
        assertTrue(EmailSyncHash.compute(full).startsWith("v5:"))
        assertTrue(EmailSyncHash.matches(EmailSyncHash.compute(full), full))
        assertFalse(EmailSyncHash.matches(EmailSyncHash.compute(full), full.copy(notes = listOf("first note"))))
        assertFalse(EmailSyncHash.matches(null, full))
        assertFalse(EmailSyncHash.matches("", full))
    }

    @Test fun punctuation_inside_a_value_no_longer_hashes_like_another_arrangement_of_fields() {
        // Review 2026-12-24 (L2): each pair hashed the same in v4, so the edit between them went unseen.
        val pairs = listOf(
            solo.copy(nicknames = listOf("a,b")) to solo.copy(nicknames = listOf("a", "b")),
            solo.copy(notes = listOf("a\nb")) to solo.copy(notes = listOf("a", "b")),
            solo.copy(addresses = listOf(PostalAddress(street = "x;y", city = "c"))) to
                solo.copy(addresses = listOf(PostalAddress(street = "x", city = "y;c"))),
            solo.copy(phones = listOf(PhoneEntry("1;OTHER;0,2"))) to
                solo.copy(phones = listOf(PhoneEntry("1"), PhoneEntry("2"))),
            solo.copy(websites = listOf("https://a.example,https://b.example")) to
                solo.copy(websites = listOf("https://a.example", "https://b.example"))
        )
        for ((one, other) in pairs) {
            assertNotEquals(EmailSyncHash.compute(one), EmailSyncHash.compute(other))
            // The premise: in v4 the two were one hash.
            assertEquals(EmailSyncHash.v4(one), EmailSyncHash.v4(other))
        }
    }
}
