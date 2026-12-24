// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.contactswriter

import android.accounts.Account
import android.content.ContentProviderClient
import android.content.ContentValues
import android.database.Cursor
import android.provider.ContactsContract.Groups

/**
 * Owns the lifecycle of `ContactsContract.Groups` rows under our
 * account. Plan §6 + §8 — Proton's `LabelID`s map to local Group
 * rows whose `_ID` the sync engine then writes into
 * `GroupMembership` Data rows on each contact.
 *
 * Single-direction reconciler:
 *   - For every Proton label not yet present locally, INSERT a
 *     Groups row (SOURCE_ID = Proton label id, TITLE = Proton
 *     label name).
 *   - For every label whose local TITLE is not Proton's name, set
 *     it: a label renamed on Proton, or a group renamed on the
 *     phone, which is not written back (ADR-0027).
 *   - For every existing Groups row whose SOURCE_ID isn't in the
 *     server's set, DELETE it (Proton-deleted labels disappear
 *     locally too).
 *   - Returns a fresh Map<protonLabelId, localGroupRowId> the
 *     engine uses to translate per-contact `ContactMetadataDto.labelIds`
 *     to `ContactRow.groupRowIds`.
 *
 * Every URI passes through SyncAdapterUri.decorate so deletes
 * don't leave tombstones (same rule as the RawContacts side per
 * ADR-0010).
 *
 * A group deleted on the phone is not a deletion on Proton (ADR-0027):
 * the provider keeps its row as a tombstone (`DELETED = 1`) and drops
 * its memberships. Such a row is no group: it is left out of every
 * map here and [reconcile] makes the group anew beside it. The
 * tombstone stays until the caller has written the memberships again
 * and calls [purgeDeleted]; until then its label is in no map the
 * push reads.
 */
class LocalGroupsWriter(private val provider: ContentProviderClient) {

    /**
     * Reconciles the local Groups rows for `account` against the
     * server's `labels`. Returns the post-reconcile map of
     * `proton label id → local Groups._ID` for the engine to look up.
     */
    fun reconcile(account: Account, labels: List<ProtonLabel>): Map<String, Long> {
        val existing = readExistingMap(account)
        val titles = readTitles(account)

        // INSERT: labels the server has that we don't. UPDATE: a name that is not Proton's.
        for (label in labels) {
            val rowId = existing[label.id]
            if (rowId != null) {
                if (titles[rowId] != label.name) setTitle(account, rowId, label.name)
                continue
            }
            val values = ContentValues().apply {
                put(Groups.ACCOUNT_NAME, account.name)
                put(Groups.ACCOUNT_TYPE, account.type)
                put(Groups.SOURCE_ID, label.id)
                put(Groups.TITLE, label.name)
                put(Groups.GROUP_VISIBLE, 1)
                put(Groups.SHOULD_SYNC, 1)
            }
            val uri = SyncAdapterUri.decorate(Groups.CONTENT_URI, account.name, account.type)
            provider.insert(uri, values)
        }

        // DELETE: rows whose SOURCE_ID is no longer in the server's set, tombstones included.
        val serverIds = labels.mapTo(HashSet(labels.size)) { it.id }
        for (sourceId in existing.keys + deletedLabelIds(account)) {
            if (sourceId !in serverIds) {
                val uri = SyncAdapterUri.decorate(Groups.CONTENT_URI, account.name, account.type)
                provider.delete(
                    uri,
                    "${Groups.SOURCE_ID} = ? AND ${Groups.ACCOUNT_NAME} = ? AND ${Groups.ACCOUNT_TYPE} = ?",
                    arrayOf(sourceId, account.name, account.type)
                )
            }
        }

        // Re-read for the post-reconcile snapshot.
        return readExistingMap(account)
    }

