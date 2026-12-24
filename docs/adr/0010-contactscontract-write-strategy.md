# ADR-0010: ContactsContract write strategy — delete-and-reinsert child rows

- **Status:** Accepted (amended 2026-11-17 — an update asserts the row is still clean; a batch is bounded in bytes; 2026-11-18; 2026-12-24 — no implicit primary, the default is the user's; who calls `applyBatch`; photos decoded at a bounded size)
- **Date:** 2026-05-22
- **Deciders:** project owner
- **Related:** ADR-0004, ADR-0008

## Context

For each Proton contact we sync, we write one `RawContacts` row and many `Data` rows (one per MIMETYPE-tuple — `StructuredName`, `Email`, `Phone`, …). On update, we have two choices for keeping the local data in sync:

1. **Diff-and-patch.** Read existing `Data` rows for the `RawContact`, compute a diff against the new vCard's properties, emit `INSERT`/`UPDATE`/`DELETE` ops per row.
2. **Delete-and-reinsert.** Delete all `Data` rows under the `RawContact`, then insert the new set. Keep the `RawContacts._ID` unchanged.

Diff-and-patch is "minimal mutation" but has subtle failure modes:

- Multi-value MIMETYPEs (multiple emails, phones) require a stable ordering scheme to know which row is "the same" across syncs. The vCard property has no stable ID we can rely on.
- Partial-update bugs (forgetting to clear `IS_PRIMARY` on an old row when a new primary appears, leaving stale rows when properties are removed) are easy to introduce.
- The diff path is `O(rows × fields)` and harder to test exhaustively.

Delete-and-reinsert is `O(rows)` and trivially idempotent. Concerns:

- It mutates more bytes per update. In practice, contact updates are rare (Proton contact `ModifyTime` changes only when the user edits in Proton) and `applyBatch` batches the ops in a single transaction; the SQLite cost is negligible.
- It does not destroy local-only state held on the **`Contacts`** row (starred, ringtone, custom photo) because those are aggregated state on the parent `Contacts._ID`, not the `RawContacts._ID`. We never delete or recreate the `RawContacts` itself — only its child `Data` rows.

Independently, all writes from a SyncAdapter must use the `?caller_is_syncadapter=true` query parameter — without it, `ContactsContract` writes tombstones for "deleted" rows that re-resurrect on the next merge cycle, causing duplicates.

## Decision

**Strategy:** delete-then-reinsert child `Data` rows under a stable `RawContacts._ID`.

**Algorithm (per contact update):**

```kotlin
val ops = ArrayList<ContentProviderOperation>()

ops += newDelete(Data.CONTENT_URI.buildUpon()
        .appendQueryParameter(CALLER_IS_SYNCADAPTER, "true").build())
        .withSelection("RAW_CONTACT_ID = ?", arrayOf(rawId.toString()))
        .build()

ops += /* insert StructuredName, Email[], Phone[], … with withValueBackReference where needed */

ops += newUpdate(RawContacts.CONTENT_URI.buildUpon()
        .appendQueryParameter(CALLER_IS_SYNCADAPTER, "true").build())
        .withSelection("_ID = ?", arrayOf(rawId.toString()))
        .withValue(RawContacts.SYNC1, newModifyTime.toString())  // ModifyTime
        .withValue(RawContacts.SYNC2, newContentHash)            // sha256(canonical vcard)
        .withValue(RawContacts.SYNC3, protonUid)                 // vCard UID from SIGNED card
        .build()

contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
```

**Algorithm (per contact create):**

- `newInsert(RawContacts.CONTENT_URI)` with `ACCOUNT_NAME`, `ACCOUNT_TYPE = "com.example.protoncontacts"`, `SOURCE_ID = protonContactId`, `SYNC1/2/3`.
- Subsequent `Data` inserts use `withValueBackReference(Data.RAW_CONTACT_ID, rawIdx)`.

**Algorithm (per contact delete):**

```kotlin
ops += newDelete(RawContacts.CONTENT_URI.buildUpon()
        .appendQueryParameter(CALLER_IS_SYNCADAPTER, "true").build())
        .withSelection("SOURCE_ID = ? AND ACCOUNT_TYPE = ?",
                       arrayOf(protonId, ACCOUNT_TYPE))
        .build()
```

`CALLER_IS_SYNCADAPTER=true` is **mandatory** on every write — set it once via a helper on `Uri.Builder` and use that helper exclusively.

**Batch size:** chunk `applyBatch` calls to ≤ 450 ops to stay below the binder transaction limit.

**Aggregation:** never set `AGGREGATION_MODE = SUSPENDED` or `DISABLED` unless we have a specific reason. Let Android merge our `RawContact` with same-name/same-email local contacts — that's the desired UX (one "Contact" with multiple raw sources).

## Alternatives considered

- **Diff-and-patch.** Rejected on testability and correctness grounds.
- **Delete the entire `RawContacts` row and reinsert.** Rejected — destroys aggregated `Contacts` row state the user owns (starred, custom photo, custom ringtone).
- **Don't use `CALLER_IS_SYNCADAPTER`.** Rejected — guaranteed duplicate-row bug.

## Consequences

- Update path is single-test-case: "given old data row set X, new vCard Y, after applyBatch the data rows match Y exactly".
- Aggregator-related test surface is small. We test "Android merged our RawContact with a local one and the result is correct" once and trust the platform.
- Binder transaction limit forces chunked batches. We never `applyBatch` an unbounded list.
- All writes through one helper that enforces `CALLER_IS_SYNCADAPTER`; a detekt rule forbids direct `ContentResolver.applyBatch` calls outside `:core:contacts-writer`.

## Validation

- Idempotent-sync instrumented test: run sync twice in a row, second run produces zero `applyBatch` mutations.
- Update-shape instrumented test: write rows from vCard A, then from vCard B, query and assert the row set matches B exactly (no leftovers).
- Aggregator test: insert one local contact with the same email, run sync, assert system `Contacts` row count is 1 (aggregated) and both `RawContacts` are present underneath.
- Delete-tombstone test: delete a synced contact, run another sync, assert it doesn't reappear.

## Implementation status

Writer module shipped end-to-end:

- `SyncAdapterUri.decorate(uri, accountName, accountType)` is the single helper that decorates every write URI with `caller_is_syncadapter=true` + the account params. No other code in the repo builds a ContactsContract write URI directly.
- `RawContactDiffer` (pure-JVM) classifies Create / Update / Delete intents from `(target, existing, serverSourceIds)`.
- `ContactsContractOps.build(account, intent, baseIdx)` emits the per-intent ContentProviderOperation list. Update path is delete-then-reinsert child Data rows under a stable `RawContacts._ID` per this ADR's Decision.
- `BatchPlanner.plan(...)` chunks ops to ≤450 per batch AND re-anchors back-references when a Create intent straddles a chunk boundary (so back-ref indices stay correct after chunking).
- `BatchApplier` is the only legitimate caller of `provider.applyBatch` in the repo. Adds `deleteAllForAccount(account)` for the logout path.
- `RawContactReader` queries existing RawContacts by `ACCOUNT_TYPE` + `ACCOUNT_NAME`; cursor parser split out for MatrixCursor-backed tests.
- `LocalGroupsWriter.reconcile(account, labels)` runs the ContactsContract.Groups lifecycle (create new, delete vanished, return Map<protonLabelId, localGroupsId>).
- `PhotoDownscaler` fits inline-Photo bytes into ContactsContract's ~96KB soft cap (quality slide then dimension halving; returns null and the writer drops the photo if even 64×64 doesn't fit).

