// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.contactswriter

import android.accounts.Account
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.provider.ContactsContract
import android.provider.ContactsContract.Groups
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class LocalGroupsWriterTest {

    private val account = Account("me@proton.me", "io.pcontacts.account")
    private lateinit var groups: GroupsTableProvider
    private lateinit var writer: LocalGroupsWriter

    @Before fun setUp() {
        groups = Robolectric.buildContentProvider(GroupsTableProvider::class.java).create(ContactsContract.AUTHORITY).get()
        val resolver = ApplicationProvider.getApplicationContext<Context>().contentResolver
        writer = LocalGroupsWriter(resolver.acquireContentProviderClient(ContactsContract.AUTHORITY)!!)
    }

    @Test fun a_label_renamed_on_proton_is_renamed_on_the_phone_in_the_same_row() {
        // Review 2026-12-24: only new labels were written, so a rename never arrived.
        val before = writer.reconcile(account, listOf(ProtonLabel("l1", "Family"), ProtonLabel("l2", "Work")))

        val after = writer.reconcile(account, listOf(ProtonLabel("l1", "Relatives"), ProtonLabel("l2", "Work")))

        assertEquals(before, after)
        assertEquals(mapOf("l1" to "Relatives", "l2" to "Work"), groups.liveTitlesBySourceId())
    }

    @Test fun a_group_deleted_on_the_phone_is_made_anew_and_its_label_is_unknown_until_the_purge() {
        // Review 2026-12-24: the tombstone the provider keeps passed for the group, so it never
        // came back, and its members, whose memberships the provider had dropped, read as
        // members who had left: they were unlabelled on Proton.
        val labels = listOf(ProtonLabel("l1", "Family"), ProtonLabel("l2", "Work"))
        val before = writer.reconcile(account, labels)
        groups.deleteAsTheContactsAppDoes(before.getValue("l1"))

        assertEquals(setOf("l1"), writer.deletedLabelIds(account))
        assertEquals(mapOf(before.getValue("l2") to "l2"), writer.labelIdsByRowId(account))

        val after = writer.reconcile(account, labels)

        assertNotEquals("a new row, not the tombstone", before.getValue("l1"), after.getValue("l1"))
        assertEquals(before.getValue("l2"), after.getValue("l2"))
        assertEquals(mapOf("l1" to "Family", "l2" to "Work"), groups.liveTitlesBySourceId())
        assertEquals("still unknown to the push", mapOf(after.getValue("l2") to "l2"), writer.labelIdsByRowId(account))

        writer.purgeDeleted(account)

        assertFalse("the tombstone is gone", groups.hasTombstone())
        assertTrue(writer.deletedLabelIds(account).isEmpty())
        assertEquals(after.entries.associate { (label, id) -> id to label }, writer.labelIdsByRowId(account))
        assertEquals("the purge leaves the new group", after, writer.reconcile(account, labels))
    }

    @Test fun a_group_deleted_on_the_phone_whose_label_proton_dropped_too_just_goes() {
        val before = writer.reconcile(account, listOf(ProtonLabel("l1", "Family")))
        groups.deleteAsTheContactsAppDoes(before.getValue("l1"))

        assertTrue(writer.reconcile(account, emptyList()).isEmpty())

        assertFalse(groups.hasTombstone())
        assertTrue(writer.deletedLabelIds(account).isEmpty())
    }

    @Test fun purge_leaves_the_groups_of_other_accounts_alone() {
        val other = Account("other@example.com", "com.example")
        val theirs = writer.reconcile(other, listOf(ProtonLabel("x1", "Theirs"))).getValue("x1")
        groups.deleteAsTheContactsAppDoes(theirs)

        assertTrue(writer.deletedLabelIds(account).isEmpty())
        writer.purgeDeleted(account)

        assertTrue(groups.hasTombstone())
    }

    @Test fun parseExisting_returns_empty_for_empty_cursor() {
        val cursor = MatrixCursor(arrayOf(Groups._ID, Groups.SOURCE_ID))
        assertTrue(LocalGroupsWriter.parseExisting(cursor).isEmpty())
    }

    @Test fun parseExisting_round_trips_source_id_to_row_id() {
        val cursor = MatrixCursor(arrayOf(Groups._ID, Groups.SOURCE_ID)).apply {
            addRow(arrayOf<Any>(100L, "label-1"))
            addRow(arrayOf<Any>(200L, "label-2"))
        }
        assertEquals(
            mapOf("label-1" to 100L, "label-2" to 200L),
            LocalGroupsWriter.parseExisting(cursor)
        )
    }

    @Test fun parseExisting_skips_rows_with_null_source_id() {
        val cursor = MatrixCursor(arrayOf(Groups._ID, Groups.SOURCE_ID)).apply {
            addRow(arrayOf<Any?>(100L, "label-1"))
            addRow(arrayOf<Any?>(150L, null))
            addRow(arrayOf<Any?>(200L, "label-2"))
        }
        assertEquals(
            mapOf("label-1" to 100L, "label-2" to 200L),
            LocalGroupsWriter.parseExisting(cursor)
        )
    }
}

/** `ContactsContract.Groups` as a real table, so the writer's selections are run, not imitated. */
class GroupsTableProvider : ContentProvider() {
    private val db = SQLiteDatabase.create(null).apply {
        execSQL(
            "CREATE TABLE groups (_id INTEGER PRIMARY KEY AUTOINCREMENT, account_name TEXT, account_type TEXT, " +
                "sourceid TEXT, title TEXT, deleted INTEGER NOT NULL DEFAULT 0, group_visible INTEGER, should_sync INTEGER)"
        )
    }

    /** A delete that is not a sync adapter's leaves the row as a tombstone. */
    fun deleteAsTheContactsAppDoes(rowId: Long) = db.execSQL("UPDATE groups SET deleted = 1 WHERE _id = $rowId")

    fun hasTombstone(): Boolean = db.rawQuery("SELECT 1 FROM groups WHERE deleted = 1", null).use { it.count > 0 }

    fun liveTitlesBySourceId(): Map<String, String> =
        db.rawQuery("SELECT sourceid, title FROM groups WHERE deleted = 0", null).use { cursor ->
            generateSequence { if (cursor.moveToNext()) cursor.getString(0) to cursor.getString(1) else null }.toMap()
        }

    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null

    override fun query(uri: Uri, p: Array<String>?, selection: String?, args: Array<String>?, o: String?): Cursor =
        db.query("groups", p, selection, args, null, null, null)

    override fun insert(uri: Uri, values: ContentValues?): Uri =
        Uri.withAppendedPath(uri, db.insertOrThrow("groups", null, values).toString())

    override fun delete(uri: Uri, s: String?, a: Array<String>?): Int = db.delete("groups", s, a)
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?): Int = db.update("groups", v, s, a)
}
