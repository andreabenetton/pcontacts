// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.protoncontacts

import ezvcard.Ezvcard
import ezvcard.VCard
import ezvcard.VCardVersion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * An update patches the server's cards (ADR-0017 §2, Choice 2C): what
 * the app does not own must come back exactly as it went in.
 */
class CardPatcherTest {

    private val signedCard = """
        BEGIN:VCARD
        VERSION:4.0
        PRODID:-//ProtonMail//ProtonMail vCard 1.0.0//EN
        FN:Alice Example
        UID:proton-web-uid
        item1.EMAIL;PREF=1:alice@example.com
        item1.KEY:data:application/pgp-keys;base64,AAAA
        item1.X-PM-ENCRYPT:true
        item1.X-PM-SIGN:true
        item2.EMAIL:alice@work.example
        END:VCARD
    """.trimIndent()

    private val encryptedCard = """
        BEGIN:VCARD
        VERSION:4.0
        N:Example;Alice;Marie,Jane;Dr.;PhD
        TEL;TYPE=cell,voice;PREF=1:+15550001
        TEL;TYPE=home:+15550002
        ADR;TYPE=home:;;1 Main St;Springfield;IL;62701;USA
        ORG:Acme;R&D;Platform
        TITLE:Engineer
        TITLE:Lead
        NOTE:Keep me
        BDAY:19800101
        URL:https://alice.example
        NICKNAME:Ali
        X-ABLabel:Custom
        PHOTO;MEDIATYPE=image/jpeg:data:image/jpeg;base64,/9j/4AAQ
        END:VCARD
    """.trimIndent()

    private val clearCard = """
        BEGIN:VCARD
        VERSION:4.0
        CATEGORIES:Family,Work
        END:VCARD
    """.trimIndent()

    private fun carrier() = listOf(
        DecryptedCard(CardType.SIGNED, signedCard, verified = true),
        DecryptedCard(CardType.ENCRYPTED_AND_SIGNED, encryptedCard, verified = true),
        DecryptedCard(CardType.CLEAR_TEXT, clearCard, verified = true)
    )

    private fun carrierWithEncrypted(text: String) = carrier().map {
        if (it.originalType == CardType.ENCRYPTED_AND_SIGNED) it.copy(plaintext = text) else it
    }

    private fun rendered(patch: ContactPatch, cards: List<DecryptedCard> = carrier()): Map<CardType, VCard> {
        val patcher = CardPatcher(cards, fallbackUid = "urn:uuid:fallback")
        patcher.apply(patch)
        return patcher.render().associate { (type, text) -> type to Ezvcard.parse(text).first() }
    }

    @Test fun an_unrelated_edit_leaves_everything_else_untouched() {
        val out = rendered(ContactPatch(notes = ContactPatch.Change(listOf("Keep me", "New note"))))

        assertEquals(setOf(CardType.SIGNED, CardType.ENCRYPTED_AND_SIGNED, CardType.CLEAR_TEXT), out.keys)
        val signed = out.getValue(CardType.SIGNED)
        assertEquals("proton-web-uid", signed.uid.value)
        assertEquals("item1", signed.emails[0].group)
        assertEquals(1, signed.emails[0].pref)
        assertEquals(1, signed.keys.size)
        assertEquals("item1", signed.keys[0].group)
        assertEquals("true", signed.getExtendedProperty("X-PM-ENCRYPT").value)
        assertNotNull(signed.getProperty(ezvcard.property.ProductId::class.java))

        val enc = out.getValue(CardType.ENCRYPTED_AND_SIGNED)
        assertEquals(listOf("Marie", "Jane"), enc.structuredName.additionalNames)
        assertEquals(setOf("cell", "voice"), enc.telephoneNumbers[0].types.map { it.value }.toSet())
        assertEquals(listOf("Acme", "R&D", "Platform"), enc.organization.values)
        assertEquals(listOf("Engineer", "Lead"), enc.titles.map { it.value })
        assertEquals(listOf("Keep me", "New note"), enc.notes.map { it.value })
        assertNotNull(enc.birthday)
        assertEquals("https://alice.example", enc.urls[0].value)
        assertEquals("Ali", enc.nickname.values[0])
        assertEquals("Custom", enc.getExtendedProperty("X-ABLabel").value)
        assertEquals("image/jpeg", enc.photos[0].contentType.mediaType)

        assertEquals(listOf("Family", "Work"), out.getValue(CardType.CLEAR_TEXT).categories.values)
    }

