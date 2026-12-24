# ADR-0004: System integration — AccountAuthenticator + SyncAdapter, with WorkManager fallback

- **Status:** Accepted (amended 2026-12-24 four times)
- **Date:** 2026-05-22
- **Deciders:** project owner

## Context

For Proton contacts to appear in the system Contacts app, the app must own rows in `ContactsContract.RawContacts` whose `ACCOUNT_TYPE` matches a registered account type. Android's two relevant first-class mechanisms are:

1. **`AbstractAccountAuthenticator`** — registers our account type so the user can add a "Proton Contacts" account in Settings → Accounts and see it as a sync source in the Contacts app's account filter.
2. **`AbstractThreadedSyncAdapter`** — registers a sync handler against `ContactsContract.AUTHORITY`. Drives the system Contacts app's pull-to-refresh, "sync now" overflow item, and `Settings.SHOULD_SYNC` toggles.

Both have been stable AOSP APIs since API 5 and are still the only way to participate in `ContactsContract` as a first-class account source — there is no modern WorkManager-only equivalent that gets the system Contacts UI affordances.

WorkManager is the modern way to do periodic background work, but:

- It does not surface sync state in the system Contacts UI.
- It is more reliable on aggressive vendor power profiles (Xiaomi, Huawei, OnePlus battery optimizers frequently suppress SyncAdapter scheduling).

## Decision

Implement both:

- **`ProtonAuthenticatorService extends Service`** hosting an `AbstractAccountAuthenticator` for account type `com.example.protoncontacts` (final id TBD). Manifest declares the service with intent filter `android.accounts.AccountAuthenticator` and a metadata reference to `res/xml/authenticator.xml`.
- **`ProtonSyncService extends Service`** hosting an `AbstractThreadedSyncAdapter` against `ContactsContract.AUTHORITY` ("com.android.contacts"). Manifest declares the service with intent filter `android.content.SyncAdapter` and `res/xml/syncadapter.xml`. `userVisible="true"`, `supportsUploading="false"` for MVP, `allowParallelSyncs="false"`, `isAlwaysSyncable="true"`.
- **WorkManager `PeriodicWorkRequest`** scheduled at the same cadence (default 12 h) that triggers `ContentResolver.requestSync(account, AUTHORITY, …)`. The SyncAdapter remains the single place that actually performs sync; WorkManager only re-arms the trigger when the OS suppresses SyncAdapter scheduling.

For phase 9 (bidirectional sync) we set `supportsUploading="true"` and register a `ContentObserver` on `ContactsContract.RawContacts.CONTENT_URI` filtered to our account type.

## Alternatives considered

- **WorkManager only, write to `ContactsContract` directly.** Rejected — works, but the account doesn't appear in Settings → Accounts as a true account source, the user cannot toggle sync from system UI, and the experience is jankier (no pull-to-refresh).
- **Foreground service only.** Rejected — would draw a persistent notification, drains battery, and breaks Doze.
- **JobScheduler directly.** Rejected — WorkManager is the recommended abstraction and supports the same constraints with less boilerplate.

## Consequences

- We own three manifest service declarations and two XML descriptors. Amended 2026-09-22: the sync-adapter and authenticator services are `android:exported="false"` (the system binds them as the system uid, which is exempt from the check) and `ProtonSyncService.onBind` hands out the binder only for the `android.content.SyncAdapter` action; `verifyManifestInvariants` fails the build otherwise.
- The user can disable sync at any time from system settings; we honor that and stop initiating syncs (`ContentResolver.getSyncAutomatically()`). Amended 2026-09-22: only explicit user actions — "Sync now", sign-in, a linked-contact import — may carry `SYNC_EXTRAS_MANUAL` (which means `IGNORE_SETTINGS`); the periodic WorkManager fallback and the foreground refreshes never do, and they check the master and per-account switches before requesting (`SyncRequests.requestIfEnabled`). Amended 2026-09-22 (later): the per-account switch is also driven from inside the app — the sync-interval slider's first position, "Off", calls `ContentResolver.setSyncAutomatically(account, AUTHORITY, false)` and any cadence sets it back to `true` (the chosen cadence is kept while off); the slider reads the switch on every resume, so a change made in Android Settings shows as "Off" in the app. The phone-wide "Auto-sync data" switch is never changed by the app: when it is off the sync card says so and links to Android's sync settings, because only "Sync now" works then.
- Adding a Proton account from Settings → Accounts → Add Account works the same way Google/Microsoft/Nextcloud accounts do.
- `CALLER_IS_SYNCADAPTER=true` query parameter is mandatory on all `RawContacts`/`Data` deletes — without it, Android writes tombstones and the next sync recreates duplicates. (See ADR-0010.)
- Vendor battery optimizers may still suppress sync. README documents the workaround (whitelist the app). The WorkManager belt-and-suspenders catches most cases.
- We do not register a `ContentProvider` — we are a consumer of `ContactsContract`, not a provider.

