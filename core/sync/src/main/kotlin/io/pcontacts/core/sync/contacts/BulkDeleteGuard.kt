// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.sync.contacts

import io.pcontacts.core.storage.db.entity.OutboxEntity

/**
 * The hold on a large batch of deletions (ADR-0017, 2026-12-24). A deletion made on the phone
 * waits an hour and is then sent to Proton, where it cannot be undone. That hour is only a
 * safety net for someone who opens the app in time: a contacts app that cleans up, a mistaken
 * "select all", or any app with write access to the contacts could empty the Proton address
 * book with nobody asked. So when more than [LIMIT] deletions are due at once, none of them is
 * sent until the user confirms it in the app. A deletion queued up to the last confirmation
 * counts as confirmed.
 */
object BulkDeleteGuard {

    /** More deletions than this, due at the same time, wait for a confirmation. */
    const val LIMIT = 10

    /**
     * The outbox rows among [entries] that are held: the deletions past their grace period at
     * [now] and queued after [approvedAt], when there are more than [LIMIT] of them. The delete
     * of a contact that never reached Proton is no deletion on Proton and is left out.
     */
    fun held(entries: List<OutboxEntity>, now: Long, approvedAt: Long): List<OutboxEntity> {
        val due = entries.filter { entry ->
            val onProton = !entry.protonContactId.startsWith(LOCAL_ID_PREFIX)
            val pastGrace = entry.createdAt + ContactWriteEngine.GRACE_PERIOD_MS <= now
            entry.opType == OutboxEntity.OpType.DELETE && onProton && pastGrace && entry.createdAt > approvedAt
        }
        return if (due.size > LIMIT) due else emptyList()
    }
}
