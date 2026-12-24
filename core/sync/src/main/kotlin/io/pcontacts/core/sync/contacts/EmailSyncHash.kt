// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.sync.contacts

import io.pcontacts.core.contactswriter.ContactRow
import io.pcontacts.core.contactswriter.ImAccount
import io.pcontacts.core.contactswriter.PostalAddress
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest

/**
 * Content hash for the writer's shape. Storing this in
 * `contact_map.content_hash` (ADR-0008) lets the next sync run skip
 * rewriting RawContacts whose underlying data hasn't changed — the
 * load-bearing piece for the §17 task-16 idempotency requirement.
 *
 * Covers every field that lands in ContactsContract:
 *   sourceId | displayName | structuredName | emails | phones |
 *   addresses | organization | notes | imAccounts | birthday |
 *   anniversary | nicknames | websites | photo bytes
 *
 * Hash format is private to the engine. A bump that follows a change in
 * what the writer emits invalidates every stored hash, so the first sync
 * after it writes every contact once; a bump of the encoding alone (v5)
 * does not ([matches]).
 *
 * Implementation builds the payload as raw bytes (photo data is
 * appended verbatim rather than UTF-8-encoded text) so binary
 * fields are hashed bit-exactly.
 */
object EmailSyncHash {

    /**
     * Plaintext prefix on the hash string (NOT folded into the SHA
     * payload). Marks cross-version changes to what the writer EMITS
     * for a given [ContactRow] — for example the Phase 12 chip rows
     * added per email. Exposing the version as a prefix lets the sync
     * engine cheap-detect a format mismatch on the stored hash without
     * having to recompute it, so the modify-time skip path can bypass
     * stale rows and force a one-shot rewrite. Bump when the writer's
     * per-row op set changes.
     *
     *   v1 — original shape (RawContacts + StructuredName + Data rows).
     *        No format prefix on the stored hash; engine treats absent
     *        prefix as v1.
     *   v2 — adds the Send-via-Proton-Mail chip row per email
     *        (ADR-0021). Stored as "v2:<sha-hex>".
     *   v3 — adds birthday, anniversary, nickname and website rows
     *        (ADR-0023, 2026-09-24). Stored as "v3:<sha-hex>".
     *   v4 — writes each email's type (ADR-0023, 2026-10-15). Stored as
     *        "v4:<sha-hex>".
     *   v5 — the same fields, each written with its length and each list with
     *        its count (review 2026-12-24, L2). v4 joined values with ",", ";"
     *        and "|", so a value holding one of those could hash like another
     *        arrangement of fields: the nicknames "a,b" and "a", "b"; the
     *        street "x;y" in the city "c" and the street "x" in the city "y;c".
     *        Such an edit went unseen.
     *        Stored as "v5:<sha-hex>". The writer emits what it did, so no row
     *        is rewritten for the roll: see [matches].
     */
    const val FORMAT_PREFIX = "v5:"
    private const val V4_PREFIX = "v4:"

    fun compute(row: ContactRow): String = FORMAT_PREFIX + sha256(payload(row))

    /**
     * Whether [stored] is the hash of [row]. A hash stored as v4 is compared as v4: the roll to
     * v5 changes how the content is hashed, not the content, and a contact that did not change
     * must not be rewritten for it (a rewrite deletes what the phone holds beyond the fields
     * Proton carries). The caller stores [compute] in its place.
     */
    fun matches(stored: String?, row: ContactRow): Boolean = when {
        stored == null -> false
        stored.startsWith(V4_PREFIX) -> stored == v4(row)
        else -> stored == compute(row)
    }

    /** The hash 2.7.0 stored for [row]; for [matches] and its tests. */
    internal fun v4(row: ContactRow): String = V4_PREFIX + sha256(payloadV4(row))

    private fun sha256(payload: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }

    /** Every value with its length, every list with its count, every list item with a fixed number of values. */
    private fun payload(row: ContactRow): ByteArray {
        val sink = ByteArrayOutputStream()
        val out = DataOutputStream(sink)
        fun bytes(b: ByteArray) {
            out.writeInt(b.size)
            out.write(b)
        }
        fun text(s: String?) = bytes(s.orEmpty().toByteArray(Charsets.UTF_8))
        fun <T> list(items: List<T>, values: (T) -> List<String?>) {
            out.writeInt(items.size)
            items.forEach { values(it).forEach(::text) }
        }

        text(row.sourceId)
        text(row.displayName)
        val sn = row.structuredName
        listOf(sn?.given, sn?.family, sn?.middle, sn?.prefix, sn?.suffix).forEach(::text)
        list(row.emails) { listOf(it, row.emailType(it).name) }
        list(row.phones) { listOf(it.number, it.type.name, flag(it.isPrimary)) }
        list(row.addresses, ::addressValues)
        val org = row.organization
        listOf(org?.company, org?.department, org?.title).forEach(::text)
        list(row.notes, ::listOf)
        list(row.imAccounts) { listOf(it.handle, it.protocol.name, it.customProtocol, it.type.name) }
        list(row.groupRowIds) { listOf(it.toString()) }
        text(row.birthday)
        text(row.anniversary)
        list(row.nicknames, ::listOf)
        list(row.websites, ::listOf)
        // Photo bytes hashed bit-exactly: any change in pixels triggers a rewrite on the next sync.
        bytes(row.photo?.data ?: ByteArray(0))
        return sink.toByteArray()
    }

    private fun flag(set: Boolean) = if (set) "1" else "0"

    private fun addressValues(a: PostalAddress): List<String?> = listOf(
        a.poBox,
        a.neighborhood,
        a.street,
        a.city,
        a.region,
        a.postcode,
        a.country,
        a.type.name,
        flag(a.isPrimary)
    )

    private fun imV4(i: ImAccount): String =
        "${i.handle};${i.protocol.name};${i.customProtocol.orEmpty()};${i.type.name}"

    /** The v4 payload, kept for [matches] alone: values joined by punctuation, fields ended by a unit separator. */
    private fun payloadV4(row: ContactRow): ByteArray {
        val sn = row.structuredName
        val org = row.organization
        val fields = listOf(
            row.sourceId,
            row.displayName.orEmpty(),
            sn?.given.orEmpty(),
            sn?.family.orEmpty(),
            sn?.middle.orEmpty(),
            sn?.prefix.orEmpty(),
            sn?.suffix.orEmpty(),
            row.emails.joinToString(",") { "$it|${row.emailType(it)}" },
            row.phones.joinToString(",") { "${it.number};${it.type.name};${flag(it.isPrimary)}" },
            row.addresses.joinToString(",") { a -> addressValues(a).joinToString(";") { it.orEmpty() } },
            org?.company.orEmpty(),
            org?.department.orEmpty(),
            org?.title.orEmpty(),
            row.notes.joinToString("\n"),
            row.imAccounts.joinToString(",", transform = ::imV4),
            row.groupRowIds.joinToString(","),
            row.birthday.orEmpty(),
            row.anniversary.orEmpty(),
            row.nicknames.joinToString(","),
            row.websites.joinToString(",")
        )
        val text = fields.joinToString("") { it + "\u001F" }.toByteArray(Charsets.UTF_8)
        return text + (row.photo?.data ?: ByteArray(0))
    }
}