## Validation

- On a clean device, Settings → Accounts shows "Proton Contacts" after first login.
- System Contacts app shows our contacts under the account filter.
- Pull-to-refresh in system Contacts triggers our SyncAdapter (logged in debug build).
- Removing the account via Settings deletes all our `RawContacts` (Android does this automatically when the account type is unregistered).

## Implementation status

All three surfaces are shipped:

- `ProtonAccountAuthenticator` + `ProtonAuthenticatorService` in `app/src/main/kotlin/io/pcontacts/app/account/`. `authenticator.xml` registers the `io.pcontacts.account` type. `addAccount` returns an Intent that opens `LoginActivity`.
- `ProtonSyncAdapter` + `ProtonSyncService` in `app/src/main/kotlin/io/pcontacts/app/sync/`. `syncadapter.xml` binds to `ContactsContract.AUTHORITY`. `onPerformSync` builds a `ContactDetailSyncEngine` via `SyncBootstrap.createContactDetailSyncEngine` and bridges its suspend `sync()` via `runBlocking`. Maps `DecryptUnavailableException` and `HumanVerificationRequiredException` to `syncResult.stats.numAuthExceptions` so the framework stops retrying.
- `PeriodicSyncWorker` + `SyncScheduler` in `app/src/main/kotlin/io/pcontacts/app/sync/`. Schedules a 12-hour periodic job (NetworkType.CONNECTED + battery-not-low + KEEP policy). `PcontactsApplication.onCreate` enqueues it idempotently.
- In-app `SettingsActivity` (Compose surface from `:feature:settings`) wires the user-facing "Sync now" (`ContentResolver.requestSync` expedited + manual) and "Sign out" (`LogoutHelper` → `LogoutOrchestrator`) actions.
- `LogoutHelper` runs the full server-revoke + ContactsContract wipe + Room wipe + SecretStore wipe + AccountManager removal chain.

## Amendment (2026-12-24): one account at a time is enforced

Found in the review of 2026-12-24. The app is single-account (ADR-0006, ADR-0018): the secret
store holds one session and the database one account's mappings. Nothing enforced it. "Add
account" in Android's account settings opened the sign-in form over a signed-in app, and then:

- leaving the form (Back) ran the form's abort, which wiped the stored session of the account
  that was signed in: its next sync asked for a new sign-in;
- finishing the form as another user registered a second Android account over the first one's
  session, key password and mappings.

Decision:

- `ProtonAccountAuthenticator.addAccount` answers `ERROR_CODE_UNSUPPORTED_OPERATION` while an
  account of our type exists and opens nothing. Android shows nothing for that answer, so the
  reason is said in a toast.
- `LoginActivity` closes at once when an account exists, before its view model is created, so no
  sign-in begins and none is aborted. This also covers the re-auth intent of `getAuthToken`
  (ADR-0016), which nothing in the app calls.
- To use another account, or to sign in again after a session expired, the user signs out in the
  app first. That is what the app's own screens already required; signing in again from Android's
  "Add account" over an expired session is no longer possible.

Validation: `ProtonAccountAuthenticatorTest` (Robolectric). Not validated on a device.