Data row coverage in `ContactRow` (and emitted by `ContactsContractOps`):

- StructuredName: DISPLAY_NAME + per-piece columns (GIVEN, FAMILY, MIDDLE, PREFIX, SUFFIX).
- Email: one row per address; position 0 marked IS_PRIMARY + IS_SUPER_PRIMARY. (Since 2026-12-24: IS_PRIMARY only; see the amendment.)
- Phone: one row per number with PhoneType enum → Phone.TYPE_* via `PhoneTypeMapper`.
- StructuredPostal: one row per address with all 7 RFC 6350 components; PostalAddressType enum → StructuredPostal.TYPE_*.
- Organization: company + department + title.
- Note: one row per note.
- Im: handle + protocol + customProtocol via `ImProtocolMapper` (named tiers → `Im.PROTOCOL_*`, unknowns fall back to PROTOCOL_CUSTOM + the original scheme as label).
- Photo: inline BLOB, downscaled if needed.
- GroupMembership: one row per resolved group row id from `LocalGroupsWriter`.

Init guard widened from "≥ 1 email" to "≥ 1 of {email, phone, address, im}" so phone-only / address-only / IM-only Proton contacts surface.

Deferred:

- The four Validation instrumented tests (idempotency, update-shape, aggregator, delete-tombstone) need an emulator pipeline. Robolectric `ContactsContractOpsTest` / `BatchPlannerTest` / `RawContactDifferTest` / `LocalGroupsWriterTest` cover structural assertions; the provider-hitting paths land with the device-validation chain.

