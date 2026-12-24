// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.contactswriter

import android.accounts.Account
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Event
import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import android.provider.ContactsContract.CommonDataKinds.Website
import android.provider.ContactsContract.RawContacts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Structural tests for ContactsContractOps under Robolectric. The
 * actual ContentValues (e.g. DISPLAY_NAME = "Alice") aren't easily
 * introspectable via the public ContentProviderOperation API; full
 * value-shape verification ships in an instrumented test once an
 * emulator pipeline is set up. These tests cover URI shapes,
 * per-intent op counts, and operation kinds — which is what we'd
 * silently break by refactoring.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class ContactsContractOpsTest {

    private val account = Account("alice@proton.me", "io.pcontacts.account")

    @Test fun create_emits_one_RawContacts_insert_plus_StructuredName_plus_Email_plus_chip() {
        val ops = ContactsContractOps.build(
            account = account,
            intent = RawContactOpIntent.CreateContact(
                ContactRow(sourceId = "c1", displayName = "Alice", emails = listOf("alice@proton.me"))
            ),
            baseIdx = 0
        )
        // 1 RawContacts + 1 StructuredName + 1 Email + 1 Send-via-Proton-Mail chip = 4.
        assertEquals(4, ops.size)
        assertTrue("all ops in a Create batch must be inserts", ops.all { it.isInsert })

        // RawContacts URI carries caller_is_syncadapter and account params.
        val raw0Uri = ops[0].uri
        assertEquals("true", raw0Uri.getQueryParameter(ContactsContract.CALLER_IS_SYNCADAPTER))
        assertEquals("alice@proton.me", raw0Uri.getQueryParameter(RawContacts.ACCOUNT_NAME))

        // Every child Data insert (including the chip) carries
        // caller_is_syncadapter to prevent Android from marking the
        // parent RawContact as DIRTY (ADR-0010).
        ops.drop(1).forEach { op ->
            assertEquals("true", op.uri.getQueryParameter(ContactsContract.CALLER_IS_SYNCADAPTER))
        }
    }

    @Test fun create_with_no_name_omits_StructuredName_row() {
        // Phone-only Proton contact with no FN and no N. Writing a
        // synthetic DISPLAY_NAME = "+39 …" would let Android's aggregator
        // overwrite a local RawContact's real name (e.g. a WhatsApp /
        // SIM entry sharing the same phone) — see ContactRow KDoc.
        val ops = ContactsContractOps.build(
            account = account,
            intent = RawContactOpIntent.CreateContact(
                ContactRow(
                    sourceId = "c-nameless",
                    displayName = null,
                    structuredName = null,
                    emails = emptyList(),
                    phones = listOf(PhoneEntry(number = "+39 333 0000000"))
                )
            ),
            baseIdx = 0
        )
        // 1 RawContacts + 1 Phone — no StructuredName.
        assertEquals(2, ops.size)
        assertTrue("op 0 must be RawContacts insert", ops[0].isInsert)
        assertTrue("op 1 must be Phone insert", ops[1].isInsert)
    }

    @Test fun append_writes_an_imported_birthday_as_an_event_row() {
        val ops = ContactsContractOps.buildAppend(
            account = account,
            rawContactId = 42L,
            fields = listOf(LinkedField.Birthday("1990-03-12"), LinkedField.WebsiteUrl("www.bolt.eu"))
        )
        // Event + Website + the RawContacts DIRTY update.
        assertEquals(3, ops.size)
        val event = ops[0].resolveValueBackReferences(emptyArray(), 0)!!
        assertEquals(Event.CONTENT_ITEM_TYPE, event.getAsString(ContactsContract.Data.MIMETYPE))
        assertEquals(Event.TYPE_BIRTHDAY, event.getAsInteger(Event.TYPE))
        assertEquals("1990-03-12", event.getAsString(Event.START_DATE))
        assertEquals(42L, event.getAsLong(ContactsContract.Data.RAW_CONTACT_ID))
    }

    @Test fun append_emits_only_inserts_plus_chip_and_ends_with_a_dirty_update() {
        val ops = ContactsContractOps.buildAppend(
            account = account,
            rawContactId = 42L,
            fields = listOf(
                LinkedField.PhoneNumber(PhoneEntry("+39 333 0000000")),
                LinkedField.EmailAddress("alice@example.org")
            )
        )
        // 1 Phone + 1 Email + 1 chip + 1 RawContacts DIRTY update = 4; no delete.
        assertEquals(4, ops.size)
        assertTrue("field ops must be inserts", ops.dropLast(1).all { it.isInsert })
        assertTrue("last op must be the RawContacts update", ops.last().isUpdate)
        ops.forEach { op ->
            assertEquals("true", op.uri.getQueryParameter(ContactsContract.CALLER_IS_SYNCADAPTER))
        }
    }

    @Test fun create_local_emits_raw_insert_children_and_a_keep_together_exception() {
        val ops = ContactsContractOps.buildCreateLocal(
            account = account,
            row = ContactRow(sourceId = "", displayName = "Evelino", emails = listOf("e@x")),
            keepWithRawContactId = 77L
        )
        // 1 RawContacts + 1 StructuredName + 1 Email + 1 chip + 1 AggregationExceptions update = 5.
        assertEquals(5, ops.size)
        assertTrue("op 0 must be the RawContacts insert", ops[0].isInsert)
        assertEquals("true", ops[0].uri.getQueryParameter(ContactsContract.CALLER_IS_SYNCADAPTER))
        assertTrue("children must be inserts", ops.subList(1, 4).all { it.isInsert })
        assertTrue("last op must be the aggregation exception", ops.last().isUpdate)
        assertEquals(ContactsContract.AggregationExceptions.CONTENT_URI, ops.last().uri)

        val unpinned = ContactsContractOps.buildCreateLocal(
            account = account,
            row = ContactRow(sourceId = "", displayName = null, emails = listOf("e@x")),
            keepWithRawContactId = null
        )
        // No name, no anchor: 1 RawContacts + 1 Email + 1 chip.
        assertEquals(3, unpinned.size)
        assertTrue(unpinned.all { it.isInsert })
    }

    @Test fun update_with_no_name_omits_StructuredName_row() {
        val ops = ContactsContractOps.build(
            account = account,
            intent = RawContactOpIntent.UpdateContact(
                rawContactId = 42L,
                row = ContactRow(
                    sourceId = "c-nameless",
                    displayName = null,
                    structuredName = null,
                    emails = emptyList(),
                    phones = listOf(PhoneEntry(number = "+39 333 0000000"))
                )
            )
        )
        // 1 Assert (still clean) + 1 Delete (wipe child rows) + 1 Phone — no StructuredName re-insert.
        assertEquals(3, ops.size)
        assertTrue("op 0 must be the assert", ops[0].isAssertQuery)
        assertTrue("op 1 must be delete", ops[1].isDelete)
        assertTrue("op 2 must be Phone insert", ops[2].isInsert)
    }

    @Test fun update_emits_delete_data_then_StructuredName_plus_Email_plus_chip_reinserts() {
        val ops = ContactsContractOps.build(
            account = account,
            intent = RawContactOpIntent.UpdateContact(
                rawContactId = 100L,
                row = ContactRow(sourceId = "c1", displayName = "Alice", emails = listOf("alice@proton.me"))
            )
        )
        // 1 Assert + 1 Delete + 1 StructuredName + 1 Email + 1 Send-via-Proton-Mail chip = 5.
        assertEquals(5, ops.size)
        assertTrue("op 0 must be the assert", ops[0].isAssertQuery)
        assertTrue("op 1 must be delete", ops[1].isDelete)
        assertTrue("ops 2..n must be inserts", ops.drop(2).all { it.isInsert })

        // Every URI carries CALLER_IS_SYNCADAPTER (ADR-0010); the delete's avoids tombstone resurrection.
        assertTrue(ops.all { it.uri.getQueryParameter(ContactsContract.CALLER_IS_SYNCADAPTER) == "true" })
    }

    @Test fun an_update_overwrites_only_a_row_still_clean_in_the_same_batch() {
        // Review 2026-11-17, F5: a user edit between the pull's check and its batch set DIRTY;
        // the assert fails the batch instead of the edit being overwritten.
        val ops = ContactsContractOps.build(
            account = account,
            intent = RawContactOpIntent.UpdateContact(
                rawContactId = 100L,
                row = ContactRow(sourceId = "c1", displayName = "Alice", emails = emptyList())
            )
        )

        val assert = ops.first()
        assertTrue(assert.isAssertQuery)
        assertEquals(RawContacts.CONTENT_URI.path, assert.uri.path)
    }

    @Test fun delete_emits_single_RawContacts_delete_with_selection_on_source_id() {
        val ops = ContactsContractOps.build(
            account = account,
            intent = RawContactOpIntent.DeleteContact(sourceId = "c1")
        )
        assertEquals(1, ops.size)
        assertTrue("op 0 must be delete", ops[0].isDelete)
        assertNotNull(ops[0].uri)
        assertEquals("true", ops[0].uri.getQueryParameter(ContactsContract.CALLER_IS_SYNCADAPTER))
    }

    @Test fun delete_raw_contact_emits_single_delete_scoped_by_id_via_syncadapter_uri() {
        val ops = ContactsContractOps.build(
            account = account,
            intent = RawContactOpIntent.DeleteRawContact(rawContactId = 42L)
        )
        assertEquals(1, ops.size)
        assertTrue("op 0 must be delete", ops[0].isDelete)
        // Sync-adapter URI: the duplicate row is purged outright — no
        // DIRTY/DELETED state for ContactWriteEngine to misread as a
        // user deletion.
        assertEquals("true", ops[0].uri.getQueryParameter(ContactsContract.CALLER_IS_SYNCADAPTER))
    }

    @Test fun create_with_three_emails_emits_one_RawContacts_plus_StructuredName_plus_three_Email_rows() {
        val ops = ContactsContractOps.build(
            account = account,
            intent = RawContactOpIntent.CreateContact(
                ContactRow(
                    sourceId = "c1",
                    displayName = "Alice",
                    emails = listOf(
                        "alice@proton.me",     // position 0 → primary
                        "alice.work@x.com",
                        "alice.alt@x.com"
                    )
                )
            ),
            baseIdx = 0
        )
        // 1 RawContacts + 1 StructuredName + 3 Email + 3 chip = 8 ops.
        assertEquals(8, ops.size)
        assertTrue("op 0 must be RawContacts insert", ops[0].isInsert)
        assertTrue(ops.all { it.isInsert })
    }

    @Test fun update_with_two_emails_emits_one_delete_plus_StructuredName_plus_two_Email_rows() {
        val ops = ContactsContractOps.build(
            account = account,
            intent = RawContactOpIntent.UpdateContact(
                rawContactId = 100L,
                row = ContactRow(
                    sourceId = "c1",
                    displayName = "Alice",
                    emails = listOf("primary@x.com", "alt@x.com")
                )
            )
        )
        // 1 Delete + 1 StructuredName + 2 Email + 2 chip = 6 ops.
        assertEquals(7, ops.size)
        assertTrue(ops[0].isAssertQuery)   // still clean
        assertTrue(ops[1].isDelete)        // wipe child Data rows
        assertTrue("ops 2..n must be inserts", ops.drop(2).all { it.isInsert })
    }

    @Test fun contact_row_with_only_a_name_is_valid() {
        // A Proton contact needs no phone or email; a name alone is a contact.
        val row = ContactRow(sourceId = "c1", displayName = "Alice", emails = emptyList(), phones = emptyList())
        assertEquals("Alice", row.displayName)
    }

    @Test fun phone_only_contact_is_allowed_and_emits_RawContacts_StructuredName_plus_Phone_rows() {
        val ops = ContactsContractOps.build(
            account = account,
            intent = RawContactOpIntent.CreateContact(
                ContactRow(
                    sourceId = "c1",
                    displayName = "Alice",
                    emails = emptyList(),
                    phones = listOf(PhoneEntry(number = "+1 555 0100", type = PhoneType.MOBILE))
                )
            ),
            baseIdx = 0
        )
        // 1 RawContacts + 1 StructuredName + 1 Phone = 3 ops (no emails).
        assertEquals(3, ops.size)
        assertTrue(ops.all { it.isInsert })
    }

    @Test fun create_with_structured_name_pieces_and_two_phones_emits_full_data_row_set() {
        val ops = ContactsContractOps.build(
            account = account,
            intent = RawContactOpIntent.CreateContact(
                ContactRow(
                    sourceId = "c1",
                    displayName = "Dr. Alice Marie Doe PhD",
                    structuredName = StructuredName(
                        given = "Alice",
                        family = "Doe",
                        middle = "Marie",
                        prefix = "Dr",
                        suffix = "PhD"
                    ),
                    emails = listOf("alice@proton.me"),
                    phones = listOf(
                        PhoneEntry(number = "+1 555 0100", type = PhoneType.HOME),
                        PhoneEntry(number = "+1 555 0101", type = PhoneType.MOBILE, isPrimary = true)
                    )
                )
            ),
            baseIdx = 0
        )
        // 1 RawContacts + 1 StructuredName + 1 Email + 1 chip + 2 Phone = 6 ops.
        assertEquals(6, ops.size)
        assertTrue(ops.all { it.isInsert })
    }

    @Test fun update_with_phones_emits_one_delete_plus_StructuredName_plus_Email_plus_two_Phone_rows() {
        val ops = ContactsContractOps.build(
            account = account,
            intent = RawContactOpIntent.UpdateContact(
                rawContactId = 100L,
                row = ContactRow(
                    sourceId = "c1",
                    displayName = "Alice",
                    emails = listOf("alice@proton.me"),
                    phones = listOf(
                        PhoneEntry(number = "+1 555 0100", type = PhoneType.HOME),
                        PhoneEntry(number = "+1 555 0101", type = PhoneType.MOBILE)
                    )
                )
            )
        )
        // 1 Delete + 1 StructuredName + 1 Email + 1 chip + 2 Phone = 6 ops.
        assertEquals(7, ops.size)
        assertTrue(ops[0].isAssertQuery)
        assertTrue(ops[1].isDelete)
        assertTrue(ops.drop(2).all { it.isInsert })
    }

    @Test fun create_with_full_field_set_emits_one_row_per_each() {
        val ops = ContactsContractOps.build(
            account = account,
            intent = RawContactOpIntent.CreateContact(
                ContactRow(
                    sourceId = "c1",
                    displayName = "Alice Doe",
                    structuredName = StructuredName(given = "Alice", family = "Doe"),
                    emails = listOf("alice@proton.me"),
                    phones = listOf(PhoneEntry(number = "+1 555 0100", type = PhoneType.MOBILE)),
                    addresses = listOf(
                        PostalAddress(
                            street = "100 Main St",
                            city = "Springfield",
                            region = "IL",
                            postcode = "62704",
                            country = "USA",
                            type = PostalAddressType.HOME,
                            isPrimary = true
                        )
                    ),
                    organization = Organization(
                        company = "Acme Inc.",
                        department = "R&D",
                        title = "Principal Engineer"
                    ),
                    notes = listOf("First note", "Second note"),
                    imAccounts = listOf(
                        ImAccount(handle = "alice@chat", protocol = ImProtocol.JABBER),
                        ImAccount(handle = "alice.live", protocol = ImProtocol.SKYPE)
                    ),
                    photo = ContactPhoto(data = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47))
                )
            ),
            baseIdx = 0
        )
        // 1 RawContacts + 1 StructuredName + 1 Email + 1 chip + 1 Phone + 1 Postal
        //   + 1 Organization + 2 Note + 2 Im + 1 Photo = 12.
        assertEquals(12, ops.size)
        assertTrue("all ops in a Create batch must be inserts", ops.all { it.isInsert })
    }

    @Test fun update_writes_birthday_anniversary_nickname_and_website_rows() {
        val ops = ContactsContractOps.build(
            account = account,
            intent = RawContactOpIntent.UpdateContact(
                rawContactId = 100L,
                row = ContactRow(
                    sourceId = "c1",
                    displayName = "Alice",
                    emails = emptyList(),
                    birthday = "1990-03-12",
                    anniversary = "--06-12",
                    nicknames = listOf("Ali"),
                    websites = listOf("https://alice.example")
                )
            ),
            baseIdx = 0
        )
        // 1 delete + StructuredName + 2 Event + Nickname + Website.
        assertEquals(7, ops.size)
        val values = ops.drop(3).map { it.resolveValueBackReferences(emptyArray(), 0)!! }
        val byMime = values.groupBy { it.getAsString(ContactsContract.Data.MIMETYPE) }
        val events = byMime.getValue(Event.CONTENT_ITEM_TYPE)
            .associate { it.getAsInteger(Event.TYPE) to it.getAsString(Event.START_DATE) }
        assertEquals(mapOf(Event.TYPE_BIRTHDAY to "1990-03-12", Event.TYPE_ANNIVERSARY to "--06-12"), events)
        assertEquals("Ali", byMime.getValue(Nickname.CONTENT_ITEM_TYPE).single().getAsString(Nickname.NAME))
        assertEquals(
            "https://alice.example",
            byMime.getValue(Website.CONTENT_ITEM_TYPE).single().getAsString(Website.URL)
        )
    }

    @Test fun update_writes_each_emails_type() {
        val ops = ContactsContractOps.build(
            account = account,
            intent = RawContactOpIntent.UpdateContact(
                rawContactId = 100L,
                row = ContactRow(
                    sourceId = "c1",
                    displayName = "Alice",
                    emails = listOf("home@example.com", "work@example.com", "other@example.com"),
                    emailTypes = mapOf("home@example.com" to EmailType.HOME, "work@example.com" to EmailType.WORK)
                )
            ),
            baseIdx = 0
        )
        val emails = ops.map { it.resolveValueBackReferences(emptyArray(), 0) }
            .filter { it?.getAsString(ContactsContract.Data.MIMETYPE) == Email.CONTENT_ITEM_TYPE }
            .associate { it!!.getAsString(Email.ADDRESS) to it.getAsInteger(Email.TYPE) }
        assertEquals(
            mapOf(
                "home@example.com" to Email.TYPE_HOME,
                "work@example.com" to Email.TYPE_WORK,
                "other@example.com" to Email.TYPE_OTHER
            ),
            emails
        )
    }

    @Test fun update_with_full_field_set_emits_one_delete_plus_each_inserted_row() {
        val ops = ContactsContractOps.build(
            account = account,
            intent = RawContactOpIntent.UpdateContact(
                rawContactId = 100L,
                row = ContactRow(
                    sourceId = "c1",
                    displayName = "Alice",
                    emails = listOf("alice@proton.me"),
                    addresses = listOf(PostalAddress(city = "Springfield")),
                    notes = listOf("note-one"),
                    imAccounts = listOf(ImAccount(handle = "alice@chat", protocol = ImProtocol.JABBER)),
                    organization = Organization(company = "Acme")
                )
            )
        )
        // 1 Delete + 1 StructuredName + 1 Email + 1 chip + 1 Postal
        //   + 1 Organization + 1 Note + 1 Im = 8.
        assertEquals(9, ops.size)
        assertTrue(ops[0].isAssertQuery)
        assertTrue(ops[1].isDelete)
        assertTrue(ops.drop(2).all { it.isInsert })
    }

    @Test fun contact_row_now_accepts_address_or_im_only_contacts() {
        // Phone-only already covered; assert address-only and IM-only construct cleanly.
        ContactRow(
            sourceId = "c1",
            displayName = "Alice",
            emails = emptyList(),
            addresses = listOf(PostalAddress(city = "Springfield"))
        )
        ContactRow(
            sourceId = "c2",
            displayName = "Bob",
            emails = emptyList(),
            imAccounts = listOf(ImAccount(handle = "bob@chat", protocol = ImProtocol.JABBER))
        )
    }

    @Test fun contact_row_that_says_nothing_at_all_is_rejected() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            ContactRow(sourceId = "c1", displayName = null, emails = emptyList())
        }
    }

    @Test fun baseIdx_does_not_change_op_count_for_create() {
        // Smoke check — confirming the API accepts non-zero baseIdx without
        // throwing or adding/removing ops. Back-reference correctness lives
        // in BatchPlannerTest where the assembled batch matters.
        val ops = ContactsContractOps.build(
            account = account,
            intent = RawContactOpIntent.CreateContact(
                ContactRow(sourceId = "c1", displayName = "Alice", emails = listOf("alice@proton.me"))
            ),
            baseIdx = 449
        )
        // 1 RawContacts + 1 StructuredName + 1 Email + 1 chip.
        assertEquals(4, ops.size)
    }

    @Test fun create_emits_one_send_via_proton_mail_chip_per_email() {
        // ADR-0021: a custom MIMETYPE row per email lets Fossify-style
        // Contacts apps render a chip that routes the user to Proton
        // Mail (Android app if installed, web fallback otherwise).
        val ops = ContactsContractOps.build(
            account = account,
            intent = RawContactOpIntent.CreateContact(
                ContactRow(
                    sourceId = "c1",
                    displayName = "Alice",
                    emails = listOf("alice@proton.me", "alice.work@x.com")
                )
            ),
            baseIdx = 0
        )
        // 1 RawContacts + 1 StructuredName + 2 Email + 2 chip = 6.
        assertEquals(6, ops.size)
        assertTrue(ops.all { it.isInsert })
    }

    @Test fun chip_emission_is_skipped_when_contact_has_no_emails() {
        // Phone-only contact: no emails → no Send-via-Proton-Mail chip
        // rows. Otherwise an email-less contact would carry an
        // address-less chip Android can't route to anything useful.
        val ops = ContactsContractOps.build(
            account = account,
            intent = RawContactOpIntent.CreateContact(
                ContactRow(
                    sourceId = "c1",
                    displayName = null,
                    emails = emptyList(),
                    phones = listOf(PhoneEntry(number = "+1 555 0100"))
                )
            ),
            baseIdx = 0
        )
        // 1 RawContacts + 1 Phone = 2. No StructuredName (no name),
        // no chip (no email).
        assertEquals(2, ops.size)
    }

    /** The Data rows an update writes, by MIME type. An update names its raw contact: no back reference to resolve. */
    private fun writtenByMime(row: ContactRow) =
        ContactsContractOps.build(account, RawContactOpIntent.UpdateContact(rawContactId = 100L, row = row), 0)
            .filter { it.isInsert }
            .map { it.resolveValueBackReferences(emptyArray(), 0)!! }
            .groupBy { it.getAsString(ContactsContract.Data.MIMETYPE) }

    @Test fun phones_and_addresses_nobody_marked_primary_are_not_written_as_primary() {
        // Review 2026-12-24: the first of each was written as primary, read back as the user's
        // choice, and sent to Proton as PREF=1 with the next edit.
        val written = writtenByMime(
            ContactRow(
                sourceId = "c1",
                displayName = "Alice",
                emails = emptyList(),
                phones = listOf(
                    PhoneEntry("+1 555 0100", PhoneType.HOME),
                    PhoneEntry("+1 555 0101", PhoneType.MOBILE)
                ),
                addresses = listOf(PostalAddress(city = "Milano"), PostalAddress(city = "Roma"))
            )
        )

        assertTrue(written.getValue(Phone.CONTENT_ITEM_TYPE).none { it.containsKey(Phone.IS_PRIMARY) })
        val addresses = written.getValue(StructuredPostal.CONTENT_ITEM_TYPE)
        assertTrue(addresses.none { it.containsKey(StructuredPostal.IS_PRIMARY) })
    }

    @Test fun the_one_marked_primary_is_written_as_primary_and_none_as_the_default() {
        // The default of the aggregated contact is the user's: a rewrite took it from the row of
        // another account each time (review 2026-12-24).
        val written = writtenByMime(
            ContactRow(
                sourceId = "c1",
                displayName = "Alice",
                emails = listOf("alice@proton.me", "alice@work.example"),
                phones = listOf(
                    PhoneEntry("+1 555 0100", PhoneType.HOME),
                    PhoneEntry("+1 555 0101", PhoneType.MOBILE, isPrimary = true)
                ),
                addresses = listOf(PostalAddress(city = "Milano", isPrimary = true))
            )
        )

        val phones = written.getValue(Phone.CONTENT_ITEM_TYPE)
        assertEquals(listOf(null, 1), phones.map { it.getAsInteger(Phone.IS_PRIMARY) })
        val emails = written.getValue(Email.CONTENT_ITEM_TYPE)
        assertEquals(listOf(1, null), emails.map { it.getAsInteger(Email.IS_PRIMARY) })
        val address = written.getValue(StructuredPostal.CONTENT_ITEM_TYPE).single()
        assertEquals(1, address.getAsInteger(StructuredPostal.IS_PRIMARY))
        assertTrue(written.values.flatten().none { it.containsKey(ContactsContract.Data.IS_SUPER_PRIMARY) })
    }
}
