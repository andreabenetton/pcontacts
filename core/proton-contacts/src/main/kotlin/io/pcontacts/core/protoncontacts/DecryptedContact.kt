// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.protoncontacts

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/**
 * Merged, decrypted contact — the input the ContactsContract writer
 * eventually consumes (task 18). Intentionally a thin Kotlin model
 * rather than ez-vcard's `VCard` type so :core:proton-contacts owns
 * the public surface and downstream modules don't pick up ez-vcard at
 * compile time.
 *
 * `verified` is true iff the contact has at least one SIGNED /
 * ENCRYPTED_AND_SIGNED card, every such card verified successfully and
 * no unsigned card beside them says more than its categories
 * (`unverifiedCardCount` counts both kinds; review 2026-12-24);
 * [signed] tells an unsigned contact from one whose signature failed. The flag lands in
 * `contact_map.is_verified` (ADR-0008) so a future settings screen can
 * surface "X contacts could not be verified" without exposing which.
 *
 * Plan §6 / §8 coverage:
 *   FN / N           → fullName / structuredName
 *   EMAIL            → emails
 *   TEL              → phones
 *   ADR              → addresses
 *   ORG + TITLE      → organization
 *   NOTE             → notes
 *   IMPP             → imAccounts
 *   BDAY / ANNIVERSARY → birthday / anniversary (ADR-0023, 2026-09-24)
 *   NICKNAME / URL   → nicknames / websites
 *   PHOTO (inline)   → photo
 *
 * Groups (CATEGORIES + Proton LabelIDs → GroupMembership) are
 * handled by LocalGroupsWriter and ContactDetailSyncEngine via the
 * labels-listing API and GroupMap lifecycle plumbing.
 *
 * Serializable so the sync engine can persist the last-known server
 * state as a merge base (ADR-0017 §3, sealed under the Keystore KEK
 * per ADR-0018). Photo bytes never enter that blob; the photo takes
 * part in the merge through two digests instead (ADR-0017 second
 * amendment): [serverPhotoHash] is the digest of the server's bytes,
 * [localPhotoHash] the digest of the bytes as the provider stored
 * them (it re-encodes inline photos, so the two never agree), null
 * when the phone had no photo, or [PhotoHash.UNKNOWN].
 *
 * [cards] are the decrypted server cards this contact was projected
 * from — the carrier an update is patched onto ([ContactSerializer]).
 * Heap only, never serialised.
 *
 * [unknownCardTypes] are the wire `Type` values of server cards this
 * build does not know and therefore left unread. An update would send
 * the contact back without them, so a contact that has any is not
 * written to (ADR-0029, rule 6). Heap only.
 */
@Serializable
data class DecryptedContact(
    val protonContactId: String,
    val protonUid: String?,
    val fullName: String?,
    val structuredName: DecryptedStructuredName? = null,
    val emails: List<DecryptedEmail>,
    val phones: List<DecryptedPhone> = emptyList(),
    val addresses: List<DecryptedAddress> = emptyList(),
    val organization: DecryptedOrganization? = null,
    val notes: List<String> = emptyList(),
    val imAccounts: List<DecryptedIm> = emptyList(),
    /** Android Event form: `yyyy-MM-dd`, `--MM-dd` without a year, or free text ([VCardDates]). */
    val birthday: String? = null,
    val anniversary: String? = null,
    val nicknames: List<String> = emptyList(),
    val websites: List<String> = emptyList(),
    @Transient val photo: DecryptedPhoto? = null,
    val serverPhotoHash: String? = null,
    val localPhotoHash: String? = null,
    val verified: Boolean,
    /**
     * At least one card is meant to carry a signature (SIGNED or ENCRYPTED_AND_SIGNED). A contact
     * with none — cleartext and unsigned encrypted cards only, as some imports and auto-saved
     * contacts are — is not signed, which is not the same as signed and failed (review
     * 2026-11-17, F7). Defaults to true so merge bases stored before it still read.
     */
    val signed: Boolean = true,
    val cardCount: Int,
    val unverifiedCardCount: Int,
    @Transient val cards: List<DecryptedCard> = emptyList(),
    @Transient val unknownCardTypes: List<Int> = emptyList()
) {
    companion object {
        fun empty(protonContactId: String) = DecryptedContact(
            protonContactId = protonContactId,
            protonUid = null,
            fullName = null,
            structuredName = null,
            emails = emptyList(),
            phones = emptyList(),
            addresses = emptyList(),
            organization = null,
            notes = emptyList(),
            imAccounts = emptyList(),
            photo = null,
            verified = false,
            signed = false,
            cardCount = 0,
            unverifiedCardCount = 0
        )
    }
}