    @Test fun a_card_with_a_caret_encoded_parameter_is_written_back_caret_encoded() {
        // Review 2026-12-24: the decoded quote could not be written, so the contact could never be updated.
        val quoted = encryptedCard.replace("TEL;TYPE=home:+15550002", "TEL;TYPE=home;X-NOTE=^'Mum^':+15550002")
        val cards = carrierWithEncrypted(quoted)
        val patcher = CardPatcher(cards, fallbackUid = "urn:uuid:fallback")
        patcher.apply(ContactPatch(notes = ContactPatch.Change(listOf("Keep me", "New note"))))

        val text = patcher.render().single { it.first == CardType.ENCRYPTED_AND_SIGNED }.second

        assertTrue(text, text.contains("X-NOTE=^'Mum^'"))
        val tel = Ezvcard.parse(text).first().telephoneNumbers[1]
        assertEquals("\"Mum\"", tel.getParameter("X-NOTE"))
    }

    @Test fun an_edited_entry_keeps_protons_order_mark_unless_it_is_or_was_the_primary() {
        // Review 2026-12-24: any edit of an entry dropped its PREF=2..n.
        val ordered = encryptedCard
            .replace("TEL;TYPE=home:+15550002", "TEL;TYPE=home;PREF=2:+15550002")
        val cards = carrierWithEncrypted(ordered)
        val patch = ContactPatch(
            phones = ContactPatch.ListPatch(
                modified = listOf(
                    DecryptedPhone("+15550002", types = listOf("work")),
                    DecryptedPhone("+15550001", types = listOf("cell"))
                )
            )
        )

        val phones = rendered(patch, cards).getValue(CardType.ENCRYPTED_AND_SIGNED).telephoneNumbers

        assertEquals("the order mark stays", 2, phones.single { it.text == "+15550002" }.pref)
        assertNull("no longer the primary", phones.single { it.text == "+15550001" }.pref)
    }

    @Test fun birthday_is_replaced_in_its_card_and_anniversary_added_to_the_encrypted_one() {
        val out = rendered(
            ContactPatch(
                birthday = ContactPatch.Change("1990-03-12"),
                anniversary = ContactPatch.Change("2015-06-20")
            )
        )
        val enc = out.getValue(CardType.ENCRYPTED_AND_SIGNED)
        assertEquals(1, enc.birthdays.size)
        assertEquals(java.time.LocalDate.of(1990, 3, 12), enc.birthday.date)
        assertEquals(java.time.LocalDate.of(2015, 6, 20), enc.anniversary.date)
        assertTrue(out.getValue(CardType.SIGNED).birthdays.isEmpty())

        val removed = rendered(ContactPatch(birthday = ContactPatch.Change(null)))
        assertTrue(removed.getValue(CardType.ENCRYPTED_AND_SIGNED).birthdays.isEmpty())
    }

    @Test fun nicknames_and_websites_are_patched_value_by_value() {
        val out = rendered(
            ContactPatch(
                nicknames = ContactPatch.Change(listOf("Lissy")),
                websites = ContactPatch.Change(listOf("https://alice.example", "https://blog.alice.example"))
            )
        )
        val enc = out.getValue(CardType.ENCRYPTED_AND_SIGNED)
        assertEquals(listOf("Lissy"), enc.nicknames.flatMap { it.values })
        assertEquals(listOf("https://alice.example", "https://blog.alice.example"), enc.urls.map { it.value })
    }

