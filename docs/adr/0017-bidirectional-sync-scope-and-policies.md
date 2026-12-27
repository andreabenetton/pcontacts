<!--
  SPDX-License-Identifier: GPL-3.0-only
  SPDX-FileCopyrightText: 2026 pcontacts contributors
-->

# ADR-0017: Bidirectional sync — scope and policies

- **Status:** Accepted (amended 2026-09-22 three times, 2026-10-01, 2026-10-07, 2026-10-14 twice, 2026-10-15 three times, 2026-11-17, 2026-11-18 four times, 2026-12-24 six times, 2026-12-27 twice — see *Amendments* at the end)
- **Date:** 2026-05-24
- **Deciders:** project owner
- **Related:** ADR-0006 (MVP read-only), ADR-0007 (client-side decrypt), ADR-0008 (Room mapping), ADR-0009 (secrets storage), ADR-0010 (ContactsContract write strategy), ADR-0014 (modulus pinning), ADR-0018 (at-rest protection of the merge base)

## Context

ADR-0006 scoped the MVP to read-only sync. Phase 9 of the roadmap
adds write-back: local edits, creates, and deletes on Android push
to Proton's server. Bidirectional sync introduces seven problems the
read path does not have:

1. **Change detection** — the system Contacts UI does not notify the
   sync adapter when a user edits a row; edits must be discovered.
2. **Encryption on write** — every outgoing change must be encrypted
   and signed under the user's PGP key (the inverse of the existing
   decrypt-and-verify path).
3. **Card-type preservation** — Proton splits a contact across up to
   four card types (`CLEAR_TEXT` / `SIGNED` / `ENCRYPTED` /
   `ENCRYPTED_AND_SIGNED`). Round-tripping requires deciding which
   fields land in which card. `[V]` The web client enforces routing
   rules; see `packages/shared/lib/contacts/encrypt.ts` in
   ProtonMail/WebClients.
4. **Conflict resolution** — a user can edit on phone and on the
   Proton web client between syncs; someone must win, with privacy
   and data-loss consequences.
5. **Concurrency and ordering** — two devices syncing at once, or a
   sync interrupted mid-batch, must not corrupt either side.
6. **Failure recovery** — a failed upload of contact #47 must not
   poison contacts #48–#200.
7. **Delete safety** — once a delete is pushed to Proton, it is
   gone; there is no server-side Trash.

This ADR locks in the policy for each problem. Choices are numbered
to match the analysis document that preceded this ADR.

## Decision

### 1. Change detection — hybrid DIRTY + hash (Choice 1C)

Use Android's `RawContacts.DIRTY` and `RawContacts.DELETED` flags
as the fast filter to identify changed contacts. For each dirty
contact, compare a content hash of the current `Data` rows against
`contact_map.content_hash` to produce the minimal change set. Store
the Proton `ModifyTime` high-watermark in `SyncState` as today.

This is the pattern DAVx5 uses. It composes with the existing
two-tier skip (`ModifyTime` then `content_hash`) on the read path
and degrades gracefully: if the DIRTY flag is unreliable on an OEM
device, a full hash-diff fallback for that account is possible
without a data-model change.

**Schema consequence:** `contact_map` must store
`last_known_server_payload_hash` (or a snapshot of the last-pushed
state) to support three-way merge. This is a Room migration.

### 2. Card encryption topology — simple layout initially, preserve on edit later (Choice 2B → 2C)

**Initially (phase 9):** every field except `FN` goes into one
`ENCRYPTED_AND_SIGNED` card; `FN` lives in a `SIGNED` card. This
is always valid — Proton's data model accepts arbitrary card splits
— but when the user views a phone-edited contact on the web, the
card layout will differ from what the web client would have
produced.

**Promotion path (documented, not scheduled):** Choice 2C —
preserve the original card topology on edit by fetching the current
server cards, decrypting them, applying the user's diff
field-by-field preserving which card each field came from, and
re-encrypting. For brand-new contacts created on the phone, fall
back to the 2B layout. This requires storing field provenance
(either in `contact_map` or by re-fetching server cards before each
push).

Choice 2A (mirror the web client's field-to-card routing rules
exactly) is rejected. It requires bug-for-bug parity with a
TypeScript codebase that changes without notice, and ADR-0006's
rationale for a read-only MVP applies equally: tracking upstream
WebClients continuously is beyond the project's maintenance budget.

**Crypto-side obligation:** `:core:crypto`'s `OpenPgpService` needs
new operations: `signDetached(plaintext, key) → signature` and
`encryptThenSign(plaintext, encryptKey, signKey) → armored`.
BouncyCastle supports both. The signing key is the same as the
decryption key (Proton stores them as one), so no new key-management
problem arises, but the unlocked-key lifetime now extends from "one
sync run" to "one sync run plus every subsequent push attempt."
This is a threat-model amendment (update `docs/THREAT_MODEL.md`).

### 3. Conflict resolution — per-field merge with user escalation (Choice 3B + 3C)

Default policy: three-way merge at the field level. Diff
`server-current` vs. `last-known-server-state` vs. `local-current`.
If server changed `TEL` and local changed `EMAIL`, both changes
survive. If both changed the same field, escalate to the user
(Choice 3C): record the conflict in `sync_state`, surface a
notification, present a "use phone version / use Proton version"
choice.

Choice 3A (last-write-wins by `ModifyTime`) is rejected — silent
data loss is unacceptable in a privacy-focused product where users
spread edits across devices.

Choice 3D (local-always-wins quiet period) is interesting but too
quirky to ship without user education; defer as a future option.

**Schema consequence:** three-way merge requires the actual
last-known server state, not just a hash. `contact_map` grows a
`last_known_server_payload` column (or a normalised snapshot table).

### 4. Transport — independent pushes with bounded parallelism (Choice 4A)

Push each contact independently via
`PUT /contacts/v4/contacts/{id}` `[V]` (updates) or
`POST /contacts/v4/contacts` `[V]` (creates). Use a
`coroutineScope` with a `Semaphore(4)` for bounded parallelism.

Choice 4B (bulk endpoint) is deferred pending research into
partial-failure semantics of Proton's bulk-create endpoint.

Choice 4C (push-then-poll confirmation) is over-engineering with no
evidence that Proton's API has non-idempotent failure modes.

### 5. Failure handling — persistent outbox (Choice 5B)

