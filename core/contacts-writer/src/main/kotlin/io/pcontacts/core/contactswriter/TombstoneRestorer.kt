// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.contactswriter

import android.accounts.Account
import android.content.ContentProviderClient
import android.content.ContentValues
import android.provider.ContactsContract.RawContacts

/**
 * Undoes a local deletion the user took back before it reached Proton
 * (ADR-0022): the RawContact rows still carrying the tombstone
 * (`DELETED = 1`) for the source id are made live again through the
 * sync-adapter URI (ADR-0010), with `DIRTY` cleared so the restore
 * itself is not queued as a change. Their Data rows were never
 * touched by the deletion, so the contact reappears as it was.
 * Returns how many rows were restored; zero means the provider holds
 * no tombstone for the contact, and it must be re-fetched.
 *
 * The row the mapping points at counts too while it has no source id
 * (a create recorded as far as the mapping): it is read as this
 * contact's deletion on every run, so a restore that missed it left
 * the deletion to be queued again. It gets the source id it lacked
 * (review 2026-12-27).
 */
class TombstoneRestorer(private val provider: ContentProviderClient) {

    fun restore(account: Account, sourceId: String, mappedRawContactId: Long? = null): Int {
        val uri = SyncAdapterUri.decorate(RawContacts.CONTENT_URI, account.name, account.type)
        val values = ContentValues(VALUE_COUNT).apply {
            put(RawContacts.DELETED, 0)
            put(RawContacts.DIRTY, 0)
            put(RawContacts.SOURCE_ID, sourceId)
        }
        val mappedRow = "(${RawContacts._ID} = ? AND ${RawContacts.SOURCE_ID} IS NULL)"
        return provider.update(
            uri,
            values,
            "(${RawContacts.SOURCE_ID} = ? OR $mappedRow) AND ${RawContacts.ACCOUNT_NAME} = ? AND " +
                "${RawContacts.ACCOUNT_TYPE} = ? AND ${RawContacts.DELETED} = 1",
            arrayOf(sourceId, (mappedRawContactId ?: NO_ROW).toString(), account.name, account.type)
        )
    }

    private companion object {
        const val VALUE_COUNT = 3
        const val NO_ROW = -1L
    }
}
