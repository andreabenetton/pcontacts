// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.storage.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import io.pcontacts.core.storage.db.entity.ContactMapEntity

/**
 * Hot-path queries for the sync engine. `upsert` uses REPLACE so a
 * full-sync rewrite never has to do "delete + insert" two-step. Soft
 * delete (`markDeleted`) keeps a tombstone row so a second sync run
 * doesn't reinstate a server-deleted contact.
 */
// Each query is a separate Room-generated SQL hook; collapsing into fewer
// methods loses type-safe parameters.
@Dao
@Suppress("TooManyFunctions")
interface ContactMapDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: ContactMapEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entries: List<ContactMapEntity>)

    @Query("SELECT * FROM contact_map WHERE proton_contact_id = :id")
    suspend fun findByProtonId(id: String): ContactMapEntity?

    @Query("SELECT * FROM contact_map WHERE android_raw_contact_id = :rawId")
    suspend fun findByRawContactId(rawId: Long): ContactMapEntity?

    @Query("SELECT * FROM contact_map WHERE proton_uid = :uid LIMIT 1")
    suspend fun findByProtonUid(uid: String): ContactMapEntity?

    @Query("SELECT proton_contact_id FROM contact_map WHERE deleted = 0")
    suspend fun listLiveProtonIds(): List<String>

    @Query("SELECT * FROM contact_map WHERE deleted = 0")
    suspend fun listLive(): List<ContactMapEntity>

    @Query("UPDATE contact_map SET deleted = 1 WHERE proton_contact_id = :id")
    suspend fun markDeleted(id: String)

    @Query("DELETE FROM contact_map WHERE proton_contact_id = :id")
    suspend fun deleteByProtonId(id: String)

    @Query("SELECT COUNT(*) FROM contact_map WHERE deleted = 0")
    suspend fun countLive(): Int

    /** Signed on Proton and failed verification; an unsigned contact is not counted here. */
    @Query("SELECT COUNT(*) FROM contact_map WHERE deleted = 0 AND is_signed = 1 AND is_verified = 0")
    suspend fun countUnverified(): Int

    @Query("SELECT * FROM contact_map WHERE deleted = 0 AND is_signed = 1 AND is_verified = 0")
    suspend fun listUnverified(): List<ContactMapEntity>

    /** Proton's copy carries no signed card at all (review 2026-11-17, F7). */
    @Query("SELECT COUNT(*) FROM contact_map WHERE deleted = 0 AND is_signed = 0")
    suspend fun countUnsigned(): Int

    @Query("SELECT * FROM contact_map WHERE deleted = 0 AND is_signed = 0")
    suspend fun listUnsigned(): List<ContactMapEntity>

    @Query("SELECT MAX(last_synced_at) FROM contact_map WHERE deleted = 0")
    suspend fun maxLastSyncedAt(): Long?

    @Query("SELECT * FROM contact_map WHERE sync_status = 3 AND deleted = 0")
    suspend fun listConflicts(): List<ContactMapEntity>

    @Query("UPDATE contact_map SET sync_status = 0, last_error = NULL WHERE proton_contact_id = :id")
    suspend fun resolveConflict(id: String)

    // ---- Push-path updates (ADR-0017 amendment). These touch single columns on purpose:
    // an `upsert` (REPLACE) after `setMergeBase` would overwrite the sealed base with
    // whatever the in-memory entity carries.

    @Query("UPDATE contact_map SET last_known_server_payload = :sealed WHERE proton_contact_id = :id")
    suspend fun setMergeBase(id: String, sealed: ByteArray?)

    @Query("SELECT last_known_server_payload FROM contact_map WHERE proton_contact_id = :id")
    suspend fun mergeBase(id: String): ByteArray?

    @Query("UPDATE contact_map SET server_label_ids = :labelIds WHERE proton_contact_id = :id")
    suspend fun setServerLabelIds(id: String, labelIds: String?)

    @Query(
        "UPDATE contact_map SET sync_status = 0, last_error = NULL, last_synced_at = :now " +
            "WHERE proton_contact_id = :id"
    )
    suspend fun markClean(id: String, now: Long)

    @Query("UPDATE contact_map SET sync_status = 3, last_error = :error WHERE proton_contact_id = :id")
    suspend fun markConflict(id: String, error: String)

    /**
     * Proton's copy is signed and failed verification: recorded by the push that found it, so the
     * user's decision is asked once (review 2026-11-17, F3). One column pair, like the other
     * push-path updates, so the sealed merge base is never rewritten.
     */
    @Query("UPDATE contact_map SET is_signed = 1, is_verified = 0 WHERE proton_contact_id = :id")
    suspend fun markSignatureFailed(id: String)

    /** Makes the next pull treat the contact as changed on the server, so it rewrites the local row. */
    @Query("UPDATE contact_map SET modify_time = 0, content_hash = '' WHERE proton_contact_id = :id")
    suspend fun forceRefetch(id: String)

    /**
     * Drops mappings whose contact exists neither on the server nor in the provider (ADR-0022).
     * Any number of ids, all or none: SQLite before 3.32, which Android 11 and older ship, takes
     * at most 999 bound values in one statement, and a longer list failed every pull that met it
     * (review 2026-12-24).
     */
    @Transaction
    suspend fun deleteByProtonIds(ids: List<String>) {
        ids.chunked(IDS_PER_STATEMENT).forEach { deleteUpToOneStatementOfProtonIds(it) }
    }

    /** One statement of [deleteByProtonIds], which is the one to call. */
    @Query("DELETE FROM contact_map WHERE proton_contact_id IN (:ids)")
    suspend fun deleteUpToOneStatementOfProtonIds(ids: List<String>)

    @Query("DELETE FROM contact_map")
    suspend fun deleteAll()
}

// Below the 999 bound values SQLite took in one statement before 3.32.
private const val IDS_PER_STATEMENT = 900
