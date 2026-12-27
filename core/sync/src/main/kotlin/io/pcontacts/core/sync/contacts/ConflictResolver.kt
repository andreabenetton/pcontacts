// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.sync.contacts

import io.pcontacts.core.storage.db.dao.ContactMapDao
import io.pcontacts.core.storage.db.dao.OutboxDao
import io.pcontacts.core.storage.db.entity.ContactMapEntity
import io.pcontacts.core.storage.db.entity.OutboxEntity

/**
 * The mapping's `lastError` when the contact was deleted on Proton while the phone still
 * owned a change to it: the pull keeps the row and the user decides (ADR-0017 §3C).
 */
const val SERVER_DELETED_CONFLICT = "conflict: deleted on Proton"

/**
 * The mapping's `lastError` when a synced contact's row vanished on a provider with a recycle
 * bin: likely the user's deletion, possibly an external purge, so the user decides (ADR-0022,
 * 2026-09-24 amendment).
 */
const val LOCAL_REMOVED_CONFLICT = "conflict: removed on this phone"

/**
 * The mapping's `lastError` when the push of a local deletion found the contact changed on
 * Proton since the merge base: the delete was held back and the user decides (ADR-0017,
 * 2026-10-01 amendment).
 */
const val SERVER_EDITED_CONFLICT = "conflict: edited on Proton after it was deleted here"

/**
 * The mapping's `lastError` when the push of a local deletion could not tell whether the
 * contact changed on Proton: no merge base, one that cannot be opened, or a Proton copy that
 * cannot be read. Unknown is not "unchanged": the delete is held back and the user decides
 * (ADR-0029, ADR-0017 2026-12-24 amendment).
 */
const val UNCHECKED_DELETE_CONFLICT = "conflict: deleted here, Proton's copy could not be checked"

/** A deletion made on this phone and held back for the user's decision, for either reason. */
fun isHeldDeleteConflict(lastError: String?): Boolean =
    lastError == SERVER_EDITED_CONFLICT || lastError == UNCHECKED_DELETE_CONFLICT

/** Why [UNVERIFIED_CONFLICT] was set, as the push's conflict reason. */
internal const val UNVERIFIED_REASON = "Proton's copy failed its signature check"

/**
 * The mapping's `lastError` when a change would re-sign a Proton copy whose signature failed:
 * the push is held and the user decides. "Use phone version" sends it signed with the user's
 * key; "Use Proton version" drops the change (review 2026-11-17, F3; ADR-0017 amendment).
 */
const val UNVERIFIED_CONFLICT = "conflict: $UNVERIFIED_REASON"

/**
 * Settles a conflict the user decided (ADR-0017 §3C). "Use phone
 * version" queues a FORCE_UPDATE — the next push sends the local row
 * as-is, without a merge, and re-captures the base from it; when the
 * Proton copy is gone it queues a CREATE instead, so the phone's version
 * becomes a new Proton contact. "Use Proton version" drops whatever is
 * still queued or quarantined for the contact and makes the next pull
 * rewrite the local row from the server (or, when the Proton copy is
 * gone, delete it). For a contact removed on this phone, the phone's
 * version is the removal: it queues a DELETE (with its grace period);
 * the Proton version puts the contact back through a refetch. A contact
 * edited on Proton after it was deleted here is the same choice: delete
 * anyway queues the DELETE again, already past its grace (the user just
 * confirmed it), Proton's version drops it (the host restores the tombstone).
 *
 * Every step runs inside [inTransaction], the database's own: a resolution takes up to five
 * writes across two tables, and one stopped half way (the app killed between them) left a
 * contact with its mapping deleted and nothing queued (review 2026-12-24).
 */
internal suspend fun resolveConflict(
    contactMapDao: ContactMapDao,
    outboxDao: OutboxDao,
    protonContactId: String,
    useLocal: Boolean,
    now: Long,
    inTransaction: suspend (suspend () -> Unit) -> Unit
) = inTransaction {
    val mapping = contactMapDao.findByProtonId(protonContactId)
    val serverDeleted = mapping?.lastError == SERVER_DELETED_CONFLICT
    val heldDelete = isHeldDeleteConflict(mapping?.lastError)
    val localRemoved = mapping?.lastError == LOCAL_REMOVED_CONFLICT || heldDelete
    // "Delete anyway" is a confirmed deletion that already had its grace hour: it goes on the next run.
    val deleteQueuedAt = if (heldDelete) now - ContactWriteEngine.GRACE_PERIOD_MS else now
    contactMapDao.resolveConflict(protonContactId)
    when {
        useLocal && serverDeleted -> {
            val localId = LOCAL_ID_PREFIX + mapping.androidRawContactId
            outboxDao.deleteByContact(protonContactId)
            contactMapDao.deleteByProtonId(protonContactId)
            contactMapDao.upsert(
                mapping.copy(
                    protonContactId = localId,
                    protonUid = null,
                    modifyTime = 0L,
                    contentHash = "",
                    syncStatus = ContactMapEntity.Status.CLEAN,
                    lastError = null,
                    lastKnownServerPayloadHash = null,
                    lastKnownServerPayload = null
                )
            )
            outboxDao.enqueue(localId, OutboxEntity.OpType.CREATE, "", now)
        }
        // The user was asked and chose to delete: the mark lets it go where nothing can be compared.
        useLocal && localRemoved -> outboxDao.enqueue(
            protonContactId,
            OutboxEntity.OpType.DELETE,
            OutboxEntity.CONFIRMED_DELETE,
            deleteQueuedAt
        )
        useLocal -> outboxDao.enqueue(protonContactId, OutboxEntity.OpType.FORCE_UPDATE, "", now)
        else -> {
            outboxDao.deleteByContact(protonContactId)
            contactMapDao.forceRefetch(protonContactId)
        }
    }
}

/**
 * The user's answer to a conflict row, with the phone's side of it. "Keep Proton's version" of a
 * contact deleted on this phone brings its row back before the answer is recorded (ADR-0029,
 * rule 3). Recorded first, the answer removed the question that held the deletion back: a stop
 * before the row was restored, or a provider that could not be reached, left the tombstone, the
 * next run queued its delete again, and that delete found Proton's copy equal to the base the
 * conflict had saved and went out (review 2026-12-27). [restoreTombstones] throws when the
 * contacts cannot be reached: the question then stays open, to be answered again. A stop after
 * the restore leaves a live row with the question open, which the next pull drops.
 */
internal suspend fun answerConflict(
    contactMapDao: ContactMapDao,
    outboxDao: OutboxDao,
    protonContactId: String,
    useLocal: Boolean,
    now: Long,
    restoreTombstones: suspend (protonContactId: String) -> Int,
    inTransaction: suspend (suspend () -> Unit) -> Unit
) {
    val keepsDeleted = !useLocal && isHeldDeleteConflict(contactMapDao.findByProtonId(protonContactId)?.lastError)
    if (keepsDeleted) restoreTombstones(protonContactId)
    resolveConflict(contactMapDao, outboxDao, protonContactId, useLocal, now, inTransaction)
}
