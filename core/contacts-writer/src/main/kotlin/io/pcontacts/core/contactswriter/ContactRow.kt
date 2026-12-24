// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.contactswriter

/**
 * Writer-shaped contact row. Holds everything a single ContactsContract
 * RawContact + its child Data rows need (plan §8 mapping).
 *
 * `sourceId` is the Proton ContactID. We store it on `RawContacts.SOURCE_ID`
 * so the next sync run can find this row again without consulting Room.
 *
 * Field semantics:
 *   - `displayName` lands in StructuredName.DISPLAY_NAME when non-null
 *     and non-blank. When both `displayName` and `structuredName` are
 *     absent the writer emits no StructuredName row at all so Android's
 *     aggregator can adopt a name from any RawContact we merge into
 *     (e.g. a phone-only Proton entry that aggregates with a local
 *     WhatsApp / SIM contact must not steal that contact's name).
 *   - `structuredName` populates the per-piece columns (GIVEN/FAMILY/
 *     MIDDLE/PREFIX/SUFFIX) on the same Data row when non-null.
 *   - `emails` order is significant: position 0 is the "primary"
 *     (IS_PRIMARY). `emailTypes` holds the type of an address that is
 *     home or work; any other is OTHER (ADR-0023, 2026-10-15).
 *   - `phones`: the one flagged PhoneEntry.isPrimary is IS_PRIMARY;
 *     with none flagged, none is (ADR-0010, 2026-12-24).
 *   - `addresses` likewise.
 *   - IS_SUPER_PRIMARY, the default of the aggregated contact, is the
 *     user's and is never written (ADR-0010, 2026-12-24).
 *   - `organization`: one ContactsContract.Organization Data row per
 *     contact (multi-org is rare and not yet modelled).
 *   - `notes`: one Note Data row per entry.
 *   - `imAccounts`: one Im Data row per entry.
 *   - `birthday` / `anniversary`: one Event row each (TYPE_BIRTHDAY /
 *     TYPE_ANNIVERSARY), START_DATE in Android's form — `yyyy-MM-dd`,
 *     `--MM-dd` without a year, or free text as found.
 *   - `nicknames` / `websites`: one Nickname / Website row per entry.
 *   - `photo`: one Photo Data row (inline). Display-stream / large
 *     photos via RawContacts.DisplayPhoto land with the complete version.
 *
 * Init guard: contact must carry at least one user-actionable field
 * (email / phone / address / im). Name-only / note-only / org-only
 * contacts aren't representable yet; they're absent from the listing
 * endpoints we enumerate against anyway.
 */
data class ContactRow(
    val sourceId: String,
    val displayName: String?,
    val structuredName: StructuredName? = null,
    val emails: List<String>,
    val phones: List<PhoneEntry> = emptyList(),
    val addresses: List<PostalAddress> = emptyList(),
    val organization: Organization? = null,
    val notes: List<String> = emptyList(),
    val imAccounts: List<ImAccount> = emptyList(),
    val birthday: String? = null,
    val anniversary: String? = null,
    val nicknames: List<String> = emptyList(),
    val websites: List<String> = emptyList(),
    val photo: ContactPhoto? = null,
    /**
     * Local Android Groups._ID values this contact belongs to.
     * The engine pre-resolves Proton LabelIDs to local row IDs
     * via LocalGroupsWriter before constructing the ContactRow;
     * this keeps the writer oblivious to Proton's label taxonomy.
     */
    val groupRowIds: List<Long> = emptyList(),
    /** The type of each email that is [EmailType.HOME] or [EmailType.WORK]; an address not here is OTHER. */
    val emailTypes: Map<String, EmailType> = emptyMap()
) {
    fun emailType(address: String): EmailType = emailTypes[address] ?: EmailType.OTHER

    init {
        // A Proton contact needs no phone or email to be valid — a name alone
        // is a contact (a note-only contact still has its FN). Only a row
        // that says nothing at all is unrepresentable.
        val hasName = !displayName.isNullOrBlank() || structuredName != null
        val hasField = emails.isNotEmpty() || phones.isNotEmpty() || addresses.isNotEmpty() ||
            imAccounts.isNotEmpty() || organization != null || notes.isNotEmpty() || photo != null ||
            hasExtraField()
        require(hasName || hasField) { "ContactRow must carry a name or at least one field" }
    }

    private fun hasExtraField(): Boolean =
        birthday != null || anniversary != null || nicknames.isNotEmpty() || websites.isNotEmpty()
}