Add an `outbox` table in Room. Every detected local change appends
a row (`proton_contact_id`, `op_type`, `payload_hash`, `attempts`,
`last_error`, `next_attempt_at`). The push engine drains the outbox:
on success, removes the row; on transient failure (5xx, 429,
network), increments `attempts` and schedules the next try with
exponential backoff; on permanent failure (4xx excluding 429),
marks the row as quarantined and surfaces a notification.

The `:feature:settings` UI gains a visible outbox indicator
("3 changes pending sync, last attempt failed: rate limited") and
a per-contact retry / discard action.

**Race condition (re-edit while pending):** when push of entry #1
succeeds, compare the just-pushed `payload_hash` against the current
`RawContact` hash. If they differ, the contact is dirty again and a
new outbox entry is created. If the DIRTY flag was already set, the
next sync picks it up. No special handling needed.

Choice 5A (no persistent queue, rely on DIRTY flag alone) is
rejected — it provides no retry granularity and no visibility into
permanent failures.

Choice 5C (idempotency keys) is deferred until evidence demands it;
Proton's `PUT` endpoints appear naturally idempotent (same body →
same end state) `[A]`.

### 6. Delete safety — soft-delete with 1-hour grace (Choice 6A)

When the user deletes a contact locally, the outbox entry is created
with `op_type = DELETE` but is not pushed for 1 hour. During the
grace period:

- If the user re-creates a contact with the same `SOURCE_ID` (or
  restores from backup), the queued delete is cancelled.
- The `:feature:settings` UI shows "N contacts will be removed from
  Proton in M minutes" with a per-contact cancel action.

After the grace period expires, the next sync run pushes the delete
via `PUT /contacts/v4/contacts/delete` `[V]` (bulk-delete endpoint).

Choice 6B (confirm-on-delete notification) is rejected — friction
on every delete trains users to auto-confirm, defeating the
protection.

Choice 6C (immediate push) is rejected — no safety net for
accidental bulk-deletion. For a privacy app where users may
deliberately delete sensitive contacts, the 1-hour grace is a
reasonable middle ground.

### 7. Architecture — separate write engine (Choice 7B)

Introduce `ContactWriteEngine` in `:core:sync` as a peer to the
existing `ContactDetailSyncEngine`. `ProtonSyncAdapter.onPerformSync`
calls `ContactWriteEngine.push(account)` first, then
`ContactDetailSyncEngine.sync(account)`. Push-before-pull ensures
the subsequent pull sees the just-pushed `ModifyTime` updates.

Choice 7A (extend existing engines) is rejected — the read engine
is already at detekt's complexity threshold (audit finding M2), and
doubling its responsibility makes that worse.

Choice 7C (unified bidirectional engine) is rejected — it discards
tested code and eliminates the useful capability of read-only sync
as a distinct mode.

### 8. Scope — contacts first, groups later (Choice 8A)

Phase 9 covers contacts only. Group management stays read-only
(Proton-web-only for creates/renames/deletes). Phase 9.5, scoped
separately, adds bidirectional group sync via `ProtonLabelsApi`
write methods.

A user who renames a group locally will see the rename revert on
the next sync. The `:feature:settings` UI surfaces a warning:
"Group changes don't sync to Proton — edit groups on the web for
now."

## Alternatives considered

Each choice section above documents the rejected alternatives
inline. The major structural alternatives were:

- **Last-write-wins (3A):** rejected for silent data loss.
- **Mirror web client card topology exactly (2A):** rejected for
  unsustainable maintenance burden.
- **Extend existing read engine (7A):** rejected for complexity.
- **No persistent outbox (5A):** rejected for lack of failure
  visibility and retry granularity.
- **Immediate delete push (6C):** rejected for lack of safety net.

## Consequences

### What this makes easier

- Each policy is independently testable: the outbox, the three-way
  merger, the card serializer, and the delete grace timer are
  separate units with clear inputs and outputs.
- The read engine is untouched; read-only sync remains a working,
  tested capability.
- The 2B card topology eliminates the need to port the web client's
  field-routing rules, significantly reducing the initial scope.

### What this makes harder

- The Room schema grows substantially (outbox table,
  `last_known_server_payload` in `contact_map`). Each migration
  needs a `MigrationTestHelper` test.
- The unlocked signing-key lifetime extends beyond a single sync
  run, requiring a threat-model update.
- The 1-hour delete grace creates a window where the local UI and
  the Proton web client show different states. This must be
  documented and surfaced in the Settings UI.
- Three-way field-level merge is non-trivial to implement correctly
  and to test exhaustively (especially for multi-value properties
  like `TEL` and `EMAIL`).

### New obligations

- **`:core:crypto`** — `signDetached` and `encryptThenSign`
  operations. Captured-vector tests required (ADR-0013).
- **`:core:proton-api`** — `PUT /contacts/v4/contacts/{id}`,
  `POST /contacts/v4/contacts`,
  `PUT /contacts/v4/contacts/delete` Retrofit methods. New DTOs.
- **`:core:proton-contacts`** — `ContactSerializer` (inverse of
  `ContactDecrypter`): `DecryptedContact → List<ContactCardDto>`.
  Card-topology decision (2B) lives here.
- **`:core:contacts-writer`** — reader that produces outgoing
  `ContactRow`s from `RawContacts WHERE dirty=1`.
- **`:core:storage`** — Room migration for outbox table and expanded
  `contact_map`. `MigrationTestHelper` tests required.
- **`:core:sync`** — `ContactWriteEngine` plus its `WriteReport`.
- **`:app`** — `ProtonSyncAdapter.onPerformSync` calls both engines.
  `syncadapter.xml` flips `supportsUploading="true"`.
- **`:feature:settings`** — outbox indicator, pending-delete
  cancellation, conflict-resolution UI.
- **`docs/THREAT_MODEL.md`** — signing-key lifetime amendment.

## Validation

- **Round-trip property test:** any `DecryptedContact` that passes
  through `serialize → encrypt → decrypt → merge` equals the
  original. Use kotest-property.
- **Three-way merge unit tests:** given `(server-current,
  last-known, local-current)`, produce the expected merged result.
  Cover both disjoint-field and same-field conflicts.
- **Outbox unit tests:** exercise the queue against fake API
  failures (429, 5xx, network `IOException`). Validate retry
  scheduling and quarantine.
- **DIRTY flag instrumented test:** mutate a row outside
  `caller_is_syncadapter=true`, observe `DIRTY=1`; clear it via the
  sync URI, observe `DIRTY=0`.
