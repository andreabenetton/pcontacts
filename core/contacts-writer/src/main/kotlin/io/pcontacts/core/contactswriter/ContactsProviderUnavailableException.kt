// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.contactswriter

import android.content.ContentProviderClient
import android.database.Cursor
import android.net.Uri
import android.os.RemoteException

/**
 * The Contacts provider answered a query with no cursor. That is not an empty result (ADR-0029,
 * rule 7): read as "no rows", it told the sync that the address book was empty, that a contact
 * was in no group, or that a move would lose nothing (review 2026-12-24). A [RemoteException],
 * like the one a provider that died throws: the provider gave no answer.
 */
class ContactsProviderUnavailableException : RemoteException("the Contacts provider returned no cursor")

/** [ContentProviderClient.query], with "no cursor" as a failure instead of a null to mistake for no rows. */
internal fun ContentProviderClient.queryOrThrow(
    uri: Uri,
    projection: Array<String>?,
    selection: String?,
    selectionArgs: Array<String>?
): Cursor = query(uri, projection, selection, selectionArgs, null) ?: throw ContactsProviderUnavailableException()