/**
 * ContactsContract's StructuredName Data row carries one column per
 * piece — there's no "additionalNames[]" list column, so vCard
 * fragments with multiple middle names / prefixes / suffixes get
 * collapsed to their first non-blank element by DecryptedContactToRow.
 */
data class StructuredName(
    val given: String? = null,
    val family: String? = null,
    val middle: String? = null,
    val prefix: String? = null,
    val suffix: String? = null
)

data class PhoneEntry(
    val number: String,
    val type: PhoneType = PhoneType.OTHER,
    val isPrimary: Boolean = false
)

/** The email types Proton's editor and Android share; the token mapping lives in [EmailTypeMapper]. */
enum class EmailType { HOME, WORK, OTHER }

/**
 * MVP subset of `ContactsContract.CommonDataKinds.Phone.TYPE_*`.
 * Token mapping lives in `PhoneTypeMapper`. CUSTOM + LABEL ships
 * with the complete version.
 */
enum class PhoneType {
    HOME, WORK, MOBILE, FAX_HOME, FAX_WORK, PAGER, MAIN, OTHER
}

/**
 * StructuredPostal Data row content. Every component nullable; the
 * writer skips columns whose value is null or blank. ContactsContract
 * also has a FORMATTED_ADDRESS column the system populates from the
 * structured pieces — we don't write it explicitly.
 */
data class PostalAddress(
    val poBox: String? = null,
    val neighborhood: String? = null,   // RFC 6350 §6.3.1 "extended-address"
    val street: String? = null,
    val city: String? = null,
    val region: String? = null,
    val postcode: String? = null,
    val country: String? = null,
    val type: PostalAddressType = PostalAddressType.OTHER,
    val isPrimary: Boolean = false
)

enum class PostalAddressType { HOME, WORK, OTHER }

/**
 * Organization Data row content. ContactsContract surfaces these as
 * separate columns on the same row (COMPANY, DEPARTMENT, TITLE).
 */
data class Organization(
    val company: String? = null,
    val department: String? = null,
    val title: String? = null
)

/**
 * Im Data row content. `protocol` is the constant tier ContactsContract
 * recognises; CUSTOM tiers carry `customProtocol` as the label. The
 * URI-scheme → Im.PROTOCOL_* mapping lives in `ImProtocolMapper`.
 */
data class ImAccount(
    val handle: String,
    val protocol: ImProtocol = ImProtocol.CUSTOM,
    val customProtocol: String? = null,
    val type: ImAccountType = ImAccountType.OTHER
)

enum class ImProtocol {
    JABBER, AIM, MSN, YAHOO, SKYPE, QQ, GOOGLE_TALK, ICQ, NETMEETING, CUSTOM
}

/** Im row TYPE column — home / work / other. */
enum class ImAccountType { HOME, WORK, OTHER }

/**
 * Inline Photo Data row content. ContactsContract's Photo.PHOTO column
 * accepts a BLOB; large images should ideally go to RawContacts.DisplayPhoto
 * via openOutputStream. MVP writes whatever bytes arrive and logs a
 * warning if they're past the safe inline cap.
 *
 * Custom equals/hashCode because the default data-class behaviour on
 * `ByteArray` uses reference identity; value equality is what callers
 * (including the engine's hash) expect.
 */
data class ContactPhoto(
    val data: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ContactPhoto) return false
        return data.contentEquals(other.data)
    }

    override fun hashCode(): Int = data.contentHashCode()
}