- **Live round-trip test:** extend `LiveProtonLoginTest` — create a
  contact, verify it appears in the next pull, edit it, verify the
  edit lands, delete it, verify it's gone. Gated on
  `PCONTACTS_LIVE_TEST`.
- **Card topology:** on the 2C promotion, verify round-trip fidelity
  by comparing pre-edit and post-edit card layouts fetched from the
  server.

## Amendment (2026-09-22): persisted encrypted merge base; one live outbox row per contact

An external review of v2.0.0 found that the shipped implementation
did not satisfy §3 and §5 above. This amendment restates both as
hard requirements; it only strengthens the decision.

### Merge base (§1, §3)

- The three-way merge input `last-known-server-state` **is
  persisted** as `contact_map.last_known_server_payload`: the
  row-canonical field set the merger compares (names, emails,
  phones, addresses, organization, notes, IM accounts — never the
  photo), serialised as versioned JSON and **sealed under the
  Keystore AEAD KEK (`pcontacts.kekv1`) before the row is written**
  (ADR-0018). It is opened only on the heap during a push.
- A hash is not a merge base. `last_known_server_payload_hash` is
  no longer written; the column is kept only because SQLite on
  API 26 cannot drop it.
- The base is captured after every applied pull (the server state
  we just wrote locally) and after every acknowledged push (the
  payload Proton accepted `[A]`; the next pull re-captures the real
  state).
- **A missing or unreadable base never degrades the merge.** The
  engine must not substitute an empty contact, must not fall back
  to local-wins, and must not push. It marks the mapping
  `CONFLICT` with the reason (`no merge base`, `server state
  unavailable`), removes the outbox row, and lets the user resolve
  it through the existing conflict UI. A failed server fetch is a
  transport failure (backoff or quarantine), not a merge input.
- Base, server and local must pass through the same
  `ContactRow` projection before they are compared, so a field the
  projection cannot represent never reads as a change.
- Resolving a conflict is a real operation: "use phone version"
  enqueues a `FORCE_UPDATE` (push local as-is, then re-capture the
  base); "use Proton version" drops the live outbox row and forces
  the next pull to rewrite the local row.

### Outbox (§5)

- The outbox holds **exactly one live (non-quarantined) row per
  logical contact**. Enqueueing coalesces in place, atomically:
  `DELETE` over an unpushed `CREATE` drops the row (Proton never saw
  the contact); `DELETE` over anything else turns the row into a
  `DELETE` and restarts the grace period; any edit over a pending
  `DELETE` cancels the delete; an edit over a pending `CREATE` stays
  a `CREATE` with the new hash; the same operation with the same
  hash leaves the row (and its backoff) untouched; anything else
  replaces the hash and resets the attempt counter.
- `payload_hash` is the hash of the local row at the time it was
  last enqueued. It is a dedup key at enqueue time and an
  optimistic-concurrency token when the push completes: the row is
  removed only if it still carries the hash that was pushed;
  otherwise it stays live with the newer hash (this is the §5 race
  rule, now implemented by re-reading the row after the push).
- The push engine never drains two rows for the same contact in
  one run; rows are grouped per contact and only groups run in
  parallel.
- The v2→v3 migration collapses pre-existing duplicate live rows to
  the newest one.

## Amendment (2026-09-22, second review): write-back patches the fetched cards; photo and address identity

A second review found that the §2 "initial" layout (Choice 2B) was
still used for every update, so an unrelated local edit rebuilt both
cards from the Android projection and erased every vCard property or
parameter the projection cannot hold (CATEGORIES, BDAY, URL,
NICKNAME, KEY / `x-pm-*`, EMAIL TYPE/PREF, unknown properties). It
also found that the photo was not a merge input at all. This
amendment promotes the §2 "promotion path" (Choice 2C) to a
requirement and adds two identity rules. Nothing below permits less
than before.

### Card topology on update (§2) — Choice 2C is required

- An update never rebuilds cards from scratch. The push fetches the
  contact's current cards, decrypts them, and applies a **field-level
  change set** — the difference between the canonical server state
  and the merge result, per owned property (`FN`, `N`, `EMAIL`,
  `TEL`, `ADR`, `ORG`, first `TITLE`, `NOTE`, `IMPP`, `PHOTO`) — onto
  the decrypted cards. Every property the app does not own is written
  back untouched, in the card it came from, with its parameters and
  group. Removing an owned property also removes its group-mates
  (`itemN.KEY`, `itemN.X-PM-*`), so no later property inherits them.
- Cards keep the types they had. `UID` is never rebuilt on update.
- A property new to the contact goes where Proton's own client puts
  it: `[V]` WebClients `packages/shared/lib/contacts/constants.ts` —
  `FN`, `UID`, `EMAIL` and the key fields in the SIGNED card,
  `CATEGORIES` in the CLEAR_TEXT card, everything else
  ENCRYPTED_AND_SIGNED. An `EMAIL` found in an encrypted card
  (written by earlier pcontacts versions) is moved to the signed card
  on the next update. `[A]` the server derives `ContactEmails` from
  the signed card; validated live on the test account.
- Choice 2B (build from scratch) remains only for **creates**, and a
  created contact also places `EMAIL` in the signed card.
- "Use phone version" (`FORCE_UPDATE`) is a change set too: local
  versus the current server state, applied onto the fetched cards.

### Photo identity (§3)

