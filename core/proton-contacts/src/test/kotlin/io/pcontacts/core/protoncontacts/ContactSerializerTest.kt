// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.protoncontacts

import ezvcard.Ezvcard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactSerializerTest {

    private val passThrough: CardEncryptOp = { request ->
        when (request) {
            is CardEncryptRequest.SignOnly ->
                CardEncryptOutcome(data = request.plaintext, signature = "sig-signed")
            is CardEncryptRequest.EncryptAndSign ->
                CardEncryptOutcome(data = request.plaintext, signature = "sig-encrypted")
        }
    }

    private val serializer = ContactSerializer(encryptOp = passThrough)

    @Test fun serialize_produces_signed_card_with_FN_and_UID() {
        val contact = contact(fullName = "Alice Smith", protonUid = "uid-abc")
        val cards = serializer.serialize(contact)

        assertEquals(2, cards.size)
        val signed = cards[0]
        assertEquals(CardType.SIGNED.wireValue, signed.type)
        assertEquals("sig-signed", signed.signature)

        val vcard = Ezvcard.parse(signed.data).first()
        assertEquals("Alice Smith", vcard.formattedName.value)
        assertEquals("uid-abc", vcard.uid.value)
    }

    @Test fun serialize_produces_encrypted_and_signed_card_with_remaining_fields() {
        val contact = contact(
            fullName = "Alice",
            structuredName = DecryptedStructuredName(given = "Alice", family = "Smith"),
            emails = listOf(DecryptedEmail("alice@proton.me", listOf("home"), isPrimary = true)),
            phones = listOf(DecryptedPhone("555-1234", listOf("cell"), isPrimary = false))
        )
        val cards = serializer.serialize(contact)
        val encrypted = cards[1]
        assertEquals(CardType.ENCRYPTED_AND_SIGNED.wireValue, encrypted.type)
        assertEquals("sig-encrypted", encrypted.signature)

        val vcard = Ezvcard.parse(encrypted.data).first()
        assertNotNull(vcard.structuredName)
        assertEquals("Alice", vcard.structuredName.given)
        assertEquals("Smith", vcard.structuredName.family)
        assertTrue(vcard.emails.isEmpty())
        assertEquals(1, vcard.telephoneNumbers.size)
        assertEquals("555-1234", vcard.telephoneNumbers[0].text)
        assertNull(vcard.formattedName)
    }

    @Test fun dates_nicknames_and_websites_go_to_the_encrypted_card_in_proton_web_format() {
        val contact = contact(fullName = "Alice", emails = listOf(DecryptedEmail("alice@proton.me"))).copy(
            birthday = "1990-03-12",
            anniversary = "--06-12",
            nicknames = listOf("Ali"),
            websites = listOf("https://alice.example")
        )
        val cards = serializer.serialize(contact)
        val signed = cards[0].data
        val encrypted = cards[1].data

        // [V] Proton's web client writes a full date as yyyyMMdd; a year-less one goes as text.
        assertTrue(encrypted, encrypted.lines().contains("BDAY:19900312"))
        assertTrue(encrypted, encrypted.lines().contains("ANNIVERSARY;VALUE=text:--06-12"))
        assertTrue(encrypted, encrypted.lines().contains("NICKNAME:Ali"))
        assertTrue(encrypted, encrypted.lines().contains("URL:https://alice.example"))
        listOf("BDAY", "ANNIVERSARY", "NICKNAME", "URL").forEach { assertTrue(it !in signed) }

        val back = VCardMerger().merge(
            "c1",
            listOf(DecryptedCard(CardType.ENCRYPTED_AND_SIGNED, encrypted, verified = true))
        )
        assertEquals("1990-03-12", back.birthday)
        assertEquals("--06-12", back.anniversary)
    }

    @Test fun signed_card_carries_email_as_proton_does_but_not_tel() {
        val contact = contact(
            fullName = "Bob",
            emails = listOf(DecryptedEmail("bob@proton.me", emptyList(), false)),
            phones = listOf(DecryptedPhone("555-0000", emptyList(), false))
        )
        val cards = serializer.serialize(contact)
        val signed = Ezvcard.parse(cards[0].data).first()
        assertEquals(listOf("bob@proton.me"), signed.emails.map { it.value })
        assertEquals("each email in its own group, as Proton requires", listOf("item1"), signed.emails.map { it.group })
        assertTrue(signed.telephoneNumbers.isEmpty())
    }

    @Test fun serialize_assigns_uid_to_signed_card_only() {
        val contact = contact(fullName = "Carol", protonUid = "uid-xyz")
        val cards = serializer.serialize(contact)
        val signed = Ezvcard.parse(cards[0].data).first()
        val encrypted = Ezvcard.parse(cards[1].data).first()
        assertEquals("uid-xyz", signed.uid.value)
        assertNull(encrypted.uid)
    }

    @Test fun serialize_with_null_protonUid_still_emits_a_uid() {
        // Proton rejects an update whose signed card has no UID (400 Code
        // 2002). A contact imported without a UID must still get one.
        val contact = contact(fullName = "Dave", protonUid = null)
        val signed = Ezvcard.parse(serializer.serialize(contact)[0].data).first()
        assertNotNull("signed card must always carry a UID", signed.uid)
        assertTrue("fallback UID must be non-blank", signed.uid.value.isNotBlank())
    }

    @Test fun serialize_with_blank_protonUid_still_emits_a_uid() {
        val contact = contact(fullName = "Erin", protonUid = "  ")
        val signed = Ezvcard.parse(serializer.serialize(contact)[0].data).first()
        assertNotNull(signed.uid)
        assertTrue(signed.uid.value.isNotBlank())
    }

    @Test fun fallback_uid_is_stable_across_serializations() {
        // Same contact id → same fallback UID, so repeated syncs of a
        // UID-less contact don't churn its UID on the server.
        val contact = contact(fullName = "Frank", protonUid = null)
        val first = Ezvcard.parse(serializer.serialize(contact)[0].data).first().uid.value
        val second = Ezvcard.parse(serializer.serialize(contact)[0].data).first().uid.value
        assertEquals(first, second)
    }

    @Test fun serialize_with_empty_fullName_uses_email_fallback() {
        val contact = contact(
            fullName = "",
            emails = listOf(DecryptedEmail("fallback@proton.me", emptyList(), false))
        )
        val cards = serializer.serialize(contact)
        val signed = Ezvcard.parse(cards[0].data).first()
        assertEquals("fallback@proton.me", signed.formattedName.value)
    }

    @Test fun serialize_with_no_fullName_or_email_uses_unknown() {
        val contact = contact(fullName = null, phones = listOf(DecryptedPhone("555", emptyList(), false)))
        val cards = serializer.serialize(contact)
        val signed = Ezvcard.parse(cards[0].data).first()
        assertEquals("Unknown", signed.formattedName.value)
    }

    @Test fun serialize_round_trips_through_decrypt() {
        val original = contact(
            fullName = "Alice Smith",
            protonUid = "uid-rt",
            structuredName = DecryptedStructuredName(
                given = "Alice", family = "Smith",
                additionalNames = listOf("Marie"),
                prefixes = listOf("Dr."),
                suffixes = listOf("Jr.")
            ),
            emails = listOf(
                DecryptedEmail("alice@proton.me", listOf("home"), isPrimary = true),
                DecryptedEmail("alice@work.com", listOf("work"), isPrimary = false)
            ),
            phones = listOf(
                DecryptedPhone("555-1234", listOf("cell"), isPrimary = true),
                DecryptedPhone("555-0000", listOf("home"), isPrimary = false)
            ),
            notes = listOf("A note")
        )

        val cards = serializer.serialize(original)

        val decryptedCards = cards.map { card ->
            DecryptedCard(
                originalType = CardType.fromWire(card.type)!!,
                plaintext = card.data,
                verified = true
            )
        }
        val roundTripped = VCardMerger().merge("contact-1", decryptedCards)

        assertEquals(original.fullName, roundTripped.fullName)
        assertEquals(original.protonUid, roundTripped.protonUid)
        assertEquals(original.structuredName?.given, roundTripped.structuredName?.given)
        assertEquals(original.structuredName?.family, roundTripped.structuredName?.family)
        assertEquals(original.structuredName?.additionalNames, roundTripped.structuredName?.additionalNames)
        assertEquals(original.structuredName?.prefixes, roundTripped.structuredName?.prefixes)
        assertEquals(original.structuredName?.suffixes, roundTripped.structuredName?.suffixes)
        assertEquals(original.emails.size, roundTripped.emails.size)
        assertEquals(original.emails[0].address, roundTripped.emails[0].address)
        assertEquals(original.phones.size, roundTripped.phones.size)
        assertEquals(original.phones[0].number, roundTripped.phones[0].number)
        assertEquals(original.notes, roundTripped.notes)
    }

    @Test fun serialize_handles_address_fields() {
        val contact = contact(
            fullName = "Dave",
            addresses = listOf(
                DecryptedAddress(
                    street = "123 Main St", locality = "Springfield",
                    region = "IL", postalCode = "62701", country = "US",
                    types = listOf("home"), isPrimary = true
                )
            )
        )
        val cards = serializer.serialize(contact)
        val vcard = Ezvcard.parse(cards[1].data).first()
        assertEquals(1, vcard.addresses.size)
        assertEquals("123 Main St", vcard.addresses[0].streetAddress)
        assertEquals("Springfield", vcard.addresses[0].locality)
    }

    @Test fun serialize_handles_organization() {
        val contact = contact(
            fullName = "Eve",
            organization = DecryptedOrganization(company = "Acme", department = "R&D", title = "Engineer")
        )
        val cards = serializer.serialize(contact)
        val vcard = Ezvcard.parse(cards[1].data).first()
        assertNotNull(vcard.organization)
        assertEquals("Acme", vcard.organization.values[0])
        assertEquals("R&D", vcard.organization.values[1])
        assertEquals("Engineer", vcard.titles[0].value)
    }

    @Test fun serialize_handles_photo() {
        val photoBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        val contact = contact(
            fullName = "Frank",
            photo = DecryptedPhoto(data = photoBytes, mimeType = "image/png")
        )
        val cards = serializer.serialize(contact)
        val vcard = Ezvcard.parse(cards[1].data).first()
        assertEquals(1, vcard.photos.size)
        assertTrue(vcard.photos[0].data.contentEquals(photoBytes))
    }

    @Test fun a_photo_carries_its_media_type_as_protons_client_writes_it() {
        val contact = contact(fullName = "Frank", photo = DecryptedPhoto(byteArrayOf(1, 2, 3), mimeType = "image/jpeg"))

        val card = serializer.serialize(contact)[1].data

        assertTrue(card.contains("PHOTO:data:image/jpeg;base64,"))
    }

    @Test fun serialize_handles_im_accounts() {
        val contact = contact(
            fullName = "Grace",
            imAccounts = listOf(DecryptedIm(handle = "grace", protocol = "xmpp", types = emptyList()))
        )
        val cards = serializer.serialize(contact)
        val vcard = Ezvcard.parse(cards[1].data).first()
        assertEquals(1, vcard.impps.size)
        assertEquals("xmpp:grace", vcard.impps[0].uri.toString())
    }

    @Test fun serialize_escapes_an_im_handle_a_uri_does_not_take_and_skips_a_protocol_that_is_no_scheme() {
        val contact = contact(
            fullName = "Grace",
            imAccounts = listOf(
                DecryptedIm(handle = "grace hopper", protocol = "skype"),
                DecryptedIm(handle = "grace", protocol = "My IM")
            )
        )

        val vcard = Ezvcard.parse(serializer.serialize(contact)[1].data).first()

        assertEquals("grace hopper", vcard.impps.single().uri.schemeSpecificPart)
    }

    private fun contact(
        fullName: String? = null,
        protonUid: String? = null,
        structuredName: DecryptedStructuredName? = null,
        emails: List<DecryptedEmail> = emptyList(),
        phones: List<DecryptedPhone> = emptyList(),
        addresses: List<DecryptedAddress> = emptyList(),
        organization: DecryptedOrganization? = null,
        notes: List<String> = emptyList(),
        imAccounts: List<DecryptedIm> = emptyList(),
        photo: DecryptedPhoto? = null
    ) = DecryptedContact(
        protonContactId = "contact-1",
        protonUid = protonUid,
        fullName = fullName,
        structuredName = structuredName,
        emails = emails,
        phones = phones,
        addresses = addresses,
        organization = organization,
        notes = notes,
        imAccounts = imAccounts,
        photo = photo,
        verified = true,
        cardCount = 2,
        unverifiedCardCount = 0
    )
}
