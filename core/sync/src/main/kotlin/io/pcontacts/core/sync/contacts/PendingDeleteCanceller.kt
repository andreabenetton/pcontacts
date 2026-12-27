// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.sync.contacts

import io.pcontacts.core.storage.db.dao.ContactMapDao
import io.pcontacts.core.storage.db.dao.OutboxDao
import io.pcontacts.core.storage.db.entity.OutboxEntity

/**
 * Undoes a deletion the user cancelled before it reached Proton
 * (ADR-0022): the queued DELETE goes, and the contact comes back
 * locally — the tombstoned RawContact is made live again when the
 * provider still holds it (its Data rows were never touched), otherwise
 * the mapping is marked for a refetch so the next pull recreates it.
 * Returns true when the row was restored in place.
 *
 * The row comes back first (ADR-0029, rule 3): a stop after it leaves a live row with its delete
 * still queued, which the next run drops. In the other order a stop left the tombstone with
 * nothing queued, the next run queued its delete again, and an hour later the contact the user
 * had kept was deleted on Proton. [restoreTombstones] throws when the contacts cannot be
 * reached, and nothing is changed then (review 2026-12-27).
 *
 * Before anything, a large batch this deletion is part of is recorded as held at [now]
 * ([BulkDeleteGuard.hold]): the other deletions stay held when this one is gone, and when a
 * "Keep all" is stopped partway.
 */
internal suspend fun cancelPendingDelete(
    contactMapDao: ContactMapDao,
    outboxDao: OutboxDao,
    protonContactId: String,
    now: Long,
    restoreTombstones: suspend (protonContactId: String) -> Int
): Boolean {
    BulkDeleteGuard.hold(outboxDao, now)
    val restored = restoreTombstones(protonContactId)
    outboxDao.findLive(protonContactId)
        ?.takeIf { it.opType == OutboxEntity.OpType.DELETE }
        ?.let { outboxDao.deleteById(it.id) }
    if (restored == 0) contactMapDao.forceRefetch(protonContactId)
    return restored > 0
}

/**
 * Drops a change Proton refused (Settings, "Discard"). A discarded deletion keeps the contact,
 * as a cancelled one does: the tombstone, left in place, would otherwise queue the delete again
 * on the next run, and the phone and Proton would disagree for good (ADR-0017, 2026-10-01).
 * The row comes back before the failed change goes, as in [cancelPendingDelete].
 */
internal suspend fun discardQuarantinedChange(
    contactMapDao: ContactMapDao,
    outboxDao: OutboxDao,
    outboxId: Long,
    restoreTombstones: suspend (protonContactId: String) -> Int
) {
    val entry = outboxDao.listQuarantined().firstOrNull { it.id == outboxId } ?: return
    if (entry.opType == OutboxEntity.OpType.DELETE) {
        val restored = restoreTombstones(entry.protonContactId)
        if (restored == 0) contactMapDao.forceRefetch(entry.protonContactId)
    }
    outboxDao.deleteById(entry.id)
}