## Amendment (2026-11-17): an update asserts the row is still clean, in the same batch

The pull checks which rows the user edited (DIRTY) before it writes, and
leaves those for the next run. A user edit landing between that check
and the batch was overwritten: the delete-and-reinsert replaced it, and
the next run found nothing to send.

Every update now starts with an assert operation on its RawContact,
`_ID = ? AND DIRTY = 0` with an expected count of 1, in the same batch as
its delete and re-inserts (the batch planner never splits an intent).
A row edited in the meantime fails the batch; nothing of it is applied,
and the pull leaves that row to the next run. `[A]` ContactsProvider
applies a batch in one transaction when no operation allows a yield, and
none of ours does.

Validation: `ContactsContractInstrumentedTest.an_update_does_not_overwrite_a_row_edited_since_it_was_checked`
passed on Android 11 (Samsung SM-A405FN), 2026-11-17; the existing update
tests show a clean row is still updated (review of 2026-11-17, F5).

## Amendment (2026-11-17, second): a batch is bounded in bytes as well as in operations

The 450-operation cap was the only bound on an `applyBatch`, but one
batch travels in a single Binder transaction, whose 1 MiB buffer the
whole process shares. Twenty contacts with a photo just under the 96 KiB
inline limit are about 80 operations and 1.7 MB: Android refused the
batch with `TransactionTooLargeException`, and the next run built the
same batch again, so the pull never got past it.

The batch planner now also closes a batch before it would exceed
128 KiB `[A]`, measuring each intent as it is parcelled. A first budget
of 384 KiB passed on the Samsung but failed on the CI emulators on
Android 8 and 13, which refused a 347 KB batch: the buffer is shared, so
the budget keeps a wide margin, and a contact with a photo near the
96 KiB inline limit travels alone. An intent is never split, so a contact's operations
and back-references stay together; one contact over the budget on its
own travels alone.

Validation: `BatchPlannerTest.contacts_with_large_photos_are_split_by_bytes_not_only_by_op_count`;
`ContactsContractInstrumentedTest.twenty_contacts_with_large_photos_are_written_in_batches_binder_can_carry`
on Android 11 (Samsung SM-A405FN), 2026-11-17: without the budget the batch
was 1,738,548 bytes and failed with `TransactionTooLargeException`; with
it, all twenty were written. On the CI emulators (Android 8, 13, 15) the
same test sets the budget above (review of 2026-11-17, F6).

## Amendment (2026-11-18): a delete removes only a row nobody edited

The assert of 2026-11-17 guards an update. A delete had no such guard:
the pull deleted a contact gone from Proton by `SOURCE_ID`, and an extra
duplicate row by `_ID`, whatever had happened to the row since the run
last looked at it. An edit made on the phone in between, a number added
while the pull was on the network, was deleted with the row and never
reached the outbox.

Both deletes now carry the condition in their own selection:
`DIRTY = 0 OR DELETED = 1`. The check and the delete are one statement
in the provider, so there is no window between them. A row the user
edited is left where it is and the caller reads it back; a tombstone is
the user's own deletion, dirty by nature, and is still removed. No batch
fails because of it: other deletes in the same batch go through.