The photo is a merge input. Because ContactsProvider re-encodes
inline photos, the base records two hashes: the server photo's bytes
and the local photo's bytes as read back after they were written.
The server side changed when the server photo hash differs from the
base; the local side changed when the current local bytes differ
from the recorded local hash. Server-only change keeps the server
photo (the carrier's `PHOTO` property is reused unchanged); local-only
change pushes the local bytes; both changed to different photos is a
conflict like any other field. Photo bytes are still never stored in
the base (ADR-0018).

### Address identity (§3)

A postal address is identified by its full component tuple (PO box,
extended address, street, locality, region, postal code, country).
Types are not part of the identity: a changed `TYPE` is a
modification of the same address, never a second address.

## Amendment 2026-09-22 — carriers Proton wrote itself

A contact Proton auto-saves from a sent mail arrives as one CLEAR_TEXT card
holding `PRODID`, `FN`, `UID` and a grouped `EMAIL` (seen live). `[A]` The
server refuses an update that hands `FN` back in a clear card, and refuses
a signed card written as vCard 3.0, both with Code 2001. Choice 2C therefore
normalises the carrier before patching: `FN`, `UID`, `EMAIL` and the key
fields move to the signed card, anything else in a clear card moves to the
encrypted card (`[V]` WebClients `constants.ts` keeps only `CATEGORIES`
clear), and a card the patcher creates is 4.0. Cards that already exist keep
their own version. Validated live on 2026-09-22 with the refused contact:
the update returned Code 1000.

## Amendment 2026-10-01 — a queued delete meets a change on Proton

§6 holds a local delete for an hour; what Proton does meanwhile was not
settled, and both outcomes were wrong:

- **Deleted on Proton too.** The pull saw a contact gone from Proton
  while the phone owned a change to it and marked the §3C "deleted on
  Proton while edited here" conflict — although both sides wanted the
  same thing — whose "phone version" would even recreate the contact.
  Now a contact gone from Proton whose queued change is a DELETE is
  agreement: the queued delete is dropped and the pull removes the
  tombstone. No conflict.
- **Edited on Proton.** The pull leaves a contact with a queued delete
  alone, and the push then deleted it without looking: the later edit
  on Proton was lost silently. Now the push fetches the contact before
  deleting it:
  - gone (the same signal `pushUpdate` relies on: `[A]` HTTP 404, and
    HTTP 422 with Proton Code 2501, which is what Proton answered live
    on 2026-10-01 — before that the 422 quarantined the change as a
    refusal instead of raising the conflict or completing the delete):
    the delete is already done; it is completed locally, nothing is sent;
  - changed since the merge base (any owned field, or the photo's
    digest): no delete; the contact becomes a conflict, "edited on
    Proton after it was deleted here". Proton's current state is saved
    as the merge base, so "delete anyway" queues an ordinary DELETE
    (with its grace) that goes through unless Proton changes again,
    and "keep Proton's version" cancels the deletion as the user's
    own cancel does — the tombstone is restored and refetched. While
    the question is open the tombstone, read again on every run, is
    not a new deletion: it queues no DELETE (otherwise the delete would
    go out an hour later without an answer — seen live 2026-10-01);
  - unchanged, or no base to compare with: deleted as before.
- **Restored on the phone.** A row brought back during the grace (an
  undo, a restore from another app) cancels its queued delete even
  when its content is unchanged — before, only an edit did, and an
  unchanged restore was skipped as "no change", so the delete still
  went out and the pull then removed the restored row.

- **Refused.** A DELETE Proton refuses is quarantined ("failed
  changes"), and its tombstone, read again on every run, is not a new
  deletion: it queues no second DELETE (before, each run past a refusal
  added one, and Discard never stuck, since the tombstone queued the
  delete again). Retry sends the same DELETE again; Discard keeps the
  contact, as a cancel does: the tombstone is restored (or, if the
  provider purged it, the contact is refetched), so the phone and
  Proton agree again.
- **"Delete anyway" needs no second grace hour** (owner's decision,
  2026-10-01). The deletion already had its hour before Proton's edit
  held it back, and the user has just confirmed it in a dialog: the
  DELETE it queues is past its grace and goes on the next run (which the
  answer starts). It still passes the check above, so a further edit on
  Proton holds it back again. "Delete from Proton" for a contact removed
  on this phone keeps its grace hour.

## Amendment (2026-10-07): group membership

§8's deferral is lifted for **membership**: adding a contact to an existing Proton group, or
removing it, on the phone is pushed to Proton (ADR-0027). Creating, renaming and deleting
groups on the phone stay out of scope, as §8 says.

## Amendment (2026-10-14): a create is acknowledged once, by a UID minted for it

§4 set aside push-then-poll on the assumption that Proton's failure
modes are idempotent, and §5 deferred idempotency keys on the same
ground. That holds for `PUT` (a replayed update merges against the
state it produced and sends nothing) and for the bulk delete (the
pre-delete fetch treats 404 and 422/2501 as done), but **not for the
create** `POST`: a create that Proton committed and whose local
acknowledgement (mapping, `SOURCE_ID`, outbox row removal) was cut
short — a lost response, the system stopping the sync, the process
dying — was sent again on the next run. Proton refuses a second
contact with the same UID (observed live 2026-10-14: item Code 2500,
one contact kept), so the resend did not duplicate on Proton, but the
phone could end with two rows for one contact, and the duplicate
cleanup of ADR-0022 then removes one of them. A UID derived from the
raw-contact id alone was also shared by unrelated contacts (other
devices, a cleared Contacts storage): Proton refused the new contact
as a duplicate and the lookup that recovers a refusal bound it to
someone else's.

- **The UID is the idempotency key.** A `CREATE` outbox row is
  inserted with a random `urn:uuid:` minted for it and kept through
  coalescing; the card carries it. Rows queued before this amendment
  keep the UID derived from their local id.
- **Nothing is POSTed whose effect is already visible.** Once per
  push run, when creates are pending, Proton's contact list is read
  and a create whose minted UID is already there is acknowledged as
  that contact `[A]` (a UID minted for one create is found only on the
  contact that create made). If that list cannot be read, the creates
  wait for the next run. The row's `SOURCE_ID` is no such evidence:
  "use phone version" for a contact deleted on Proton queues a create
  for a row that still carries the deleted contact's id.
- **The acknowledgement is not cancellable.** Once Proton confirmed
  a create, recording it locally completes even when the system stops
  the sync.
- **A created contact is mapped at once.** The acknowledgement writes
  the `contact_map` row (and so the merge base) for the new server id,
  instead of waiting for the next pull; an edit made before that pull
  is pushed, not quarantined and then overwritten.

Nothing below permits less than before.

## Amendment (2026-10-14): repeated entries of one multi-valued field

§3 merged emails, phones, addresses and IM accounts entry by entry,
keyed by address, number, address tuple and handle. A side holding two
entries with one key (the same number as *home* and as *work*, an
email in both the signed and the encrypted card) kept only one of
them, and a key added on both sides with different attributes was
emitted twice, after which the change set kept the phone's attributes
and dropped Proton's. Both were silent data loss, which §3 rules out.

- **Entries are merged per key, as a group.** Each side's entries of
  one key form a group, compared regardless of order but counting
  repeats (a number saved twice is two entries). The §3 rule applies to each group as to a scalar: a side
  equal to the base yields to the other; both changed alike is no
  conflict; both changed differently — including a key **added on
  both sides with different entries** — is a §3C conflict.
- **An email counts once per address**, primary if any of its repeats
  is: the row projection keeps nothing else of an email, so repeats
  are one address and never a conflict among themselves.
- **A changed key is replaced as a whole** in the change set: the
  card's properties for that key become the merged group, edited in
  place (parameters and `itemN` group kept), the surplus removed with
  its group-mates and the shortfall added. An `EMAIL` is never removed
  for a primary change; its `itemN` `KEY` and `X-PM-*` stay.

Nothing below permits less than before.

## Amendment (2026-10-15): recovery gaps the convergence harness found

A seeded fault-injection harness (`core/sync` tests, `convergence/`)
drives both engines through interrupted runs and edits on both sides.
It found five ways a run that stopped, or an edit made at the wrong
moment, still lost a change or brought a deleted contact back. Each
now fails toward keeping the user's data or asking:

- **A create found on Proton is merged, not assumed.** A contact an
  earlier run created and never recorded may hold older content than
  the row (the row was edited before the acknowledgement). Found by its
  UID, it is recorded with Proton's own state as the merge base, and
  the row goes as an ordinary update merged onto it — instead of the
  row being taken as what Proton holds and the pull restoring the older
  copy over the edit.
- **A create's recording drops nothing first.** The steps that record
  a confirmed create run as mapping, merge base, follow-up update,
  SOURCE_ID, and only then the removal of the CREATE row; a process
  dying part-way leaves the CREATE queued and the next run records it
  again. Until then the pull leaves that row alone — no rewrite from
  Proton, and no second row for a contact whose row lacks its SOURCE_ID.
  Nor does it insert a Proton contact carrying the minted UID of a
  create still queued: that is the create's own copy, whose answer was
  lost.
- **An update sent and not recorded is recognised.** Before an update
  is sent, a digest of the state it will leave on Proton is recorded on
  the mapping (`pending_push_hash`, schema v6), and cleared once the
  merge base is saved. Still set on the next push, it is compared with
  Proton's state: equal, the update landed and that state is the base;
  otherwise the old base stands. Before, what a lost update put on
  Proton read as a change made there, and a later removal on the phone
  was undone.
- **A change follows the row, not a stale id.** An edit whose row
  still carries a Proton id that has no mapping (after "use phone
  version" for a contact deleted on Proton) is queued under the
  mapping the row has now — the queued create — instead of as an
  update nothing can apply.
- **Deleting an unconfirmed create deletes what it may have made.** A
  contact deleted on the phone while its create is queued may already
  be on Proton (the create committed, its acknowledgement was cut
  short). The queued create becomes a delete by its minted UID: the
  contact holding that UID on Proton is deleted, or nothing is sent
  when none does. It needs no grace period: no Proton contact was ever
  confirmed for it. Rows queued before schema v5 keep the old rule. A
  create recorded as far as its mapping is linked to its Proton copy
  already, which may have been edited since: its deletion is the
  ordinary one, with the grace period and the 2026-10-01 check.
- **An update without a mapping is not dropped.** When the pull wrote a
  row and stopped before mapping it, a later edit's update rebuilds the
  mapping from the provider row; with no merge base it is a §3C
  conflict, never a silent rewrite from Proton. An update whose row is
  mapped under another id is stale and leaves the outbox.
- **The pull does not overwrite a row edited during the run.** Right
  before a chunk is written, the rows the user has dirtied since the
  run began are left out; the next run merges them. What remains is
  the few milliseconds between that read and the batch.
- **Absent from the listing is not deleted.** `[U]` Proton's paging is
  not known to be stable while contacts change. Before a contact
  missing from the listing is deleted on the phone, it is fetched; only
  "does not exist" (HTTP 404, or 422 with Code 2501) deletes it, any
  other answer keeps the row for the next run. The same holds for the
  "deleted on Proton while edited here" conflict: a contact the phone
  owns that is missing from the listing is asked about only once Proton
  says it is gone, so "use phone version" cannot make a second copy.

Nothing below permits less than before.

## Amendment (2026-10-15, second): a photo sent to Proton is fitted as Proton's client fits it

The phone's photo was uploaded as the provider holds it, with no media
type. Proton's own client never sends one that way: `[V]` WebClients
`ContactImageModal` resizes every contact photo to fit
`CONTACT_IMG_SIZE` (180 px, `packages/shared/lib/contacts/constants.ts`)
and stores it as `image/jpeg` at full quality. A user reported updates
refused with HTTP 400, Code 2060 (`[U]` undocumented; the 2050–2061
neighbours are format validations, and live probes of the other field
values did not reproduce it), so pcontacts now sends what Proton's
client sends:

- A photo taken from the phone is fitted to 180 × 180 px and encoded as
  JPEG at full quality before it goes into a card, which carries its
  media type. One already that small and in JPEG is sent as it is.
- Only the bytes sent change. The phone's photo, and the digest the
  merge keeps of it, stay as the provider holds them; Proton's photo is
  never re-encoded, so an unchanged photo is never sent again.

Nothing below permits less than before.

## Amendment (2026-10-15, third): a contact is fitted to the rules of Proton's editor before it is sent

Proton's web client checks a contact before it saves one (`[V]` WebClients
`ContactEditModal`, `ContactFieldFn`, `ContactFieldN`,
`packages/shared/lib/contacts/property.ts` and `constants.ts`,
`packages/shared/lib/helpers/email.ts` at `838762f`): a display name of at
most `CONTACT_NAME_MAX_LENGTH` (190) characters, a first and a last name of
at most 94 each, and email addresses that pass `validateEmailAddress`.
Proton's server refuses a longer display name with HTTP 422, Code 2024
(`[A]` seen live 2026-10-15) and accepted longer first and last names, but
a contact the web editor cannot save is one the user cannot correct there.
Before a create or an update leaves the phone, pcontacts now conforms the
values it is about to send:

- A display name, first name or last name over its limit is cut to the
  limit (by UTF-16 unit, as the web client counts, never splitting a
  surrogate pair), after trimming surrounding spaces.
- Spaces around an email address are removed. An address still invalid
  after that is sent as it is: Proton's own answer (Code 2050) decides,
  and the change is listed as failed, as before. Nothing is dropped.
- Only values that differ from Proton's copy are conformed; a value
  Proton already holds is never rewritten to fit.
- Each adjustment is recorded in Room by contact id and kind (never the
  value, ADR-0007) and listed in Settings until the user dismisses it.
  Proton holds the conformed value, which becomes the merge base; the
  next pull brings it to the phone as it brings any change made on
  Proton. The same adjustment is not sent or reported again.

Nothing below permits less than before.

## Amendment (2026-11-17): a change never re-signs a failed signature without the user's decision

Every update re-signs all of the contact's signed cards with the user's
key, including the ones the change did not touch. When Proton's copy had
a card whose signature failed, an unrelated edit on the phone therefore
vouched for content nobody had verified: after it, the contact verified
cleanly, and the warning was gone.

Now, before an update is built, Proton's copy is checked: if any SIGNED
or ENCRYPTED_AND_SIGNED card did not verify,

- the update is not sent; the contact becomes a conflict with the reason
  "Proton's copy failed its signature check", and the mapping records the
  failure (`is_signed = 1`, `is_verified = 0`) even when the pull had not
  seen it yet;
- "Use phone version" sends the phone's version, signed with the user's
  key — the user chose it with the failure shown;
- "Use Proton version" drops the change and fetches Proton's copy again.

A contact with no signature at all is not held: an edit signs it, as
Proton's web app does when it saves one. Deletions and group changes
sign no card and are not held.

Validation: `ContactWriteEngineTest` — an unrelated edit on a copy whose
signature failed sends nothing and asks once; "Use phone version" then
sends it; "Use Proton version" sends nothing; an unsigned contact is
sent as before (review of 2026-11-17, F3). Not validated live: no
contact with a failed signature exists on the test account.

## Amendment (2026-11-18): an edit made while the pull runs outlives a deletion on Proton

§3C keeps a contact deleted on Proton when the phone still owns a change
to it, and asks the user. "Owns a change" was read from the outbox and
the conflict state, which know only the edits the run found when it
started. An edit made on the phone while the pull was fetching was in
neither, so the contact was deleted with the edit in it.

The provider now refuses that delete (ADR-0010, amendment of
2026-11-18): a row edited since the run looked at it stays. The pull
drops the mapping only of a contact whose row is really gone, and counts
only those as deleted. The kept row and its mapping are found by the
next run like any other edit: the change is queued, the contact is seen
to be gone from Proton, and it becomes the "deleted on Proton" conflict
the user settles. The same holds for an extra duplicate row edited
meanwhile: it is not removed, and the next run follows the edit.

Validation: `ContactDetailSyncEditedDeleteTest` (the row and mapping
kept, the conflict on the next run, a clean row deleted beside an edited
one, an edited duplicate kept); the convergence fuzz harness runs with a
provider that refuses the same deletes (review of 2026-11-18, R2).

## Amendment (2026-11-18, second): the phone's photo baseline has a third state, "not known"

The merge base records the phone's photo as a digest. Since 2026-11-17 a
row edited before its digest could be read was saved with none, meaning
"not known". But none already meant "the phone had no photo", and the
merge read it that way: a photo the user removed right after the pull
wrote it compared equal to its baseline, counted as unchanged, and
Proton's photo was kept. The same held for the Proton copy of a create
an earlier run sent, whose base is saved without a phone digest.

The base now tells three states apart: a digest, no photo, and not
known. With the baseline not known:

- a photo on the phone counts as changed, as before: at worst it is sent
  once more;
- a phone without a photo beside a Proton copy with one is a photo
  conflict the user settles. A removal cannot be told from a photo that
  never arrived on the phone (a provider can refuse to store one), so
  neither is assumed: Proton's photo is not put back, and it is not
  deleted either;
- no photo on either side changes nothing.

Bases saved by 2.6.0 for rows edited during a pull carry the old "none"
and stay ambiguous until the contact is next pulled or pushed.

Validation: `ThreeWayMergerTest` (the three cases above, and a known "no
photo" baseline still taking Proton's photo);
`ContactDetailSyncPhotoBaselineTest` (edited row: not known, for a new
photo and for a removed one; clean row: its digest or none);
`ContactWriteEngineTest` runs the whole cycle, pull, removal, base saved,
push, and the same for a create found again by its UID: nothing is sent
back and the change waits as a conflict (review of 2026-11-18, R1).

## Amendment (2026-11-18, third): removing a property removes that property, not its group

§2 (Choice 2C) patches the server's cards and leaves what the app does
not own in place. Removing a property also removed every property of the
same vCard group, in every card. That was meant for an email's key and
send settings (`itemN.KEY`, `itemN.X-PM-*`), but ran for phones,
addresses, websites and IM handles too: with `item1.TEL` and `item1.URL`
in one group, removing the phone removed the website, and nothing in the
patch put it back. Where an imported card numbers its groups from
`item1`, as the signed card does for emails, removing that phone removed
an email and its key.

Now, as in Proton's web client `[V]` (`removeVCardProperty`,
`packages/shared/lib/contacts/properties.ts` @ 444df12):

- removing an email removes its whole group;
- removing any other property removes that property alone. The group's
  vendor labels (`itemN.X-ABLabel` and other `X-` properties) are removed
  only once no other property is left in the group; this last step is
  ours, Proton's client leaves such a label behind.

Validation: `CardPatcherTest` — a phone removed beside a website of its
group, a website and an address removed beside a phone of theirs, a
phone removed whose group name an email uses in another card, a label
that goes with the last property of its group, and the existing email
case (review of 2026-11-18, roadmap item).

## Amendment (2026-11-18, fourth): bases saved before "not known" existed are read as not known

The second amendment of today left bases already on a device as they
were: saved by 2.6.0 without a phone photo digest, where that meant "no
photo" and also "the row was edited, not known". Read as written, such a
base still let a removed photo count as unchanged after the update.

The merge base envelope is now version 3. A version 2 base is still
read; one without a phone photo digest is read as "not known". Nothing
in it tells the two meanings apart, so the cautious one is taken: a
phone without a photo beside a Proton copy with one is then a conflict
the user settles, where a base known to mean "no photo" would have taken
Proton's photo by itself. A version 2 base with a digest is unchanged.
Each base is rewritten in version 3 the next time its contact is pulled
or pushed.

Validation: `DecryptedContactJsonTest` (a version 2 base without a
digest, one with a digest, version 3 telling the two states apart) and
`ContactWriteEngineTest.a_photo_removed_before_the_update_from_2_6_0_is_not_put_back_without_asking`
(review of 2026-11-18, roadmap item).

## Amendment (2026-12-24): what no signature covers is not signed along with an edit

The amendment of 2026-11-17 looks at the cards meant to be signed. A
contact whose signed cards all verify can still hold an unsigned card
(CLEAR_TEXT or ENCRYPTED) with content of its own, and anyone who can
write to the account without the user's keys can add one. Choice 2C
normalises the carrier before every update: it moved that card's `KEY`
and `X-PM-*` fields into the signed card and its other fields into the
encrypted one, and the update signed both with the user's key. An
unrelated edit on the phone could thus put a pinned key, and "encrypt to
it", in force for an email address. Reproduced against the built module
before the fix.

Two rules now:

- **Key fields come from signed cards only.** `KEY` and `X-PM-*` in a
  CLEAR_TEXT or unsigned ENCRYPTED card are left out of what is sent,
  also for a contact that was never signed and for "Use phone version".
  `[V]` Proton's client takes pinned keys from the SIGNED card alone
  (WebClients `getPublicKeysVcardHelper.ts` at 680c96c), so nothing that
  was in force is lost.
- **A signed contact with an unsigned card that says something is not
  verified.** Beside a signed card, an unsigned card holding more than
  `CATEGORIES` counts as one more card that did not verify, in
  `is_verified` and on the Sync card. `PRODID` does not count, nor a
  `UID`, which is dropped on read. `[V]` `constants.ts` keeps only
  `CATEGORIES` in the clear card; `[A]` no Proton client writes more
  into an unsigned card of a signed contact. If one does, its contacts
  read as not verified: the cautious side.

The hold of 2026-11-17 follows that verdict: an edit of a contact with
any card that did not verify, the unsigned one included, is not sent.
The contact becomes the same conflict with the same three outcomes.
"Use phone version" signs the fields the phone shows, which is what the
user chose; the key fields of the unsigned card are left out all the
same.

Not changed: a contact with no signed card at all is still signed by an
edit (2026-11-17), now without key fields. Key fields in a signed card
whose signature failed still go out with a "Use phone version" the user
chose; the dialog does not show them.

Validation: `CardPatcherTest` — key fields of a planted CLEAR_TEXT or
ENCRYPTED card reach no card that is sent while the signed card's own
key stays; a never-signed contact is signed without its key fields; key
fields in a verified encrypted card still move to the signed card.
`VCardMergerTest` — an unsigned card with content beside valid signed
cards leaves the contact unverified, a clear card with only categories
does not, and unsigned cards alone are "not signed".
`ContactWriteEngineTest` — an edit of a signed contact to which an
unsigned card with a key was added sends nothing and asks; "Use phone
version" then sends the edit with the signed card's own key and without
the added one (review of 2026-12-24). Not validated live: needs an account whose copy holds such
a card.

## Amendment (2026-12-24, second): "Use phone version" takes the phone's photo only when the phone changed it

"Use phone version" sent the phone's row as it is. The provider keeps a
re-encoded copy of a photo, so the phone's bytes never equal Proton's:
for a conflict about any other field, the choice replaced Proton's
original with the phone's smaller copy, and removed it when the photo
had never reached the phone.

The photo of a chosen phone version now follows the merge base, as the
three-way merge does: when the phone's photo is what the base recorded
for the phone (the same digest, or "no photo" both times), Proton's
photo stays as Proton holds it now. A photo changed or removed on the
phone since the base goes, as chosen. With no base, or a base that does
not know the phone's photo, the phone's side goes as before; those are
the cases the merge already turns into a photo conflict of its own.

Validation: `ContactWriteEngineTest` — an unchanged photo is neither
fitted nor sent while the phone's other fields go; a photo that never
reached the phone leaves Proton's in the card; a photo changed on the
phone is sent and one removed there is removed (review of 2026-12-24).

## Amendment (2026-12-24, third): a large batch of deletions waits for the user

Found in the review of 2026-12-24. §6 gives a deletion made on the phone one hour before it is
sent to Proton, and rejects a confirmation on every deletion (6B) because it trains people to
confirm without reading. The hour protects only someone who opens the app within it. After it,
every queued deletion went out, however many there were, with no notification; and a deletion
on Proton cannot be undone. A contacts app that "cleans up", a mistaken "select all", or any app
that may write contacts could empty the Proton address book this way.

Decision, on top of §6 and stricter than it:

- **More than 10 deletions due at the same time are held** (`BulkDeleteGuard.LIMIT`). "Due" is
  past the grace hour and queued after the user's last confirmation. While they are held, none
  of them is sent; every other change is sent as usual.
- **The user confirms once, in the app.** The status card says how many deletions wait and
  offers "Delete on Proton" (the time of the confirmation is stored; every deletion queued up to
  then goes on the next sync) and "Keep all" (each deletion is cancelled as its own Cancel
  button does, and the contacts come back on the phone). A single deletion can still be
  cancelled on its own.
- **A notification says so**, once per held batch, from the sync run that holds it.
- Ten deletions or fewer go as before, with no question: 6B stays rejected for ordinary use.
- A confirmation covers what was queued up to it and nothing later. A sign-out clears it.
- The delete of a contact that never reached Proton is not a deletion on Proton and is not
  counted. "Delete anyway" on a conflict (2026-10-01) is one deletion and counts as one.

The limit is a fixed number so that it can be said in one sentence; it is not derived from the
size of the address book. A small address book deleted whole (ten contacts or fewer) is
therefore not held; the grace hour is all it has, as before.

Validation: `BulkDeleteHoldTest` (11 held, 10 sent, confirmation releases, a confirmation does
not cover later deletions, other changes still sent, deletions in grace not counted),
`SettingsViewModelTest` and `SyncNotifierTest` for the screen and the notification. Not validated
on a device.

## Amendment (2026-12-24, fourth): the notification of a held batch, and what counts as due

The third amendment says a notification is posted "once per held batch, from the sync run that
holds it". More exactly:

- A background run posts it. A run the user started from the app posts none: the status card
  is on screen and says the same.
- While the notification shows it is not posted again. Once dismissed, the next background run
  that still holds the batch posts it again. The first run that holds nothing removes it.
- A deletion that already failed once and waits for its retry counts toward the batch like one
  that is due for the first time.

## Amendment (2026-12-24, fifth): a deletion that cannot be compared waits for the user

The 2026-10-01 amendment compared Proton's copy with the merge base before a queued delete was
sent, and ended: "without a server answer or a base there is nothing to compare, and the delete
goes ahead as before". That sentence is withdrawn. A second review of 2.7.0 (2026-12-24) pointed
out that it read the absence of evidence as "unchanged", where an update with no base already
ends as a conflict.

- **Unknown is held.** With no merge base, one that cannot be opened (a replaced Keystore key, a
  damaged record), or a Proton copy the app cannot read, the delete is not sent. The mapping
  becomes a conflict with the reason `UNCHECKED_DELETE_CONFLICT`, the queued delete is removed in
  the same transaction (ADR-0029), and Settings asks: delete it anyway, or keep Proton's version
  and put it back on the phone.
- **A confirmed delete goes.** "Delete anyway" (for this conflict, for a contact edited on Proton,
  and "Delete from Proton" for a row that vanished here) queues a delete marked
  `OutboxEntity.CONFIRMED_DELETE`. It is sent even when nothing can be compared; when a
  comparison is possible and shows a new change on Proton, it is held again. The tombstone, read
  again on every run, leaves a queued delete and its mark as they are.
- **A lost mapping is rebuilt first.** A deleted row whose mapping is gone (ADR-0022) gets a bare
  mapping when its delete is queued, so the question has a row to be recorded on.
- **The held delete is one transaction.** For a contact changed on Proton, the new merge base,
  the conflict and the removal of the queued delete commit together: a run stopped after the base
  alone was saved used to send the delete on its next attempt.

`[A]` unchanged from 2026-10-01: Proton offers no conditional delete, so a change made on Proton
between the check and the delete request is still lost; the window is one request long.

## Amendment (2026-12-24, sixth): a contact with a card type this build does not know is not written to

`[V]` Proton's client defines four card types (`CONTACT_CARD_TYPE`, mirrored in `CardType`). The
decrypter skipped a card of any other type, and an update then sent the contact back with the
cards it could read: the skipped card was gone (second review of 2.7.0, 2026-12-24; ADR-0029,
rule 6). None is in use today; a fifth type can only come from a newer Proton.

- `ContactProcessor` records the unknown types on the contact (`unknownCardTypes`).
- An update of such a contact, "Use phone version" included, is not sent. The change goes to the
  failed changes with the reason "Proton's copy has a card of type N this version cannot read",
  where Retry sends it once a newer pcontacts reads that type, and Discard drops it.
- The pull is unchanged: the phone shows what the readable cards hold. A deletion is the user's
  decision about the whole contact and goes as before.

`[U]` Whether Proton keeps a card that an update leaves out is not known; sending the unknown card
back as received was rejected for the same reason: what it means next to rewritten cards is not
known either.

## Amendment (2026-12-27): deletions a review of the released 2.8.0 found unguarded

A review of 2.8.0 as released found deletions that reached Proton on less evidence than the rules
above ask for (ADR-0029, amendment of the same date).

**A contact with a card type this build does not know.** The sixth amendment of 2026-12-24 let a
deletion of such a contact go "as before". The check before a deletion compares the fields this
build reads, so a contact whose one change on Proton was the unknown card passed as unchanged.
It now counts as a copy that cannot be compared (fifth amendment of 2026-12-24): the deletion
waits for the user, and one the user confirmed when asked goes.

**The copy an unacknowledged create left on Proton.** A create whose acknowledgement was lost is
recognised by its minted UID, and a row deleted before the next run had that copy deleted at once
(2026-10-15). The UID says whose create the copy is, not that no other client changed it since,
and there is no merge base to compare it with. The copy is now deleted only while Proton lists it
with ModifyTime equal to CreateTime. `[A]` Proton lists a new contact with both times equal and
moves ModifyTime on an edit; observed live 2026-12-27
(`LiveProtonWriteTest.live_create_and_modify_time_probe`). A copy listed otherwise, or without a
CreateTime, stays: the phone's leftovers go, and the next pull brings the contact to the phone as
any contact made elsewhere. `[U]` whether a change of group membership alone moves ModifyTime.
The times are in seconds, so an edit made in the second of the create would not show.

## Amendment (2026-12-27, second): the hold on a large batch is recorded per deletion, and an approval names its deletions

The third amendment of 2026-12-24 held more than 10 deletions due at once, and released them by
storing the time of the confirmation: "every deletion queued up to then goes". Both halves let
deletions out that the user had not been asked about (review of the released 2.8.0, 2026-12-27):

- **The hold was counted again on every run.** With 11 held, cancelling one left 10, which is no
  batch: the other ten went out on the next sync with no confirmation. "Keep all" cancels the
  deletions one by one, so a stop after the first did the same.
- **The confirmation covered more than was shown.** A deletion still in its grace hour when the
  user confirmed, or queued between the list being read and the tap, was "queued up to then":
  it went out when its hour ended, even as part of a second batch of more than 10.

Decision, stricter than the third amendment and replacing its two sentences on the stored time:

- **A held deletion says so on its outbox row** (`OutboxEntity.HELD_DELETE`). The run that holds
  a batch records it, and so does "Keep", before it takes its own deletion out of the batch. A
  held deletion stays held, however few are left, until the user approves it or keeps the
  contact.
- **An approval names the outbox rows it was shown** (`BulkDeleteGuard.approve`,
  `OutboxEntity.APPROVED_DELETE`). A row not named, not held, or replaced since by a new deletion
  of the same contact is not approved. An approved deletion goes through the usual check before
  it is sent (2026-10-01, 2026-12-24 fifth).
- The count is over the due deletions not yet approved, held ones included: three more coming
  due next to eight held ones make eleven, and are held with them.
- A "Delete anyway" from a conflict dialog still counts as one and is held with the batch. Once
  approved it is checked like the others, so where Proton's copy still cannot be compared the
  app asks again.
- The stored time of the last confirmation (`bulkDeleteApprovedAtMillis`) is gone. A deletion
  confirmed under 2.8.0 and still queued at the update counts as not yet approved.

Validation: `BulkDeleteHoldTest` (a batch stays held after one cancellation and after a "Keep
all" stopped at its first contact; an approval covers the rows shown and neither a younger batch
nor a row that was not held), `OutboxHeldDeletesTest` (the marks on the real database, more ids
than one statement binds), `SettingsViewModelHeldDeletesTest` (the screen approves the rows it
shows as held). Not validated on a device.