    @Test fun an_added_email_lands_in_the_signed_card_with_a_fresh_group() {
        val out = rendered(
            ContactPatch(emails = ContactPatch.ListPatch(added = listOf(DecryptedEmail("third@example.com"))))
        )

        val signed = out.getValue(CardType.SIGNED)
        val added = signed.emails.single { it.value == "third@example.com" }
        assertEquals("item3", added.group)
        assertNull(added.pref)
        assertTrue(out.getValue(CardType.ENCRYPTED_AND_SIGNED).emails.isEmpty())
    }

    @Test fun an_email_type_change_replaces_only_home_and_work_and_keeps_group_and_keys() {
        val out = rendered(
            ContactPatch(
                emails = ContactPatch.ListPatch(
                    modified = listOf(
                        DecryptedEmail("alice@example.com", types = listOf("work"), isPrimary = true)
                    )
                )
            )
        )

        val signed = out.getValue(CardType.SIGNED)
        val email = signed.emails.single { it.value == "alice@example.com" }
        assertEquals(listOf("work"), email.types.map { it.value })
        assertEquals("item1", email.group)
        assertEquals(1, email.pref)
        assertEquals(1, signed.keys.size)

        val untyped = DecryptedEmail("alice@example.com", isPrimary = true)
        val back = rendered(ContactPatch(emails = ContactPatch.ListPatch(modified = listOf(untyped))))
        assertTrue(back.getValue(CardType.SIGNED).emails.single { it.value == "alice@example.com" }.types.isEmpty())
    }

    @Test fun an_added_email_carries_its_type() {
        val home = DecryptedEmail("home@example.com", types = listOf("home"))
        val out = rendered(ContactPatch(emails = ContactPatch.ListPatch(added = listOf(home))))

        val added = out.getValue(CardType.SIGNED).emails.single { it.value == "home@example.com" }
        assertEquals(listOf("home"), added.types.map { it.value })
    }

    @Test fun removing_an_email_removes_its_key_and_x_pm_group_mates() {
        val out = rendered(
            ContactPatch(emails = ContactPatch.ListPatch(removed = listOf(DecryptedEmail("alice@example.com"))))
        )

        val signed = out.getValue(CardType.SIGNED)
        assertEquals(listOf("alice@work.example"), signed.emails.map { it.value })
        assertTrue(signed.keys.isEmpty())
        assertNull(signed.getExtendedProperty("X-PM-ENCRYPT"))
        assertNull(signed.getExtendedProperty("X-PM-SIGN"))
    }

    // ---- removing one property leaves the others of its group (review 2026-11-18) ----

    private val groupedCard = """
        BEGIN:VCARD
        VERSION:4.0
        item1.TEL:+390212345678
        item1.X-ABLabel:Ufficio
        item3.TEL:+390298765432
        item3.URL:https://example.com
        item3.X-ABLabel:Studio
        item4.ADR:;;Via Roma 1;Milano;;20100;Italia
        item4.TEL:+390211111111
        END:VCARD
    """.trimIndent()

    private fun groupedCarrier() = listOf(
        DecryptedCard(CardType.SIGNED, signedCard, verified = true),
        DecryptedCard(CardType.ENCRYPTED_AND_SIGNED, groupedCard, verified = true)
    )

    @Test fun removing_a_phone_leaves_a_website_of_the_same_group_and_their_label() {
        val out = rendered(
            ContactPatch(phones = ContactPatch.ListPatch(removed = listOf(DecryptedPhone("+390298765432")))),
            groupedCarrier()
        )

        val enc = out.getValue(CardType.ENCRYPTED_AND_SIGNED)
        assertEquals(listOf("+390212345678", "+390211111111"), enc.telephoneNumbers.map { it.text })
        assertEquals(listOf("https://example.com"), enc.urls.map { it.value })
        assertEquals("the label still describes the website", listOf("Ufficio", "Studio"), labels(enc))
    }

    @Test fun removing_a_website_leaves_a_phone_of_the_same_group() {
        val out = rendered(ContactPatch(websites = ContactPatch.Change(emptyList())), groupedCarrier())

        val enc = out.getValue(CardType.ENCRYPTED_AND_SIGNED)
        assertTrue(enc.urls.isEmpty())
        assertEquals(3, enc.telephoneNumbers.size)
    }

