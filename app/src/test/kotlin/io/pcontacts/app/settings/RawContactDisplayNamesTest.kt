// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.app.settings

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.ContactsContract
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class RawContactDisplayNamesTest {

    private lateinit var provider: NamesProvider
    private val resolver get() = ApplicationProvider.getApplicationContext<Context>().contentResolver

    @Before fun setUp() {
        provider = Robolectric.buildContentProvider(NamesProvider::class.java)
            .create(ContactsContract.AUTHORITY)
            .get()
    }

    @Test fun a_long_list_is_asked_for_in_queries_an_older_sqlite_takes() {
        // SQLite before 3.32 (Android 11 and older) takes at most 999 bound values in one
        // statement; 2500 ids went out in one query and the provider threw (review 2026-12-24).
        val ids = (1L..2_500L).toList()

        val names = resolver.displayNamesOfRawContacts(ids)

        assertEquals(ids.associateWith { "name-$it" }, names)
        assertTrue("one query bound ${provider.boundPerQuery.max()} ids", provider.boundPerQuery.max() <= 999)
    }

    @Test fun a_row_the_provider_no_longer_has_gets_no_name() {
        provider.missing += 2L

        assertEquals(mapOf(1L to "name-1", 3L to "name-3"), resolver.displayNamesOfRawContacts(listOf(1L, 2L, 3L)))
    }

    @Test fun no_ids_ask_nothing() {
        assertTrue(resolver.displayNamesOfRawContacts(emptyList()).isEmpty())
        assertTrue(provider.boundPerQuery.isEmpty())
    }
}

/** Names every raw contact id it is asked for, and records how many ids each query bound. */
class NamesProvider : ContentProvider() {
    val boundPerQuery = ArrayList<Int>()
    val missing = HashSet<Long>()

    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null

    override fun query(uri: Uri, p: Array<String>?, selection: String?, args: Array<String>?, o: String?): Cursor {
        val ids = args.orEmpty().map { it.toLong() }
        boundPerQuery += ids.size
        val columns = arrayOf(ContactsContract.RawContacts._ID, ContactsContract.RawContacts.DISPLAY_NAME_PRIMARY)
        val cursor = MatrixCursor(columns)
        ids.filterNot { it in missing }.forEach { cursor.addRow(arrayOf<Any>(it, "name-$it")) }
        return cursor
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<String>?): Int = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?): Int = 0
}