    /**
     * The Proton label IDs of the account's groups that were deleted on the phone and are still
     * there as tombstones. The provider dropped their members' memberships with them, so the
     * caller writes those again before it calls [purgeDeleted] (review 2026-12-24).
     */
    fun deletedLabelIds(account: Account): Set<String> {
        val labelIds = HashSet<String>()
        val args = arrayOf(account.type, account.name)
        provider.query(Groups.CONTENT_URI, arrayOf(Groups.SOURCE_ID), DELETED_OF_ACCOUNT, args, null)?.use { cursor ->
            while (cursor.moveToNext()) cursor.getString(0)?.let(labelIds::add)
        }
        return labelIds
    }

    /** Removes the tombstones of the account's groups that were deleted on the phone. */
    fun purgeDeleted(account: Account) {
        val uri = SyncAdapterUri.decorate(Groups.CONTENT_URI, account.name, account.type)
        provider.delete(uri, DELETED_OF_ACCOUNT, arrayOf(account.type, account.name))
    }

    /**
     * `Groups._ID → Proton label ID` for the account's groups, so the push can name the
     * groups a phone contact is in (ADR-0027). Groups created on the phone have no label
     * ID and are absent. So is a label with a tombstone, even when [reconcile] has made its
     * group anew: until the tombstone is purged, not every member has its membership back,
     * and a membership that is missing must not read as one the user removed.
     */
    fun labelIdsByRowId(account: Account): Map<Long, String> {
        val deleted = deletedLabelIds(account)
        return readExistingMap(account).filterKeys { it !in deleted }
            .entries.associate { (labelId, rowId) -> rowId to labelId }
    }

    private fun readExistingMap(account: Account): Map<String, Long> {
        val cursor: Cursor? = provider.query(
            Groups.CONTENT_URI,
            arrayOf(Groups._ID, Groups.SOURCE_ID),
            LIVE_OF_ACCOUNT,
            arrayOf(account.type, account.name),
            null
        )
        return cursor?.use(::parseExisting) ?: emptyMap()
    }

    /** `Groups._ID → TITLE` of the account's live groups. */
    private fun readTitles(account: Account): Map<Long, String?> {
        val projection = arrayOf(Groups._ID, Groups.TITLE)
        val args = arrayOf(account.type, account.name)
        val titles = HashMap<Long, String?>()
        provider.query(Groups.CONTENT_URI, projection, LIVE_OF_ACCOUNT, args, null)?.use { cursor ->
            while (cursor.moveToNext()) titles[cursor.getLong(0)] = cursor.getString(1)
        }
        return titles
    }

    private fun setTitle(account: Account, rowId: Long, title: String) {
        val uri = SyncAdapterUri.decorate(Groups.CONTENT_URI, account.name, account.type)
        val values = ContentValues().apply { put(Groups.TITLE, title) }
        provider.update(uri, values, "${Groups._ID} = ?", arrayOf(rowId.toString()))
    }

    companion object {
        private const val OF_ACCOUNT = "${Groups.ACCOUNT_TYPE} = ? AND ${Groups.ACCOUNT_NAME} = ?"
        private const val LIVE_OF_ACCOUNT = "$OF_ACCOUNT AND ${Groups.DELETED} = 0"
        private const val DELETED_OF_ACCOUNT = "$OF_ACCOUNT AND ${Groups.DELETED} = 1"

        /** Pure parser — exposed for tests that synthesize a MatrixCursor. */
        fun parseExisting(cursor: Cursor): Map<String, Long> {
            if (cursor.count == 0) return emptyMap()
            val idIdx = cursor.getColumnIndexOrThrow(Groups._ID)
            val sourceIdx = cursor.getColumnIndexOrThrow(Groups.SOURCE_ID)
            val out = HashMap<String, Long>(cursor.count)
            while (cursor.moveToNext()) {
                val sourceId = cursor.getString(sourceIdx) ?: continue
                out[sourceId] = cursor.getLong(idIdx)
            }
            return out
        }
    }
}

/**
 * Caller-supplied per-label record. Keeps :core:contacts-writer
 * independent of :core:proton-api by not depending on
 * `ProtonLabelsApi.LabelDto`; the engine adapts.
 */
data class ProtonLabel(val id: String, val name: String)