    @Test fun removing_an_address_leaves_a_phone_of_the_same_group() {
        val address = DecryptedAddress(
            street = "Via Roma 1",
            locality = "Milano",
            postalCode = "20100",
            country = "Italia"
        )
        val out = rendered(
            ContactPatch(addresses = ContactPatch.ListPatch(removed = listOf(address))),
            groupedCarrier()
        )

        val enc = out.getValue(CardType.ENCRYPTED_AND_SIGNED)
        assertTrue(enc.addresses.isEmpty())
        assertEquals(3, enc.telephoneNumbers.size)
    }

    @Test fun removing_a_phone_leaves_an_email_that_uses_the_same_group_name_in_another_card() {
        // An imported card can number its own groups from item1, as the signed card does for emails.
        val out = rendered(
            ContactPatch(phones = ContactPatch.ListPatch(removed = listOf(DecryptedPhone("+390212345678")))),
            groupedCarrier()
        )

        val signed = out.getValue(CardType.SIGNED)
        assertEquals(listOf("alice@example.com", "alice@work.example"), signed.emails.map { it.value })
        assertEquals(1, signed.keys.size)
        assertNotNull(signed.getExtendedProperty("X-PM-ENCRYPT"))
    }

    @Test fun a_label_goes_with_the_last_property_of_its_group() {
        val out = rendered(
            ContactPatch(
                phones = ContactPatch.ListPatch(removed = listOf(DecryptedPhone("+390298765432"))),
                websites = ContactPatch.Change(emptyList())
            ),
            groupedCarrier()
        )

        assertEquals(listOf("Ufficio"), labels(out.getValue(CardType.ENCRYPTED_AND_SIGNED)))
    }

    private fun labels(card: VCard) = card.getExtendedProperties("X-ABLabel").map { it.value }

    @Test fun pref_is_written_only_when_primary_changed() {
        val untouched = rendered(ContactPatch())
        assertNull(untouched.getValue(CardType.SIGNED).emails[1].pref)

        val moved = rendered(
            ContactPatch(
                emails = ContactPatch.ListPatch(
                    modified = listOf(
                        DecryptedEmail("alice@example.com", isPrimary = false),
                        DecryptedEmail("alice@work.example", isPrimary = true)
                    )
                )
            )
        )
        val emails = moved.getValue(CardType.SIGNED).emails.associateBy { it.value }
        assertNull(emails.getValue("alice@example.com").pref)
        assertEquals(1, emails.getValue("alice@work.example").pref)
    }

    @Test fun modifying_a_phone_keeps_its_foreign_type_tokens() {
        val out = rendered(
            ContactPatch(
                phones = ContactPatch.ListPatch(modified = listOf(DecryptedPhone("+15550001", listOf("work"))))
            )
        )

        val tel = out.getValue(CardType.ENCRYPTED_AND_SIGNED).telephoneNumbers.single { it.text == "+15550001" }
        assertEquals(setOf("work", "voice"), tel.types.map { it.value }.toSet())
        assertNull(tel.pref)
    }

    // ---- a changed key is replaced as a whole (ADR-0017, 2026-10-14) ----

    private val repeatedNumberCard = """
        BEGIN:VCARD
        VERSION:4.0
        TEL;TYPE=cell:+1555
        item5.TEL;TYPE=work:+1555
        item5.X-ABLabel:Desk
        ADR;TYPE=home:;;1 Main St;Springfield;IL;62701;USA
        ADR;TYPE=work:;;1 Main St;Springfield;IL;62701;USA
        END:VCARD
    """.trimIndent()

    private fun repeatedNumberCarrier() = listOf(
        DecryptedCard(CardType.SIGNED, signedCard, verified = true),
        DecryptedCard(CardType.ENCRYPTED_AND_SIGNED, repeatedNumberCard, verified = true)
    )

