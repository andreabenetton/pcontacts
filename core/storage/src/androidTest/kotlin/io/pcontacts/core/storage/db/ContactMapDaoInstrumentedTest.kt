// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.storage.db

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.pcontacts.core.storage.db.entity.ContactMapEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs against the SQLite of the device. Before 3.32 (Android 11 and
 * older) it takes at most 999 bound values in one statement, which the
 * SQLite of the unit tests does not reproduce.
 */
@RunWith(AndroidJUnit4::class)
class ContactMapDaoInstrumentedTest {

    private val db = DatabaseFactory.createInMemory(ApplicationProvider.getApplicationContext<Context>())

    @After fun tearDown() {
        db.close()
    }

    @Test fun delete_by_proton_ids_takes_more_ids_than_one_statement_binds() = runBlocking {
        // A pull that removed this many contacts threw here, and so did every pull after it
        // (review 2026-12-24).
        val dao = db.contactMapDao()
        val gone = (1..2_500).map { "ct-$it" }
        dao.upsertAll(gone.mapIndexed { index, id -> mapping(id, index.toLong()) })
        dao.upsert(mapping("kept", 9_999L))

        dao.deleteByProtonIds(gone)

        assertEquals(listOf("kept"), dao.listLive().map { it.protonContactId })
    }

    private fun mapping(id: String, rawId: Long) = ContactMapEntity(
        protonContactId = id,
        protonUid = null,
        androidRawContactId = rawId,
        modifyTime = 1_700_000_000L,
        contentHash = "hash-$id",
        isVerified = true,
        deleted = false,
        syncStatus = ContactMapEntity.Status.CLEAN,
        lastError = null,
        lastSyncedAt = 1_700_000_000L
    )
}
