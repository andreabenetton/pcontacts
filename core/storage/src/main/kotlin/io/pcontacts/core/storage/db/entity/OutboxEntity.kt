// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.storage.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Persistent outbox for outbound contact mutations (ADR-0017 §5B, as
 * amended). There is exactly **one live (non-quarantined) row per
 * `proton_contact_id`**: `OutboxDao.enqueue` coalesces every new
 * change into the existing row instead of appending, so two edits
 * between pushes never become two requests and two CREATEs for the
 * same local contact cannot race.
 *
 * Rows are quarantined (not retried) after a permanent failure (4xx
 * except 429). Transient failures (5xx, 429, IOException) increment
 * [attempts] and push [nextAttemptAt] forward with exponential backoff.
 *
 * The outbox stores no decrypted contact content (ADR-0007).
 * [payloadHash] is the hash of the local row at the time it was last
 * enqueued: the dedup key at enqueue time and the optimistic token when
 * a push completes (the row is removed only if it still carries the
 * hash that was pushed). It is `""` for DELETE and FORCE_UPDATE, whose
 * content is not compared, except that a DELETE carries what the user
 * was asked about it: [CONFIRMED_DELETE] after a conflict dialog
 * (ADR-0029), [HELD_DELETE] while it waits as part of a large batch, and
 * [APPROVED_DELETE] once the user approved that batch (ADR-0017).
 *
 * [createUid] is the vCard UID a CREATE row was inserted with: a random
 * `urn:uuid:` minted for that one create and kept through coalescing, so a
 * create Proton committed but the phone never acknowledged is recognised on
 * the next run instead of being sent again (ADR-0017, 2026-10-14). NULL on
 * every other row, and on CREATE rows queued before schema v5.
 */
@Entity(
    tableName = "outbox",
    indices = [
        Index("proton_contact_id"),
        Index("next_attempt_at")
    ]
)
data class OutboxEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "proton_contact_id") val protonContactId: String,
    @ColumnInfo(name = "op_type") val opType: Int,
    @ColumnInfo(name = "payload_hash") val payloadHash: String,
    @ColumnInfo(name = "attempts") val attempts: Int = 0,
    @ColumnInfo(name = "last_error") val lastError: String? = null,
    @ColumnInfo(name = "next_attempt_at") val nextAttemptAt: Long = 0L,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "quarantined") val quarantined: Boolean = false,
    @ColumnInfo(name = "create_uid", defaultValue = "NULL") val createUid: String? = null
) {
    object OpType {
        const val CREATE = 0
        const val UPDATE = 1
        const val DELETE = 2

        /** The user chose "use phone version" for a conflict: push local as-is, no merge. */
        const val FORCE_UPDATE = 3
    }

    companion object {
        /**
         * The [payloadHash] of a DELETE the user confirmed after being asked: it goes even when
         * Proton's copy cannot be compared with anything, which an unconfirmed one may not.
         */
        const val CONFIRMED_DELETE = "confirmed"

        /**
         * The [payloadHash] of a DELETE held back as part of a batch too large to send unasked.
         * It stays held, however few are left, until the user approves it or keeps the contact:
         * counted again on every run, a batch stopped being one as soon as one of its
         * deletions was cancelled, and the rest went out unasked (review 2026-12-27).
         */
        const val HELD_DELETE = "held"

        /** The [payloadHash] of a held DELETE the user approved: it is sent, after the usual check. */
        const val APPROVED_DELETE = "approved"
    }
}