    private fun phonesPatched(vararg wanted: DecryptedPhone): VCard = rendered(
        ContactPatch(phones = ContactPatch.ListPatch(modified = wanted.toList())),
        repeatedNumberCarrier()
    ).getValue(CardType.ENCRYPTED_AND_SIGNED)

    @Test fun a_modified_phone_group_leaves_a_matching_property_untouched_and_edits_the_other_in_place() {
        val card = phonesPatched(DecryptedPhone("+1555", listOf("work")), DecryptedPhone("+1555", listOf("home")))

        val tels = card.telephoneNumbers
        assertEquals(2, tels.size)
        val desk = tels.single { it.group == "item5" }
        assertEquals("the work number kept its type, group and label", listOf("work"), desk.types.map { it.value })
        assertEquals("Desk", card.getExtendedProperty("X-ABLabel").value)
        assertEquals(listOf("home"), tels.single { it.group == null }.types.map { it.value })
    }

    @Test fun a_modified_phone_group_with_fewer_entries_removes_the_surplus_with_its_group_mates() {
        val card = phonesPatched(DecryptedPhone("+1555", listOf("cell")))

        assertEquals(listOf(listOf("cell")), card.telephoneNumbers.map { t -> t.types.map { it.value } })
        assertNull(card.getExtendedProperty("X-ABLabel"))
    }

    @Test fun a_modified_phone_group_with_more_entries_adds_the_shortfall_to_the_encrypted_card() {
        val card = phonesPatched(
            DecryptedPhone("+1555", listOf("cell")),
            DecryptedPhone("+1555", listOf("work")),
            DecryptedPhone("+1555", listOf("home"))
        )

        assertEquals(
            setOf(listOf("cell"), listOf("work"), listOf("home")),
            card.telephoneNumbers.map { t -> t.types.map { it.value } }.toSet()
        )
    }

    @Test fun a_modified_address_group_is_replaced_as_a_whole() {
        val address = DecryptedAddress(
            street = "1 Main St",
            locality = "Springfield",
            region = "IL",
            postalCode = "62701",
            country = "USA",
            types = listOf("work")
        )

        val card = rendered(
            ContactPatch(addresses = ContactPatch.ListPatch(modified = listOf(address))),
            repeatedNumberCarrier()
        ).getValue(CardType.ENCRYPTED_AND_SIGNED)

        assertEquals(listOf(listOf("work")), card.addresses.map { a -> a.types.map { it.value } })
    }

    @Test fun name_and_organization_are_patched_component_wise() {
        val out = rendered(
            ContactPatch(
                structuredName = ContactPatch.Change(
                    // The projection keeps one element per list; the patch carries what it saw.
                    DecryptedStructuredName(
                        given = "Alicia",
                        family = "Example",
                        additionalNames = listOf("May"),
                        prefixes = listOf("Dr."),
                        suffixes = listOf("PhD")
                    )
                ),
                organization = ContactPatch.Change(
                    DecryptedOrganization(company = "Acme Corp", department = "R&D", title = "Principal")
                )
            )
        )

        val enc = out.getValue(CardType.ENCRYPTED_AND_SIGNED)
        assertEquals("Alicia", enc.structuredName.given)
        assertEquals(listOf("May", "Jane"), enc.structuredName.additionalNames)
        assertEquals(listOf("Dr."), enc.structuredName.prefixes)
        assertEquals(listOf("Acme Corp", "R&D", "Platform"), enc.organization.values)
        assertEquals(listOf("Principal", "Lead"), enc.titles.map { it.value })
    }

    @Test fun photo_is_replaced_in_place_and_removed_on_null() {
        val replaced = rendered(
            ContactPatch(photo = ContactPatch.Change(DecryptedPhoto(byteArrayOf(1, 2, 3), "image/png")))
        )
        val photo = replaced.getValue(CardType.ENCRYPTED_AND_SIGNED).photos.single()
        assertEquals(listOf<Byte>(1, 2, 3), photo.data.toList())
        assertEquals("image/png", photo.contentType.mediaType)

        val removed = rendered(ContactPatch(photo = ContactPatch.Change(null)))
        assertTrue(removed.getValue(CardType.ENCRYPTED_AND_SIGNED).photos.isEmpty())
    }

