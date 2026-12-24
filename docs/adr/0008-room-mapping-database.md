# ADR-0008: Local mapping store — Room for ProtonID ↔ RawContactID

- **Status:** Accepted (amended 2026-11-17 — "not signed" is recorded apart from "failed verification"; 2026-12-24 — the sealed merge base, and who reads the database; the content hash writes each value with its length)
- **Date:** 2026-05-22
- **Deciders:** project owner
- **Related:** ADR-0006, ADR-0007, ADR-0009

## Context

The sync engine must answer, on every run:

1. "Which Proton contacts are new since last sync?" — diff `ContactMetadata.ID` against what we've seen.
2. "Which Proton contacts have changed?" — diff `ModifyTime` per ID.
3. "Which Proton contacts were deleted server-side?" — IDs we know about that no longer appear in the listing.
4. "Did the decrypted content actually change?" — `ModifyTime` can bump for reasons that don't change visible data; we re-write `RawContacts` only when the content hash differs.
5. "Which `RawContacts._ID` corresponds to a given Proton contact ID?" — for batched updates without re-querying by `SOURCE_ID` each time.

We cannot keep this state in `ContactsContract` alone because:

- `SOURCE_ID` works for ProtonID, but reading `SYNC1/2/3` columns at scale requires a query per row.
- Storing a content hash and a `ModifyTime` in the contacts provider is fragile (the user could clear contact data and break us).
- We need a place to track sync metadata (last full sync timestamp, last incremental sync timestamp, last known server total) that is not part of any individual contact row.

A separate, app-owned local DB resolves these. The store must not hold decrypted content (ADR-0007) — only IDs, timestamps, and hashes.

## Decision

Use **Room** (`androidx.room:room-runtime`, `room-ktx`, `room-compiler`) as the local DB, in module `:core:storage`.

Schema (initial):

```kotlin
@Entity(
    tableName = "contact_map",
    indices = [Index("android_raw_contact_id"), Index("proton_uid")]
)
data class ContactMap(
    @PrimaryKey val proton_contact_id: String,
    val proton_uid: String?,                 // vCard UID from SIGNED card
    val android_raw_contact_id: Long,        // RawContacts._ID after insert
    val modify_time: Long,                   // ContactMetadata.ModifyTime, seconds since epoch
    val content_hash: String,                // SHA-256 hex of canonical decrypted vCard
    val is_verified: Boolean,                // false if any Card failed signature verification
    val deleted: Boolean,                    // tombstone for two-step deletion
    val sync_status: Int,                    // 0=clean, 1=pending_pull, 2=pending_push, 3=conflict, 4=error
    val last_error: String?,                 // redacted (class name + opcode only)
    val last_synced_at: Long                 // wall clock
)

@Entity(tableName = "group_map")
data class GroupMap(
    @PrimaryKey val proton_label_id: String,
    val android_group_id: Long,
    val name: String,
    val modify_time: Long
)

@Entity(tableName = "sync_state")
data class SyncState(
    @PrimaryKey val account_name: String,
    val last_full_sync_at: Long,
    val last_incremental_sync_at: Long,
    val last_known_total: Int
)
```

**Encryption-at-rest:** Room DB file is **not** encrypted in MVP. It contains only IDs, hashes, and timestamps — no contact content, no tokens. Re-evaluate (SQLCipher) if a future schema holds anything sensitive.

**Migrations:** every schema change ships an explicit `Migration` object. `MigrationTestHelper`-driven tests load v(N) → migrate → assert v(N+1) shape.

**Backup:** `android:allowBackup="false"` (ADR-0009) means this DB is never included in auto-backup either.

## Alternatives considered

- **No local DB; query `ContactsContract` for everything.** Rejected — slow at scale, fragile to user clearing contacts, no place to record sync state.
- **DataStore (Proto or Preferences) for the mapping.** Rejected — wrong shape for thousands of rows with multiple lookups.
- **Use `RawContacts.SYNC1/2/3/4` as the canonical store.** Considered. We will use these columns redundantly so the system can reconstruct after a Room wipe, but Room is the authoritative source.
- **SQLCipher from day one.** Rejected — adds binary blob (anti-feature pressure on F-Droid), build complexity, and key management for data that isn't sensitive (no decrypted content, no tokens).

## Consequences

- `:core:storage` owns the DAO surface; `:core:sync` calls it. Other modules never touch the DB directly.
- A clean reinstall produces an empty mapping store; first sync after reinstall is a full sync. That's acceptable.
- If the user clears app data, Room is wiped but the `RawContacts` may remain. Our next sync queries by `ACCOUNT_TYPE` and `SOURCE_ID` to rebuild the mapping before applying any changes. This recovery path is explicitly tested.
- Migration tests are mandatory for every schema PR.

## Validation

