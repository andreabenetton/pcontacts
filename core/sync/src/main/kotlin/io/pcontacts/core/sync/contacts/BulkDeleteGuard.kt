// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.sync.contacts

import io.pcontacts.core.storage.db.dao.OutboxDao
import io.pcontacts.core.storage.db.entity.OutboxEntity

/**
 * The hold on a large batch of deletions (ADR-0017, 2026-12-24). A deletion made on the phone
 * waits an hour and is then sent to Proton, where it cannot be undone. That hour is only a
 * safety net for someone who opens the app in time: a contacts app that cleans up, a mistaken
 * "select all", or any app with write access to the contacts could empty the Proton address
 * book with nobody asked. So when more than [LIMIT] deletions are due at once, none of them is
 * sent until the user confirms it in the app.
 *
 * The hold is recorded on each deletion ([OutboxEntity.HELD_DELETE]) and an approval names the
 * deletions it covers (ADR-0017, 2026-12-27). Counted again on every run, a batch of eleven
 * stopped being one when a single deletion was cancelled, and the other ten went out unasked;
 * approved by "everything queued up to now", an approval covered deletions still in their grace
 * hour, which the user had not been asked about (review 2026-12-27).
 */
object BulkDeleteGuard {

    /** More deletions than this, due at the same time, wait for a confirmation. */
    const val LIMIT = 10

    /**
     * The outbox rows among [entries] that are held at [now]. A deletion once held stays held.
     * Besides, the deletions past their grace period are all held when, held ones included,
     * there are more than [LIMIT]; a "Delete anyway" from a conflict dialog is one of them.
     * Not counted: the delete of a contact that never reached Proton, which is no deletion on
     * Proton, and a deletion the user approved in a held batch.
     */
    fun held(entries: List<OutboxEntity>, now: Long): List<OutboxEntity> {
        val due = entries.filter { entry ->
            val onProton = !entry.protonContactId.startsWith(LOCAL_ID_PREFIX)
            val pastGrace = entry.createdAt + ContactWriteEngine.GRACE_PERIOD_MS <= now
            val approved = entry.payloadHash == OutboxEntity.APPROVED_DELETE
            entry.opType == OutboxEntity.OpType.DELETE && onProton && pastGrace && !approved
        }
        return if (due.size > LIMIT) due else due.filter { it.payloadHash == OutboxEntity.HELD_DELETE }
    }

    /** [held] over the queued deletions, with the hold recorded on every row it newly covers. */
    suspend fun hold(outboxDao: OutboxDao, now: Long): List<OutboxEntity> {
        val held = held(outboxDao.listPendingDeletes(), now)
        val unmarked = held.filter { it.payloadHash != OutboxEntity.HELD_DELETE }.map { it.id }
        if (unmarked.isNotEmpty()) outboxDao.holdDeletes(unmarked)
        return held
    }

    /**
     * "Delete on Proton" for the held deletions the user was shown, by outbox row. The hold is
     * recorded first, so a row shown as held is one; a deletion that is not held, or not among
     * [outboxIds], is not approved.
     */
    suspend fun approve(outboxDao: OutboxDao, outboxIds: List<Long>, now: Long) {
        hold(outboxDao, now)
        outboxDao.approveHeldDeletes(outboxIds)
    }
}