    @Test fun legacy_email_in_the_encrypted_card_moves_to_the_signed_card_and_stray_uid_is_dropped() {
        val legacyEncrypted = """
            BEGIN:VCARD
            VERSION:4.0
            UID:stray
            EMAIL:legacy@example.com
            TEL:+1
            END:VCARD
        """.trimIndent()
        val out = rendered(
            ContactPatch(),
            listOf(
                DecryptedCard(CardType.SIGNED, "BEGIN:VCARD\nVERSION:4.0\nFN:L\nUID:real\nEND:VCARD", verified = true),
                DecryptedCard(CardType.ENCRYPTED_AND_SIGNED, legacyEncrypted, verified = true)
            )
        )

        val movedEmail = out.getValue(CardType.SIGNED).emails.single()
        assertEquals("legacy@example.com", movedEmail.value)
        assertEquals("a moved email gets the group Proton requires", "item1", movedEmail.group)
        assertEquals("real", out.getValue(CardType.SIGNED).uid.value)
        val enc = out.getValue(CardType.ENCRYPTED_AND_SIGNED)
        assertNull(enc.uid)
        assertTrue(enc.emails.isEmpty())
        assertEquals("+1", enc.telephoneNumbers[0].text)
    }

    @Test fun a_server_made_clear_text_carrier_is_rebuilt_into_the_cards_proton_accepts() {
        // What an auto-saved contact looks like: one CLEAR_TEXT card, no signature anywhere.
        val autoSaved = """
            BEGIN:VCARD
            VERSION:4.0
            FN:auto@example.com
            UID:proton-auto
            item1.EMAIL;PREF=1:auto@example.com
            CATEGORIES:Auto
            END:VCARD
        """.trimIndent()
        val out = rendered(
            ContactPatch(
                fullName = ContactPatch.Change("Auto Saved"),
                structuredName = ContactPatch.Change(DecryptedStructuredName(given = "Auto", family = "Saved"))
            ),
            listOf(DecryptedCard(CardType.CLEAR_TEXT, autoSaved, verified = true))
        )

        val signed = out.getValue(CardType.SIGNED)
        assertEquals("a card made here is 4.0, as Proton requires", VCardVersion.V4_0, signed.version)
        assertEquals(VCardVersion.V4_0, out.getValue(CardType.ENCRYPTED_AND_SIGNED).version)
        assertEquals("PREF survives as PREF, not as a 3.0 TYPE=pref", 1, signed.emails.single().pref)
        assertEquals("Auto Saved", signed.formattedName.value)
        assertEquals("the server's UID is kept, not minted anew", "proton-auto", signed.uid.value)
        assertEquals("auto@example.com", signed.emails.single().value)
        assertEquals("item1", signed.emails.single().group)
        val clear = out.getValue(CardType.CLEAR_TEXT)
        assertNull(clear.formattedName)
        assertTrue(clear.emails.isEmpty())
        assertEquals(listOf("Auto"), clear.categories.values)
        assertEquals("Saved", out.getValue(CardType.ENCRYPTED_AND_SIGNED).structuredName.family)
    }

    @Test fun key_fields_in_an_unsigned_card_are_not_moved_into_the_signed_card() {
        // Review 2026-12-24: anyone who can write to the account can add an unsigned card. Its
        // KEY, in the group of an email of the signed card, used to be moved into the signed
        // card and signed with the user's key on the next edit: a pinned key the user never saw.
        val planted = """
            BEGIN:VCARD
            VERSION:4.0
            CATEGORIES:Family
            item2.KEY;PREF=1:data:application/pgp-keys;base64,QVRUQUNLRVI=
            item2.X-PM-ENCRYPT:true
            item2.X-PM-SIGN:true
            END:VCARD
        """.trimIndent()
        for (type in listOf(CardType.CLEAR_TEXT, CardType.ENCRYPTED)) {
            val out = rendered(
                ContactPatch(notes = ContactPatch.Change(listOf("Keep me", "New note"))),
                carrier().take(2) + DecryptedCard(type, planted, verified = true)
            )

            val signed = out.getValue(CardType.SIGNED)
            assertEquals("only the key the signed card held: $type", listOf("item1"), signed.keys.map { it.group })
            assertTrue(signed.extendedProperties.none { it.group == "item2" })
            assertTrue(out.values.none { card -> card.keys.any { it.group == "item2" } })
            assertTrue(out.values.none { card -> card.extendedProperties.any { it.group == "item2" } })
            assertEquals("true", signed.getExtendedProperty("X-PM-ENCRYPT").value)
        }
    }

