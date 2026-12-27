<!--
  SPDX-License-Identifier: GPL-3.0-only
  SPDX-FileCopyrightText: 2026 pcontacts contributors
-->

# ADR-0029: Crash consistency — unknown state never authorises a destructive step

- **Status:** Accepted (amended 2026-12-27 — see *Amendment* at the end)
- **Date:** 2026-12-24
- **Deciders:** project owner
- **Related:** ADR-0017 (sync policies), ADR-0018 (merge base), ADR-0022 (the provider is authoritative), ADR-0004 (account removal)

## Context

A sync coordinates three stores that share no transaction: Proton's API, the app's Room
database and Android's Contacts provider. Android may stop the process between any two writes,
and the user may remove the account while a run is in flight. The outbox (ADR-0017 §5) already
makes an outbound change survive a stop. A second review of 2.7.0 (2026-12-24) found places
where the state left by a stop, or the absence of evidence, was read as permission to go on:

- a deletion held back because Proton's copy had changed saved the new merge base first and
  recorded the conflict afterwards; stopped in between, the next run found Proton's copy equal
  to its base and deleted it unasked;
- a deletion with no merge base to compare with was sent as if nothing had changed;
- a run could outlive the account it belonged to and write its records after the wipe;
- a failed provider query read as an empty address book.

## Decision

The sync obeys these rules, and a change that breaks one is a bug:

1. **Unknown state never authorises a destructive step.** When the evidence a deletion or an
   overwrite needs is missing or unreadable, the step waits for the user.
2. **The database writes of one decision commit together.** They run in one Room transaction;
   the network request stays outside it.
3. **A stop at any point is recoverable.** After a stop between two writes, the next run
   reaches the same result as an uninterrupted one, or asks; it never does more.
4. **A run belongs to one sign-in.** What a run writes is refused once the account it started
   under has been removed or replaced.
5. **A failure that concerns the whole run ends the run.** A revoked session, a refused client
   version, a verification request and a cancellation are not failures of one contact.
6. **What the app cannot read on Proton's side it does not overwrite.**
7. **A failed read is not an empty result.** A provider query that fails stops the step that
   needed it.

## Alternatives considered

- **Treat each finding as a local fix, with no ADR.** Rejected: the four findings are one class,
  and the next one is found by asking the same questions of new code.
- **One transaction around a whole push.** Rejected: a network request inside a database
  transaction holds the writer lock for seconds, and Proton cannot be rolled back.

## Consequences

- Some deletions that used to go through silently now ask: one whose merge base is missing or
  unreadable, or whose Proton copy cannot be read.
- `ContactWriteEngine` takes a transaction seam (`inTransaction`), wired to Room's
  `withTransaction`; tests give it one that discards a transaction that did not finish.
- The fixes of this review are recorded where they belong: ADR-0017 (deletions), ADR-0004
  (account removal), ADR-0022 (provider reads).

## Validation

Tests stop a run between its persistent writes, start a new run on what is left, and assert that
nothing is deleted or overwritten that an uninterrupted run would have asked about
(`ContactWriteEngineTest`, the convergence fuzz test). A deletion or overwrite found to have gone
out on missing evidence forces a revisit.

## Amendment (2026-12-27): what a review of the released 2.8.0 found

A second review, of 2.8.0 as released, found steps the rules above did not yet reach. Each is
fixed where it was found; the rules are unchanged.

- **Rule 5, in two more places.** Loading the account's addresses turned every failure into "no
  address keys", and the token refresh turned a refused client version into "refresh failed",
  which left the caller with the 401 that had started the refresh. Both now pass a failure of
  the whole run up (`ContactDecryptBootstrap.fetchAddressesOrEmpty`, `TokenRefresher`). An
  ordinary failure of the address service still leaves the address keys out, as before.
- **Rules 1 and 6, for a deletion.** An update already refused to rewrite a contact whose Proton
  copy has a card of a type this build does not know. The check before a deletion compared only
  the fields the build reads, so a contact whose one change on Proton was such a card passed as
  unchanged. It now counts as "cannot be compared": the deletion waits for the user, and one the
  user confirmed when asked goes, as for a missing merge base.
- **Rule 1, for the copy an unacknowledged create left on Proton.** A row deleted before its
  create was acknowledged had that copy deleted by its minted UID, with nothing to show whether
  another client had changed it. It is deleted only while Proton lists it as never modified;
  otherwise it stays and the pull brings it to the phone (ADR-0017, 2026-12-27).
- **Rule 3, for a contact the user keeps.** "Keep Proton's version" of a contact deleted on the
  phone, "Keep" on a queued deletion and "Discard" on a failed one each recorded the answer in
  Room and then made the deleted row live again. A stop between the two, or a provider that could
  not be reached, left the tombstone with nothing holding its deletion back: the next run queued
  the delete again, and after its grace hour it found Proton's copy equal to the base the conflict
  had saved and went out. The contact the user had chosen to keep was deleted on Proton. The row
  now comes back first (`answerConflict`, `cancelPendingDelete`, `discardQuarantinedChange`):
  - no account, no provider, or an error from it: nothing is recorded, the entry stays in its
    list, and the reason is logged;
  - a stop after the restore leaves a live row with the question or the queued delete still
    there, which the next run drops (a held deletion whose row is live again was undone);
  - the restore also reaches the row a mapping points at while it has no source id yet, which a
    lookup by source id missed; with no row restored, the provider holds no tombstone of the
    contact, and the refetch recreates it.
- **Rules 1 and 3, for a large batch of deletions.** The hold on more than 10 deletions was
  worked out again on every run and released by a stored time. A "Keep all" stopped after its
  first contact left ten deletions that no longer counted as a batch, and they went out; an
  approval covered deletions the user had not been shown. The hold is now recorded on each
  deletion, and an approval names the deletions it covers (ADR-0017, 2026-12-27, second).