## Amendment (2026-12-24, second): an account removed in Android's settings is signed out

Found in the review of 2026-12-24. §Validation says that removing the account in Android's
settings deletes our `RawContacts`. It did only that: the app's sign-out never ran, so the Proton
session stayed valid, and the session tokens, the key password and the mappings stayed on the
device. A later sign-in, possibly by another user, began over them.

Decision:

- `AccountRemovedReceiver` (manifest, not exported) listens for
  `android.accounts.action.ACCOUNT_REMOVED` about our account type and runs
  `LogoutOrchestrator.wipeAfterAccountRemoval`: the secret store first, then the mappings, outbox
  and sync bookkeeping, then a revoke of the session with the tokens it read into memory before
  the wipe, for at most five seconds (the receiver is on the system's clock). The contacts are
  the provider's to remove.
- The receiver acts only when the store holds a finished sign-in and no account of ours exists.
  The app's own sign-out has wiped everything before it removes the account, and a sign-in that
  follows it at once must not lose its half session to a late broadcast.
- The sign-in form runs the same wipe when it opens without an account, and a sign-in waits for
  it. A broadcast that never arrives (an app the user force-stopped, a vendor that holds
  broadcasts back) therefore still leaves nothing for the next account; only the revoke is then
  late.

That the system delivers this broadcast to a manifest receiver of the authenticator's own
package is recalled from AOSP's `AccountManagerService` (`getAccountRemovedReceivers`), not
verified on a device. The second point above is what holds if it is wrong.

Validation: `LogoutOrchestratorTest` (wipe order, bounded revoke, a store that cannot be wiped),
`RemovedAccountCleanupTest` (Robolectric: our account only, never under a signed-in account, own
sign-out left alone, a sign-in waits). Not validated on a device.

## Amendment (2026-12-24, third): what the body says that the code does not do, and sign-out as it is

**No `ContentObserver`.** §Decision says a `ContentObserver` is registered on
`ContactsContract.RawContacts.CONTENT_URI` for the two-way sync. None is: ADR-0018 decided
against a live observer, and local changes are found by the scan at the start of a sync
(`supportsUploading="true"` lets the Contacts provider request one after an edit).

**Sign-out** (`LogoutHelper`, `LogoutOrchestrator`), as the review of this day left it:

- It stops a running sync and waits for it to end, for at most 10 seconds; if the sync has not
  ended, nothing is wiped and the sign-out reports `sync_still_running`.
- Once begun it runs to its end: the screen that started it may be recreated or closed.
- It does not need the Contacts permission. Without it the contact rows are left to Android,
  which removes them with the account.
- Besides the secrets, the mappings and the outbox it empties the adjustment notes and the
  cookies of Proton's verification page (ADR-0019).

## Amendment (2026-12-24, fourth): a sync never outlives its account's records

The second amendment waited up to three seconds for a running sync and then wiped whatever the
outcome. A second review of 2.7.0 (2026-12-24) pointed out that the wait's result was dropped:
a run still at work wrote its last records after the wipe, and they stayed for whoever signed in
next (ADR-0029, rule 4). The removal now goes in this order (`RemovedAccountCleanup`,
`SyncRunGate`):

1. **The run is retired.** A counter kept by `SyncRunGate` moves on and the run is cancelled. The
   run took a ticket against that counter when it started; `ContactWriteEngine` asks it inside
   the transaction of a held delete and before it records a create Proton accepted (the one
   write a cancelled run still makes), and refuses once it no longer holds. The counter lives
   in memory: the app is one process, and a run does not outlive it.
2. **The wipe runs after at most three seconds**, under a run that has not ended if need be: the
   secrets and the session must not stay.
3. **If the run had not ended, the wipe runs again when it has.** A sign-in waits for this, as
   it already waited for the first wipe, so no account is stored while the old run can write.
4. **The run's ending is not recorded.** Reports, an error code, a "sign in again" notification:
   nothing is written for an account that is gone.

`[A]` Android stops the sync of an account it removes; the app no longer depends on it, since it
cancels the run itself.