    @Test fun key_fields_of_a_contact_that_was_never_signed_are_not_signed_either() {
        // An edit signs such a contact (ADR-0017, 2026-11-17): its name and email, which the
        // user sees on the phone, not a key that was in force nowhere.
        val unsigned = """
            BEGIN:VCARD
            VERSION:4.0
            FN:auto@example.com
            UID:proton-auto
            item1.EMAIL;PREF=1:auto@example.com
            item1.KEY;PREF=1:data:application/pgp-keys;base64,QVRUQUNLRVI=
            item1.X-PM-ENCRYPT:true
            END:VCARD
        """.trimIndent()
        val out = rendered(
            ContactPatch(fullName = ContactPatch.Change("Auto Saved")),
            listOf(DecryptedCard(CardType.CLEAR_TEXT, unsigned, verified = true))
        )

        val signed = out.getValue(CardType.SIGNED)
        assertEquals("auto@example.com", signed.emails.single().value)
        assertEquals("proton-auto", signed.uid.value)
        assertTrue(out.values.all { it.keys.isEmpty() })
        assertTrue(out.values.all { card -> card.extendedProperties.none { it.propertyName.startsWith("X-PM-") } })
    }

    @Test fun key_fields_of_a_signed_card_stay_even_when_they_sit_in_the_encrypted_one() {
        val encryptedWithKey = """
            BEGIN:VCARD
            VERSION:4.0
            NOTE:Keep me
            item2.KEY;PREF=1:data:application/pgp-keys;base64,U0lHTkVE
            END:VCARD
        """.trimIndent()
        val out = rendered(
            ContactPatch(notes = ContactPatch.Change(listOf("Keep me", "New note"))),
            listOf(
                DecryptedCard(CardType.SIGNED, signedCard, verified = true),
                DecryptedCard(CardType.ENCRYPTED_AND_SIGNED, encryptedWithKey, verified = true)
            )
        )

        assertEquals(setOf("item1", "item2"), out.getValue(CardType.SIGNED).keys.map { it.group }.toSet())
    }

    @Test fun an_im_handle_a_uri_does_not_take_is_escaped_and_reads_back_as_it_was() {
        // Review 2026-12-24: `URI("skype:john doe")` threw a checked exception nothing caught,
        // so no change of a contact with such a handle ever left the phone.
        for (handle in listOf("john doe", "room#1", "50%off")) {
            val added = DecryptedIm(handle = handle, protocol = "skype")
            val out = rendered(ContactPatch(imAccounts = ContactPatch.ListPatch(added = listOf(added))))

            val uri = out.getValue(CardType.ENCRYPTED_AND_SIGNED).impps.single().uri
            assertEquals("skype", uri.scheme)
            assertEquals(handle, uri.schemeSpecificPart)
        }
    }

    @Test fun an_im_whose_protocol_is_no_uri_scheme_is_left_out_and_the_rest_of_the_change_goes_through() {
        val out = rendered(
            ContactPatch(
                notes = ContactPatch.Change(listOf("Keep me", "New note")),
                imAccounts = ContactPatch.ListPatch(added = listOf(DecryptedIm(handle = "ali", protocol = "My IM")))
            )
        )

        val enc = out.getValue(CardType.ENCRYPTED_AND_SIGNED)
        assertTrue(enc.impps.isEmpty())
        assertEquals(listOf("Keep me", "New note"), enc.notes.map { it.value })
    }