/**
 * vCard `N` projection. All fields optional; merger sets null /
 * empty when the source vCard omits the corresponding component.
 * The writer collapses each list to its first non-blank entry
 * (ContactsContract surfaces only one MIDDLE_NAME / PREFIX /
 * SUFFIX column per StructuredName Data row).
 */
@Serializable
data class DecryptedStructuredName(
    val given: String? = null,
    val family: String? = null,
    val additionalNames: List<String> = emptyList(),
    val prefixes: List<String> = emptyList(),
    val suffixes: List<String> = emptyList()
)

@Serializable
data class DecryptedEmail(
    val address: String,
    val types: List<String> = emptyList(),
    val isPrimary: Boolean = false
)

/**
 * vCard `TEL` projection. `types` carries the raw vCard TYPE tokens
 * ("home", "work", "cell", "fax", ...) — the writer maps these to
 * Android's Phone.TYPE_* constants via PhoneTypeMapper.
 */
@Serializable
data class DecryptedPhone(
    val number: String,
    val types: List<String> = emptyList(),
    val isPrimary: Boolean = false
)

/**
 * vCard `ADR` projection. RFC 6350 §6.3.1 component order:
 *   po-box ; ext ; street ; locality ; region ; postal-code ; country
 *
 * ContactsContract has columns for every piece (POBOX, NEIGHBORHOOD
 * for ext, STREET, CITY, REGION, POSTCODE, COUNTRY); we keep all
 * seven on the model so the writer's projection is lossless.
 */
@Serializable
data class DecryptedAddress(
    val poBox: String? = null,
    val extendedAddress: String? = null,
    val street: String? = null,
    val locality: String? = null,
    val region: String? = null,
    val postalCode: String? = null,
    val country: String? = null,
    val types: List<String> = emptyList(),
    val isPrimary: Boolean = false
)

/**
 * vCard `ORG` + first `TITLE`. Proton ships multi-component ORG
 * (`Company;Department`) — we keep both and the title separately.
 * Only the first TITLE is surfaced; multi-role contacts are rare
 * enough that the additional rows aren't worth a list column.
 */
@Serializable
data class DecryptedOrganization(
    val company: String? = null,
    val department: String? = null,
    val title: String? = null
)

/**
 * vCard `IMPP` projection. RFC 6350 §6.4.3 — IMPP value is a URI:
 *   xmpp:alice@example.com
 *   skype:alice.live
 *   sip:alice@voip.example
 *
 * `protocol` is the URI scheme; `handle` is the rest. ContactsContract
 * recognises a fixed set of protocols (JABBER / AIM / MSN / etc.) plus
 * a CUSTOM tier for everything else — the writer's ImProtocolMapper
 * handles the matrix.
 */
@Serializable
data class DecryptedIm(
    val handle: String,
    val protocol: String? = null,
    val types: List<String> = emptyList()
)

/**
 * vCard inline `PHOTO`. URL-reference photos (PHOTO: URL form) aren't
 * fetched by MVP — only inline binary blobs land here.
 *
 * Custom equals/hashCode because the default data-class behaviour on
 * `ByteArray` uses reference identity; we want value equality so the
 * sync engine's hash comparison stays meaningful.
 */
data class DecryptedPhoto(
    val data: ByteArray,
    val mimeType: String? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DecryptedPhoto) return false
        return data.contentEquals(other.data) && mimeType == other.mimeType
    }

    override fun hashCode(): Int =
        31 * data.contentHashCode() + (mimeType?.hashCode() ?: 0)
}
