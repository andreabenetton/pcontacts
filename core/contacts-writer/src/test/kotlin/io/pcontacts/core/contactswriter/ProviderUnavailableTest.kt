// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.contactswriter

import android.accounts.Account
import android.content.ContentProvider
import android.content.ContentProviderClient
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.ContactsContract
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A query the Contacts provider answers with no cursor is a failure, never "no rows" (ADR-0029,
 * rule 7). Read as empty it said: the address book is empty, nothing changed on the phone, the
 * contact is in no group, the move loses nothing (review 2026-12-24, M4).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class ProviderUnavailableTest {

    private val account = Account("me@proton.me", "io.pcontacts.account")
    private lateinit var provider: ContentProviderClient

    @Before fun setUp() {
        Robolectric.buildContentProvider(NoCursorProvider::class.java).create(ContactsContract.AUTHORITY)
        val resolver = ApplicationProvider.getApplicationContext<Context>().contentResolver
        provider = resolver.acquireContentProviderClient(ContactsContract.AUTHORITY)!!
    }

    private fun unavailable(read: () -> Unit) {
        assertThrows(ContactsProviderUnavailableException::class.java) { read() }
    }

    @Test fun the_rows_of_the_account_are_not_read_as_none() {
        unavailable { RawContactReader(provider).readExistingState(account) }
    }

    @Test fun the_changes_made_on_the_phone_are_not_read_as_none() {
        unavailable { DirtyContactReader(provider).readDirty(account) }
    }

    @Test fun a_contacts_details_and_groups_are_not_read_as_none() {
        unavailable { RawContactDataReader(provider).read(rawContactId = 1L, sourceId = "c1") }
        unavailable { RawContactDataReader(provider).readGroupRowIds(rawContactId = 1L) }
    }

    @Test fun the_groups_of_the_account_are_not_read_as_none() {
        unavailable { LocalGroupsWriter(provider).labelIdsByRowId(account) }
        unavailable { LocalGroupsWriter(provider).deletedLabelIds(account) }
        unavailable { LocalGroupsWriter(provider).reconcile(account, listOf(ProtonLabel("l1", "Family"))) }
    }

    @Test fun a_move_is_not_told_that_it_loses_nothing() {
        unavailable { OrphanContactMover(provider).uncarried(rawContactId = 1L) }
    }

    @Test fun the_import_list_and_a_contacts_candidates_are_not_read_as_none() {
        unavailable { LinkedContactsScanner(provider).scan(account) }
        unavailable { LinkedContactsReader(provider).read(account, contactId = 1L) }
    }
}

/** A provider that answers every query with no cursor. */
class NoCursorProvider : ContentProvider() {
    override fun onCreate() = true

    override fun query(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?) = 0
}