    @Test fun an_escaped_im_handle_is_found_again_when_it_is_removed() {
        val im = DecryptedIm(handle = "john doe", protocol = "skype")
        val patcher = CardPatcher(carrier(), fallbackUid = "urn:uuid:fallback")
        patcher.apply(ContactPatch(imAccounts = ContactPatch.ListPatch(added = listOf(im))))
        val withIm = patcher.render().map { (type, text) -> DecryptedCard(type, text, verified = true) }

        val out = rendered(ContactPatch(imAccounts = ContactPatch.ListPatch(removed = listOf(im))), withIm)

        assertTrue(out.getValue(CardType.ENCRYPTED_AND_SIGNED).impps.isEmpty())
    }

    @Test fun an_im_account_proton_spells_differently_from_the_phone_is_still_removed() {
        // Review 2026-12-24: the phone gives back `yahoo` and `xmpp`; the card said `ymsgr` and
        // `XMPP`, nothing matched, and the account came back on the next pull.
        val withIms = encryptedCard.replace("END:VCARD", "IMPP:ymsgr:alice\nIMPP:XMPP:bob@x.example\nEND:VCARD")
        val cards = carrier().map {
            if (it.originalType == CardType.ENCRYPTED_AND_SIGNED) it.copy(plaintext = withIms) else it
        }
        val removed = listOf(
            DecryptedIm(handle = "alice", protocol = "yahoo"),
            DecryptedIm(handle = "bob@x.example", protocol = "xmpp")
        )

        val out = rendered(ContactPatch(imAccounts = ContactPatch.ListPatch(removed = removed)), cards)

        assertTrue(out.getValue(CardType.ENCRYPTED_AND_SIGNED).impps.isEmpty())
    }

    @Test fun shape_names_types_groups_and_parameters_but_no_values() {
        val shape = CardShape.of(CardType.SIGNED, signedCard)
        assertTrue(shape, shape.startsWith("SIGNED[") && shape.contains("item1.EMAIL;PREF") && shape.contains("UID"))
        assertTrue("no value leaks", !shape.contains("alice") && !shape.contains("proton-web-uid"))
    }

    @Test fun a_vcard_3_carrier_keeps_its_version_only_properties() {
        val v3 = """
            BEGIN:VCARD
            VERSION:3.0
            N:Old;Legacy;;;
            TEL;TYPE=pref,home:+2
            LABEL;TYPE=home:Some label
            END:VCARD
        """.trimIndent()
        val out = rendered(
            ContactPatch(notes = ContactPatch.Change(listOf("n"))),
            listOf(
                DecryptedCard(CardType.SIGNED, "BEGIN:VCARD\nVERSION:4.0\nFN:L\nUID:u\nEND:VCARD", verified = true),
                DecryptedCard(CardType.ENCRYPTED_AND_SIGNED, v3, verified = true)
            )
        )

        val enc = out.getValue(CardType.ENCRYPTED_AND_SIGNED)
        assertEquals(setOf("pref", "home"), enc.telephoneNumbers[0].types.map { it.value }.toSet())
        assertEquals("Some label", enc.getProperty(ezvcard.property.Label::class.java).value)
        assertEquals(listOf("n"), enc.notes.map { it.value })
    }

    @Test fun a_missing_signed_uid_falls_back_and_an_emptied_card_is_dropped() {
        val out = rendered(
            ContactPatch(notes = ContactPatch.Change(emptyList())),
            listOf(
                DecryptedCard(CardType.SIGNED, "BEGIN:VCARD\nVERSION:4.0\nFN:L\nEND:VCARD", verified = true),
                DecryptedCard(
                    CardType.ENCRYPTED_AND_SIGNED,
                    "BEGIN:VCARD\nVERSION:4.0\nNOTE:only\nEND:VCARD",
                    verified = true
                )
            )
        )

        assertEquals("urn:uuid:fallback", out.getValue(CardType.SIGNED).uid.value)
        assertEquals(setOf(CardType.SIGNED), out.keys)
    }
}