Validation: `DeleteEditedRowInstrumentedTest` on Android 11 (Samsung
SM-A405FN), 2026-11-18, the user's edit made through a second
connection to the provider: without the condition the edited contact
and the edited duplicate were deleted; with it both stay, a clean row is
deleted by `SOURCE_ID` and by `_ID`, and a dirty tombstone is removed
either way (review of 2026-11-18, R2). `[A]` on other providers until
the CI emulators (Android 8, 13, 15) run the same test.

## Amendment (2026-11-18, second): one contact too large does not stop the others

The second amendment of 2026-11-17 let a contact over the byte budget
travel alone. Alone was not enough: when Binder refused that batch, the
failure ended the whole apply and no later batch was written, on every
run. A contact with more operations than a batch may hold was worse: it
failed the plan before anything was written.

Such a contact is now set apart:

- one with more than 450 operations is in no batch;
- one over the byte budget is alone in its batch, and when Binder
  refuses that batch (`TransactionTooLargeException`) the apply goes on
  with the next;
- both are named in the result, so the caller records them as not
  written.

A batch within the budget that Binder refuses is different: the buffer
is shared and was full. That still fails the run and is tried again.

Validation: `BatchPlannerTest` (a contact with too many operations set
apart, only the contact over the budget marked so);
`OversizedContactInstrumentedTest` on Android 11 (Samsung SM-A405FN),
2026-11-18: a contact with a 2 MB note between two others is left out
and the two are written. `[U]` Whether Proton accepts a contact that
large is not known; none has been seen (review of 2026-11-18).

## Amendment (2026-12-24): no implicit primary, and the default is the user's

Found in the review of 2026-12-24, two effects of how rows were flagged:

- The first phone and the first address were written `IS_PRIMARY` when Proton marked none
  (`PREF`). Read back, that flag is indistinguishable from the user's own choice, so the next
  edit of the contact sent `PREF=1` to Proton for a value nobody had preferred.
- Every primary row was also written `IS_SUPER_PRIMARY`, the default of the *aggregated* contact.
  The provider keeps one default per kind across all raw contacts of a person, so each rewrite of
  our row took the default from a row of another account, where the user had set it.

Decision:

- A phone or address is `IS_PRIMARY` only when Proton's card marks it `PREF=1`. With none
  marked, none is written primary. Emails keep position 0 as primary: the email list is
  already put in Proton's own order, primary first (`EmailPageReducer`, `[V]` there).
- `IS_SUPER_PRIMARY` is never written. Like starred and ringtone (§Decision), the default is
  state the user owns on the aggregated contact.

Consequences: a default the user set on *our* row is not asserted again by a later rewrite of
that contact (delete-and-reinsert drops it); Android then asks which number to use. That is the
safer of the two failures. Rows written before this change keep their flags until their contact
is next rewritten.

Validation: `ContactsContractOpsTest` (none marked, none primary; the marked one is primary; no
row carries `IS_SUPER_PRIMARY`). The provider's handling of the default across accounts is
`[A]`, recalled from AOSP `ContactsProvider2`, not tested on a device.

## Amendment (2026-12-24, second): who calls `applyBatch`, and photos are decoded at a bounded size

**Four callers, one module, no static check yet.** §Consequences says a detekt rule forbids
`applyBatch` outside `:core:contacts-writer`, and §Implementation that `BatchApplier` is its
only caller. Neither is so. `applyBatch` is called by `BatchApplier` (the sync's writes) and by
`LinkedFieldsWriter`, `LinkedContactCreator` (ADR-0023) and `OrphanContactMover` (ADR-0026),
all inside `:core:contacts-writer`; nothing outside the module calls it. The rule that would
fail the build on a call elsewhere has not been written; it is owed, as the SharedPreferences
rule of ADR-0009 was until this day.

**Photos are decoded at a bounded size.** `PhotoDownscaler` reads a photo's dimensions first
and decodes it at no more than 2048 px on its longer side; one that still does not fit in
memory is dropped and the contact is written without it. A small file that declares a bitmap of
gigabytes can no longer end the sync.