- Schema v1 round-trip test: insert, read, update, delete.
- Migration test scaffold present from day one (even if there's only v1).
- After a clean reinstall, the first sync produces correct counts (queried directly via `ContentResolver` and compared to server).
- "Clear app data" scenario: simulate by wiping Room only, then run sync, assert reconciliation with existing `RawContacts`.

## Implementation status

Schema v1 is shipped:

- Entities live at `core/storage/src/main/kotlin/io/pcontacts/core/storage/db/entity/` — `ContactMapEntity`, `GroupMapEntity`, `SyncStateEntity`. `ContactMapEntity.Status` int-constants companion keeps the sync_status column enum-free for migration safety.
- DAOs at `core/storage/src/main/kotlin/io/pcontacts/core/storage/db/dao/` — `ContactMapDao`, `GroupMapDao`, `SyncStateDao`. `ContactMapDao` covers the hot-path lookups (`findByProtonId`, `findByRawContactId`, `findByProtonUid`, `listLive`, `markDeleted`, `deleteByProtonId`).
- `PcontactsDatabase` + `DatabaseFactory` at `core/storage/src/main/kotlin/io/pcontacts/core/storage/db/`. Schema JSON exported to `core/storage/schemas/io.pcontacts.core.storage.db.PcontactsDatabase/1.json` — input for the `MigrationTestHelper`-driven test when v2 ships.
- Robolectric `PcontactsDatabaseTest` covers: upsert/replace, both secondary-index lookups, soft-delete tombstones, hard delete, multi-entity round-trips.
- Engine consumption: `ContactDetailSyncEngine` queries `listLive()` + per-row `contentHash` for the two-tier sync skip (modifyTime then content_hash); `EmailSyncHash` covers every writer-visible field so any contact change invalidates the cached hash. Logout drives `deleteAll()` on contact_map + per-account `delete(accountName)` on sync_state.

## Amendment (2026-11-17): "not signed" is recorded apart from "failed verification"

`contact_map` gains `is_signed` (schema v8). A contact whose Proton copy
has no SIGNED or ENCRYPTED_AND_SIGNED card — only cleartext and unsigned
encrypted cards — is stored with `is_signed = 0` and `is_verified = 0`;
before, it was stored as verified. `is_verified = 1` now means signed and
every signed card verified `[V]` (WebClients `decrypt.ts` needs at least
one signed card; Proton Core Android keeps NotSigned apart from Success
and Failure).

- The unverified count and list (`countUnverified`, `listUnverified`) are
  the rows with `is_signed = 1 AND is_verified = 0`: a failed signature.
- `countUnsigned` / `listUnsigned` are the rows with `is_signed = 0`.
- `MIGRATION_7_8` adds the column with default 1 and sets every
  `modify_time` to 0, so the next pull fetches each contact once and
  records its real state. The content hashes stay, so no contact is
  rewritten on the phone.

Validation: `MigrationTest.migrate_7_to_8_starts_signed_and_refetches_every_contact_once`,
`PcontactsDatabaseTest.an_unsigned_contact_is_counted_as_not_signed_and_not_as_unverified`
(review of 2026-11-17, F7).

## Amendment (2026-12-24): the sealed merge base, and who reads the database

**The store holds one sealed column.** §Decision says the store holds "only IDs, timestamps,
and hashes". Since 2.0.0 `contact_map.last_known_server_payload` also holds the merge base of
each contact, sealed under the Keystore key (ADR-0018; ADR-0007, second amendment of this day).
No decrypted content is stored in the clear. The `proton_adjustment` table holds a contact id
and the kind of an adjustment, never a value.

**`:app` reads through the DAOs.** §Implementation says other modules never touch the database
directly. The settings host in `:app` reads counts and lists through the DAOs of
`:core:storage` (the unverified and unsigned lists, the import status). Writes still go through
`:core:sync`.

## Amendment (2026-12-24, second): the content hash writes each value with its length

`content_hash` (format v4) joined a contact's values with `,`, `;` and `|` before hashing. A value
holding one of those could hash like another arrangement of fields — the nicknames `a,b` and `a`,
`b`; the street `x;y` in the city `c` and the street `x` in the city `y;c` — and an edit from one
to the other was not seen as a change, on the phone or from Proton (second review of 2.7.0,
2026-12-24).

- Format v5 writes every value with its length, every list with its count. Stored as
  `v5:<sha-hex>`.
- The roll rewrites no contact. A stored v4 hash is compared as v4 (`EmailSyncHash.matches`), and
  where it matches the v5 hash takes its place. The first pull after the upgrade therefore fetches
  every contact once and writes to the Contacts provider only those that changed. A rewrite
  deletes what the phone holds beyond the fields Proton carries, which is why the earlier rolls'
  "write every contact once" was not repeated for a change of encoding alone.
