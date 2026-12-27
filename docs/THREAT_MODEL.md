<!--
  SPDX-License-Identifier: GPL-3.0-only
  SPDX-FileCopyrightText: 2026 pcontacts contributors
-->

# pcontacts threat model

Date: 2026-05-24 (amended for ADR-0017/0018, on 2026-10-06 for
two-password mode and revoked sessions, on 2026-11-17/18 for card and key
verification, and on 2026-12-24 for the security review). Owners: project owner (single-maintainer at this
stage). This document is the STRIDE pass plan §15 / §17 task 20
calls for. It is **deliberately conservative**: when in doubt we
assume the threat exists, document the mitigation we have today,
and call out the residual risk explicitly.

If you find a security issue, report it privately as described in
§7 and [`SECURITY.md`](../SECURITY.md) — do NOT file it as a public
issue or PR.

---

## 1. Scope + assumptions

### In scope

- The pcontacts Android app (`io.pcontacts.app`), all `:core:*` and
  `:feature:*` library modules, build scripts, and the GPL-3.0
  source tree.
- The data path: Proton REST API ↔ this app ↔ Android
  `ContactsContract` provider ↔ system Contacts UI.
- All secrets the app holds: Proton session UID, AccessToken,
  RefreshToken, the bcrypt-SHA-512 `keyPassword` (from the login
  password, or from the second password in two-password mode), the
  unlocked PGP user key (in-memory, sync-run-scoped), decrypted
  vCard plaintext (in-memory, sync-run-scoped).

### Out of scope

- Anything that doesn't run on the user's device with this APK
  installed. Proton's own infrastructure, the Android OS, the
  user's choice of lockscreen / disk encryption — we assume they
  do their job.
- The user's Proton passwords themselves — the login password and,
  in two-password mode, the second password. We never persist
  either: the login password is held on the heap only while the
  sign-in is in progress (for the 2FA step or a captcha retry) and
  zeroed afterwards, and `keyPassword` is derived with the key
  salt and stored only once it has opened the primary key. A
  primary key without a salt, which Proton's web client opens
  with the password itself `[V]`, is refused at sign-in, so what
  is stored is never a password (ADR-0009 amendment 2026-10-06).
  Our threat model starts AFTER that derivation.
- Browser-based attackers on Proton's web client. Out of scope —
  that's Proton's threat model.
- Physical attackers with the unlocked device in hand and the
  app already in the foreground. ADR-0009 limits exposure but
  doesn't claim to defend against this.

### Assumptions

| # | Assumption | Justification |
|---|---|---|
| A1 | Android Keystore is honest (AES-GCM KEK at alias `pcontacts.kekv1` cannot be exfiltrated by another app, only by code running with our UID). | Standard Android security model. StrongBox-backed where the device supports it. |
| A2 | The platform AES-GCM implementation behind the Keystore key is honest; no third-party cryptography sits in the secrets path (androidx security-crypto and Tink were removed in 2.0.0). | Android's Conscrypt provider, exercised by every Keystore-backed app. |
| A3 | The Android `ContactsContract` provider is honest — `caller_is_syncadapter=true` semantics work as documented (no duplicate-resurrection bug). | AOSP-documented, exercised by every account-syncing app. |
| A4 | The user's Proton account password is sufficiently strong to resist offline brute-force against the bcrypt-SHA-512 key-password (≥ 60 bits of entropy in practice). | Proton enforces a minimum complexity at signup. |
| A5 | The OkHttp + BouncyCastle releases pinned in `gradle/libs.versions.toml` do not contain a known CVE we're vulnerable to. | Dep-bump cadence per ADR-0015. Dependabot is enabled (`.github/dependabot.yml`). The osv.dev vulnerability check runs on every push and pull request and weekly (Monday 09:00 UTC) — see the `vulnerability-scan` job in `.github/workflows/build.yml`. An open HIGH or CRITICAL advisory, or any open advisory the shipped audit snapshot does not list, fails the build (ADR-0024; until 2026-10-15 OWASP Dependency-Check, failing at CVSS >= 7.0). |

---

## 2. Asset inventory + sensitivity

| Asset | Lifetime | At rest | In transit | If leaked |
|---|---|---|---|---|
| Proton session **UID** | indefinite (until logout) | AES-256-GCM under `pcontacts.kekv1` in the private prefs file `pcontacts_auth_v2` | `x-pm-uid` header on every request | Account fingerprinting; cannot read mail/contacts alone. |
| **AccessToken** | ~24h (Proton's `ExpiresIn`) | AES-256-GCM under `pcontacts.kekv1` in `pcontacts_auth_v2` | `Authorization: Bearer …` header | Full read+write access to Proton REST API as the user until expiry. |
| **RefreshToken** | until revoked | AES-256-GCM under `pcontacts.kekv1` in `pcontacts_auth_v2` | request body to `/auth/refresh` only | Long-lived foothold; equivalent to password-less re-login indefinitely. |
| **HumanVerificationToken** + **TokenType** (ADR-0019) | until cleared (next 9001 with stale token, Proton's code 12087, or `SecretStore.logout()`) | AES-256-GCM under `pcontacts.kekv1` in `pcontacts_auth_v2` | `x-pm-human-verification-token` + `x-pm-human-verification-token-type` headers on every request after a captcha solve | Allows an attacker to bypass Proton's captcha gate as this user; does NOT grant API access on its own — the bearer token is still required. |
| **keyPassword** (bcrypt-SHA-512 of the login password, or of the second password in two-password mode, with the key salt; written only after it opens the primary key) | indefinite (until logout) | AES-256-GCM under `pcontacts.kekv1` in `pcontacts_auth_v2` | never on the wire | Offline decrypt of every Proton-encrypted Card on the device. |
| Unlocked **PGP user private key** | sync-run lifetime (seconds); re-unlocked for outbox push retries (ADR-0017/0018) | NEVER persisted; constructed from armored block + keyPassword on demand | never on the wire | As above. |
| Decrypted **vCard plaintext** | sync-run lifetime (seconds, per-contact) | Never stored app-privately in plaintext: on the heap during ContactDecryptBootstrap → VCardMerger, in the ContactsContract rows the sync writes (last row), and in the Keystore-sealed merge base (row below) | never on the wire | Discloses contact list, emails, phones, addresses, notes. |
| Local **Room mapping** (`contact_map`; `proton_adjustment`: contact id and kind of adjustment, never the value; `group_map` and `sync_state` exist in the schema but are not written) | until logout / data wipe | plaintext SQLite (IDs, timestamps, content hashes; no decrypted content) except the sealed merge-base column below | never on the wire | Discloses contact IDs + sync timestamps; no plaintext content. |
| Encrypted **merge base** (`contact_map.last_known_server_payload`, ADR-0017 §3 / ADR-0018) | until the next pull or push overwrites it, or logout | AES-256-GCM (IV‖ct‖tag) under the Keystore AEAD KEK `pcontacts.kekv1`, stored inside the plaintext SQLite file; sealed before the row is written; photo bytes excluded (two SHA-256 digests of the photo stand in for it) | never on the wire | Without the KEK: ciphertext only. With the KEK (same-UID compromise): the last-synced contact fields of every contact, excluding photos — the same exposure as the ContactsContract rows the app already writes. |
| **Outbox** (`outbox` table in Room) | until push succeeds or is discarded; one live row per contact | plaintext SQLite; stores `op_type`, `payload_hash`, attempt metadata — no decrypted content | never on the wire | Contact IDs + operation types (low sensitivity). |
| Local **ContactsContract** rows under our account | until logout | plaintext (Android provider does its own at-rest encryption per filesystem class) | shared with other apps via READ_CONTACTS permission | Full contact disclosure to any app the user has granted READ_CONTACTS. |
| Plain **preferences** (`pcontacts_user_prefs`) | sync state until logout; device preferences until uninstall | plaintext: sync timestamps, last error code, sync interval, the nonce of the outstanding verification notification, when a batch of deletions was last confirmed, the advisory check's switch and result, the sign-in screenshots switch | never on the wire | When the app synced and whether it failed; no contact content, no credential. |
| **Cookies** of Proton's verification page (WebView) | until the verification screen closes; also cleared at logout | the WebView's own cookie store in app-private storage | to `*.proton.me` only (ADR-0019) | Whatever Proton's captcha page set; no API credential. |
| Android **account** entry | until logout | the system accounts database: account name only (the session UID copy that 2.7.0 and earlier wrote into its user data is removed at app start) | never on the wire | The email address or username that signed in. |

"Logout" above is the app's "Sign out" and, in releases after 2.7.0, also the removal of the
account in Android's account settings: secrets, mappings, outbox and adjustment notes are wiped,
at the latest when the sign-in form next opens, and the session is revoked best-effort (ADR-0004,
second amendment of 2026-12-24; delivery of the removal broadcast is not verified on a device).
2.7.0 and earlier left all of them in place.

---

## 3. Trust boundaries

```
┌──────────────────────────────────────────────────────────────────┐
│ User's device (Android, sandboxed UID)                           │
│                                                                  │
│ ┌─────────────────────────┐         ┌──────────────────────────┐ │
│ │ pcontacts process       │         │ ContactsContract         │ │
│ │  ┌────────────────────┐ │         │ provider (system)        │ │
│ │  │ Keystore alias     │ │         │                          │ │
│ │  │ pcontacts.kekv1    │ │         │ shared with: every app   │ │
│ │  └────────────────────┘ │         │ holding READ_CONTACTS    │ │
│ │  ┌────────────────────┐ │         │                          │ │
│ │  │ pcontacts_auth_v2  │─┼────────►│ wrote: RawContacts +     │ │
│ │  │ — sealed secrets   │ │         │ Data rows under          │ │
│ │  └────────────────────┘ │         │ io.pcontacts.account     │ │
│ │  ┌────────────────────┐ │         └──────────────────────────┘ │
│ │  │ Room DB (mapping)  │ │                                      │
│ │  └────────────────────┘ │                                      │
│ │  ┌────────────────────┐ │                                      │
│ │  │ Heap: unlocked PGP │ │                                      │
│ │  │ keys + plaintext   │ │                                      │
│ │  │ vCards (transient) │ │                                      │
│ │  └────────────────────┘ │                                      │
│ └─────────┬───────────────┘                                      │
└───────────┼──────────────────────────────────────────────────────┘
            │ HTTPS, *.proton.me only (DNS guard), SPKI pin
            ▼
       ┌─────────────────────┐
       │ Proton REST API     │
       │ mail-api.proton.me  │
       └─────────────────────┘
```

The three crossings:

1. **App ↔ Proton API** — every HTTPS request. Guarded by
   `ProtonHostDnsGuard` (rejects non-`*.proton.me`),
   `CertificatePinner` (ISRG Root X1 + X2 SPKI pins, release-gated),
   no redirect followed (a 3xx fails the call, so the DNS guard cannot
   be bypassed by a redirect to an IP literal), `NonIoFailureGuard` (a
   failure in the chain that is not I/O fails the call, not the
   process), `HeadersInterceptor` +
   `AuthInterceptor` (header sanitisation),
   `RefreshingAuthenticator` (401 → /auth/refresh under a
   single-flight mutex), `FibonacciBackoffInterceptor` (429
   tolerance), `HumanVerificationInterceptor` (9001 surfaces as
   a typed exception, never silently retried).
2. **App heap ↔ Keystore-sealed preferences** — every secret
   read/write. Single-surface SecretStore interface; direct
   `SharedPreferences` constructor calls are forbidden outside
   `:core:storage`, enforced by the Lint rule
   `PcontactsSharedPreferences`; `PcontactsSensitiveLog` does the same
   for `Log.*` / `println` / `System.out.*`. Both run in every module.
   Each secret is sealed with its entry name as associated data, so a
   sealed value moved to another entry does not open (ADR-0009,
   2026-12-24).
3. **App heap ↔ ContactsContract** — every contact write. Every
   RawContacts, Data and Groups URI passes through
   `SyncAdapterUri.decorate` so `caller_is_syncadapter=true` is set;
   `provider.applyBatch` is called only inside `:core:contacts-writer`
   (`BatchApplier` for sync writes; `LinkedContactCreator`,
   `LinkedFieldsWriter` and `OrphanContactMover` for ADR-0023/0026).
   Delete-and-reinsert child Data rows
   (ADR-0010) keeps user-owned aggregate state (`starred`,
   `ringtone`, custom `Photo` stream) intact across updates.

---

## 4. STRIDE pass

### Spoofing

| # | Threat | Mitigation today | Residual risk |
|---|---|---|---|
| S1 | Attacker impersonates Proton's `mail-api.proton.me` to harvest credentials / inject malicious modulus. | TLS via Android system trust store; SPKI pins for ISRG Root X1 + X2 enforced via `CertificatePinner` (captured 2026-05-24, release-gated); DNS guard restricts to `*.proton.me`. | **Low.** An attacker must compromise the ISRG root CA itself or install a rogue CA on the device. Modulus pinning (S2) provides a second layer independent of TLS. |
| S2 | Attacker swaps the SRP `Modulus` to a backdoored value, defeating SRP entirely. | OpenPGP cleartext-envelope decoder peels the modulus; `BouncyCastleProtonModulusVerifier` verifies against the pinned Proton SRP signing key (`proton_srp_signing_key.asc`). On `INVALID` or `NO_SIGNER_KEY`, login aborts. Validated against live API on 2026-05-24. | **Low.** Attacker must also defeat TLS (S1) to inject a fake modulus. |
| S3 | Malicious app on the device registers an `AccountAuthenticator` with the same type and prompts the user for credentials. | `android:accountType="io.pcontacts.account"` is unique to our installation; AccountManager enforces uniqueness per (package, type). | Low — Android system blocks the duplicate registration. Verify with `adb dumpsys account`. |
| S4 | A malicious app dispatches `ACTION_VIEW` with an arbitrary `content://` URI at the exported `SendViaProtonMailActivity`, making it read a foreign row under our `READ_CONTACTS` or open an attacker-chosen `mailto:`. | The activity acts only on a ContactsContract Data row of our MIME type whose RawContact belongs to the pcontacts account (authority, path, provider-reported type and account checked before any read), builds the `mailto:` with `Uri.fromParts`, and finishes quietly otherwise. Covered by `SendViaProtonMailActivityTest`. | Low. |
| S5 | Another app starts the exported `MainActivity` with the extras of a verification request, to open Proton's verification page or its fallback dialog at a moment of its choosing. | The request is honoured only with the random nonce the sync stored when it posted the notification, and once (`VerificationRequest`, 2026-12-24); the page itself is still limited to `verify.proton.me` (ADR-0019). | Low. |

### Tampering

| # | Threat | Mitigation today | Residual risk |
|---|---|---|---|
| T1 | Attacker modifies a stored Contact Card before it reaches us, swapping the encrypted vCard for one signed by the attacker's key. | Per-card signature verification on SIGNED and ENCRYPTED_AND_SIGNED cards; failure marks `is_verified=false` and is counted on the Sync card; a contact with no signed card is recorded as not signed (`is_signed=0`), not as verified (ADR-0008, 2026-11-17); a local edit never re-signs a copy whose signature failed, or one where an unsigned card says something beside the signed ones, without the user's decision (ADR-0017, 2026-11-17 and 2026-12-24); UID properties from non-SIGNED cards are discarded (Plan §10.3). | Low — requires Proton compromise. |
| T2 | Attacker tampers with the local Room DB (e.g. flipping `content_hash` to bypass the idempotency skip and force unwanted writes). | App sandbox UID isolation; `android:allowBackup="false"` keeps the DB out of cloud backups. | Medium on rooted devices. SQLCipher is explicitly deferred (ADR-0008) because the DB holds no plaintext content. Since the two-way sync a tamperer can also change what the next push sends to Proton; such a tamperer already runs as the app's UID and holds its secrets. |
| T3 | Attacker tampers with the on-wire `Cards[]` payload (insert / drop / reorder). | Per-card signature verification; an encrypted card is read to its end and must pass its integrity check (MDC, or every AEAD chunk and the final tag), and one without integrity protection is refused (ADR-0020, 2026-11-17 and 2026-11-18). CLEAR_TEXT cards have no protection: Proton-made ones carry FN, UID and EMAIL (ADR-0017, 2026-09-22). Beside signed cards, an unsigned card that says more than its categories leaves the contact not verified, and pinned keys or sending preferences in an unsigned card are never sent back, so an edit cannot put them under the user's signature (ADR-0017, 2026-12-24). | Low. Two limits remain: key fields in a signed card whose signature failed are signed again when the user picks "Use phone version", without being shown; and a signed contact replaced whole by an unsigned one reads as not signed, so a later edit signs the fields the phone shows. |
| T4 | Attacker swaps the BouncyCastle .aar at build time. | Gradle wrapper integrity check in CI; `gradle/libs.versions.toml` pins exact versions; no dependency verification metadata is pinned. | Medium — depends on the user's Maven Central trust. Reproducible builds (the CI `reproducible-build` job builds the release twice and compares the APKs with diffoscope) let anyone rebuild from source and compare the published APK; they do not detect an artifact swapped at Maven Central, which every build would fetch alike. |
| T5 | The server substitutes an address key's `Token` (or its `Signature`) so that a key it controls unlocks and joins the verification-key set; cards it signs would then read as verified. | The Token's detached `Signature` must verify under the user's own keys before the address key is used for anything; an unsigned or wrongly signed Token skips the key entirely (ADR-0020 amendment). Legacy v1 keys unlock with `keyPassword`, the trust anchor itself. | Low — closes the `[D]` deferral; residual: the user primary key is still the root of trust, as it must be. |
| T6 | The server hands out, as one of the user's keys, a key it controls: a private key with no passphrase protection, or the user's own protected secret material under the public key packets of a key it made. The key would join the verification-key set, and as the primary user key cards would be encrypted to it. | A key ring opens only if every secret key in it is protected by a cipher and the primary's private half signs for its public half; anything else is refused like a wrong passphrase, as Proton's client refuses it (ADR-0020, 2026-12-24). Subkeys count only through bindings the primary really made (ADR-0020, 2026-11-17). | Low — the key password, which the server does not hold, is again what gives a key. |
| T7 | An app with `WRITE_CONTACTS`, or a mistaken "select all", deletes the Proton account's contacts on the phone; an hour later the deletions reach Proton, where they cannot be undone. | More than 10 deletions due at once are held: nothing is deleted on Proton until the user confirms the batch on the sync card, and a notification says so. Each held deletion carries the hold itself, so the rest of a batch stays held when one deletion is cancelled or a "Keep all" is stopped partway, and a confirmation releases only the deletions it was shown (`BulkDeleteGuard`, ADR-0017, 2026-12-24 and 2026-12-27). | **Medium.** Ten or fewer at a time still go after the grace hour with no question. |
| T8 | A contact deleted on the phone is deleted on Proton although Proton's copy was edited meanwhile, or could not be compared: the run was stopped between saving the newer copy and recording the question, the stored last-known copy is missing or unreadable, Proton's copy cannot be read or holds a card type this build does not know, the user answered "keep" but the contact's row on the phone was not restored, or the contact was created on the phone and its creation was never acknowledged. | The newer copy, the question and the removal of the queued deletion are written in one database transaction; a deletion that cannot be compared is held as a conflict and goes only on the user's "Delete from Proton"; a "keep" restores the row on the phone first and records the answer only then, so a stop or a failure in between leaves the question open; the copy an unacknowledged create left on Proton is deleted only while Proton lists it as never modified (ADR-0029 rules 1 to 3; ADR-0017, 2026-12-24 and 2026-12-27). | Low. A deletion the user confirmed goes without a further comparison. |
| T9 | Proton stores part of a contact in a card type this build does not know; an edit on the phone sends the contact back without that card. | The unknown types are recorded when the contact is read, and an update of such a contact is not sent: the change waits among the failed ones (ADR-0029 rule 6; ADR-0017, 2026-12-24). `[V]` Proton's client defines four types; none other is in use. | Low. The phone shows the readable cards only; a deletion of such a contact waits for the user's confirmation (T8). |

### Repudiation

Out of scope at this size. The app has no audit log; the only
write-side artefacts are ContactsContract rows owned by us
(timestamped by the system) and Room rows.

### Information disclosure

| # | Threat | Mitigation today | Residual risk |
|---|---|---|---|
| I1 | Decrypted contact content lands in `Log.*` / `println` / `System.out.*` and gets harvested via `logcat`. | Custom `PcontactsSensitiveLog` Lint rule fails the build on direct `Log.*` calls outside `:core:logging` / `:app.logging`; production logger sink (`RedactingLogger`) strips fields named `token`, `password`, `passphrase`, etc.; the `:app` `AndroidLogcatSink` is the single sanctioned bridge to `android.util.Log`. Log lines name an account, a contact and a key by a tag (the value's `hashCode`), never by the account's address or Proton's ids, and `Redactor` removes anything shaped like an email address from every line (ADR-0015, 2026-12-24). A key that does not open is logged with that tag and public metadata only — packet version, algorithm, S2K usage and type (issue #65) — never key material, a passphrase or contact content. | Low — Lint is mechanical; the per-field redaction list is the soft spot (a misnamed field could slip through). |
| I2 | Decrypted vCard plaintext is persisted to disk (Room, SharedPreferences, file cache). | ADR-0007/0018 — no app-private plaintext copy. The engine holds plaintext only on the heap during a sync run; Room holds hashes, IDs and the sealed merge base (I7). No file caches. | Low. |
| I3 | Tokens / keyPassword end up in a crash dump / process memory dump. | Values are opened on read and held only as long as needed; we attempt to zero the temporary `CharArray` passphrase after key unlock (ADR-0009). The JVM cannot guarantee memory zeroization — the GC may have copied the array elsewhere. | **Medium.** A heap dump of a running process exposes the unlocked key. Defending against this requires native memory the JVM doesn't manage; out of scope. |
| I4 | Android auto-backup exfiltrates the secrets file `pcontacts_auth_v2` to Google Drive. | `android:allowBackup="false"` in the manifest + a `data_extraction_rules` XML that excludes the secret-bearing prefs. Asserted by `:app:verifyManifestInvariants`, run on every `assembleRelease`. | Low. |
| I5 | Sync log + ContactsContract rows exfiltrated by another app holding `READ_CONTACTS`. | Standard Android permission model — user grants `READ_CONTACTS` to the apps they trust. We don't have a stronger boundary. | **Medium by design.** This is the whole *point* — pcontacts puts contacts in the system address book so other apps (SMS, Phone, Mail) can use them. The user opts in when they grant READ_CONTACTS to a given app. |
| I6 | Contact photo bytes (the inline `Photo.PHOTO` column) leak via `READ_CONTACTS` to other apps. | Same as I5 — by design. The photo is downscaled to ≤96KB JPEG before storing. | Acceptable. |
| I7 | The merge base (the last-known server state of each contact, needed for the three-way merge) is decrypted contact content at rest. | It is stored — `contact_map.last_known_server_payload` — but sealed under the Keystore AEAD KEK (`pcontacts.kekv1`) before the row is written, opened only on the heap during a push, without photo bytes (digests only), and wiped at logout together with the KEK (ADR-0018). | **Low** — same protection level as `keyPassword`. |
| I8 | Unlocked signing key lingers in heap between outbox push retries. | The key is re-unlocked from `keyPassword` on demand for each push attempt; it is not held between retries. The per-attempt window is the same as a sync run (seconds). | Low — same exposure as I3, no worse. |
| I9 | Sign-out leaves secrets on disk: the wipe was an asynchronous `apply()`, and a read after logout re-provisioned the Keystore key. | `SecretStore.logout()` commits the wipe synchronously, deletes the alias and verifies it is gone, and throws otherwise; `LogoutOrchestrator` then keeps the Android account and reports the failure instead of pretending. `unwrap` never creates a key, so stale ciphertext reads as absent. Covered by `EncryptedSecretStoreTest` (including a fresh store over the same file after logout) and the Keystore instrumented test. Since 2026-12-24: a token refresh that lands after the wipe writes nothing back; a sign-in left unfinished is wiped; sign-out stops a running sync first and does not need Contacts access; the adjustment notes and the verification page's cookies go too. | Low — Keystore honesty (A1). |
| I10 | The opt-in runtime advisory check reveals to osv.dev (run by Google) the device's IP address and the time of the request, and lets it infer from the artifact list which app is asking. | Off by default (ADR-0025); the Privacy switch states exactly this before it can be turned on; the request carries only the artifact coordinates, which are public in this repository; its own HTTP client resolves `api.osv.dev` and nothing else; the answer changes only what the app shows; switching it off stops a running check before its next request and discards its result. | **Accepted by the user who turns it on** — the default install still talks to Proton only. |
| I11 | A password manager (the device's autofill service) receives the Proton credentials. | Only the username and login-password fields are tagged for autofill, so the user's chosen password manager can fill them and offer to save them once Proton has accepted the password; the second password of two-password mode is deliberately untagged and never offered for saving; the authenticator-code field is tagged as a one-time code only. All password fields use the password keyboard type. | **Accepted** — the autofill service is one the user installed and selected; it is trusted with every other login on the device too. |
| I12 | The sign-in screen (password, second password, 2FA code) is captured by a screenshot, a screen recording, a cast or the recent-apps preview. | `FLAG_SECURE` on `LoginActivity` (2026-12-24). The user can lift it from that screen's own menu ("Allow screenshots"), to capture an error for a report; the choice is kept until changed. | Low by default; **accepted by the user who turns it on**. The captcha screen is not covered: it takes no credential. |

### Denial of service

| # | Threat | Mitigation today | Residual risk |
|---|---|---|---|
| D1 | Proton rate-limits the app into a thundering-herd retry loop and locks the account. | `FibonacciBackoffInterceptor` (1s/2s/3s/5s/8s, cap 5 retries); `RefreshingAuthenticator` single-flight; periodic sync via `PeriodicSyncWorker` runs at most once an hour (the user picks 1, 3, 6, 12 or 24 hours, default 12, or off). | Low — backoff + interval prevent abuse. |
| D2 | Server returns Code 9001 (human-verification challenge) on every call. | `HumanVerificationInterceptor` throws `HumanVerificationRequiredException` with the verification URL `[U]` extracted from the response body; SyncAdapter maps to `numAuthExceptions` so the sync framework stops retrying. `SyncNotifier` posts a notification that carries a random nonce the sync stored; tapping it launches `MainActivity`, which honours the request once and only with that nonce (S5), and opens the captcha page in the locked-down in-app `WebView` of `HumanVerificationActivity` (ADR-0019) via `HumanVerificationLauncher`; the page's success envelope stores the verification token in `SecretStore`, and on return `onResume` fires a one-shot expedited sync (honouring the sync switches). During sign-in, a 9001 on `/auth` or `/auth/2fa` routes to the same WebView from `LoginActivity`. If the URL is null, a fallback dialog directs the user to complete verification in a browser manually. | Low — in-app recovery path now exists; residual: the verification URL shape is `[U]` and may change without notice. |
| D3 | A malicious vCard fragment crashes the parser. | ez-vcard is wrapped in try/catch in `VCardMerger`; malformed fragments are logged + skipped; the rest of the contact's cards still merge. | Low. |
| D4 | Photo bytes that aren't actually an image crash `BitmapFactory`, or a small file declares a bitmap of gigabytes and exhausts memory. | `PhotoDownscaler.downscale()` returns null on decode failure; a photo is decoded at no more than 2048 px on its longer side, and one that still does not fit is dropped (2026-12-24). The contact still writes without a photo. | Low. |
| D5 | A `ContactsContract.applyBatch` call exceeds the binder transaction limit. | `BatchPlanner` chunks at 450 ops and 128 KiB measured as parcelled, never splitting a contact, and re-anchors back-references at chunk boundaries (ADR-0010, 2026-11-17). | Low — `BatchPlannerTest`; on a device, 20 contacts with 90 KiB photos failed as one 1.7 MB batch and pass in budgeted batches. |
| D6 | An attacker controlling the network drops the SPKI pin → handshake fails forever. | DNS guard rejects non-Proton hosts, so the handshake is to the real Proton anyway. Pinning failure is the right outcome (refuse to talk to an unverified peer). | Acceptable. |
| D7 | A session revoked on the web (signed out of all devices, password or two-password mode changed) makes every sync fail; before 2.2.1 each failure was retried about every half minute, indefinitely, with the card stuck on "Sync in progress". | Proton refuses a revoked session's `/auth/refresh` with 400, 401 or 422 `[V]` (WebClients `SESSION_INVALID_REFRESH_STATUSES`; 422 observed live on 2026-10-06). `TokenRefresher` raises `SessionRevokedException`, the sync adapter reports it as an auth error (`numAuthExceptions`) so the sync framework stops retrying, and a notification asks the user to sign in again. A revoked session, a refused client version or a verification request met in the middle of a run ends the run at once, leaving the queue as it was; before 2.8.0 each remaining contact was tried and failed in turn (ADR-0029 rule 5). | Low. |
| D8 | The Contacts provider gives no answer (it crashed, or was being replaced): a query that returned no cursor read as "no rows", so the account looked empty to the sync and to the import list. | Every query in `:core:contacts-writer` fails with `ContactsProviderUnavailableException` when no cursor comes back; the sync run ends without recording anything, and the import list shows nothing rather than offering to import or move (ADR-0029 rule 7; ADR-0022, 2026-12-24). | Low. |

### Elevation of privilege

| # | Threat | Mitigation today | Residual risk |
|---|---|---|---|
| E1 | An attacker with code execution in the app sandbox reads keyPassword + decrypts every contact. | Standard Android sandbox boundary; every secret is sealed under the Keystore key `pcontacts.kekv1`, which only code running as our UID can use. Defeat requires breaking out of the sandbox. | Acceptable. |
| E2 | The `RefreshingAuthenticator` is tricked into refreshing a token for a different account (multi-account confusion). | One account at a time, enforced: the sign-in form does not open while an account exists (ADR-0004, 2026-12-24). AuthInterceptor + RefreshingAuthenticator both read from the same `InMemorySession`; a refreshed token pair is stored only while its session is still the stored one. | Acceptable; revisit when multi-account ships. |
| E3 | A 9001 response loops forever, consuming network + battery. | Bounded retries (FibonacciBackoffInterceptor cap 5); 9001 thrown immediately to the caller without retry. | Low. |
| E4 | A rogue `AccountAuthenticator` issues a fake access token + tricks the SyncAdapter into syncing the wrong account. | The SyncAdapter reads its account from the system, not from a user-supplied source. | Low. |
| E5 | Another app binds `ProtonSyncService` or `ProtonAuthenticatorService` and drives a sync or an authenticator call under our uid. | Both services are `android:exported="false"` (the system binds them as the system uid, which is exempt); `ProtonSyncService.onBind` hands out the binder only for the `android.content.SyncAdapter` action. Asserted by `verifyManifestInvariants` on every `assembleRelease` and in CI, and by `ProtonSyncServiceTest`. | Low. |
| E6 | A sync still running when its Android account is removed writes mapping rows, a merge base or a refreshed token after the wipe; the next sign-in, possibly another account, inherits them. | Removing the account retires the run: its job is cancelled, its ticket no longer holds, the write engine records nothing more (also in its one non-cancellable write), the adapter records no result, and the wipe runs again when a run that outlived the wait ends (ADR-0029 rule 4; ADR-0004, 2026-12-24). | Low. The retirement is kept in memory: the app is one process and a run does not outlive it. |

---

## 5. Specific narratives

### 5.1 The MITM-on-modulus narrative (S2)

An attacker who controls the network AND can mint a TLS cert
trusted by Android (a state-level CA compromise or a malicious
enterprise CA installation) could attempt to return a backdoored
`Modulus` value on `/auth/info`. SRP's security depends on the
modulus being prime + correctly structured; a malicious modulus
leaks the verifier with high probability.

**Mitigation active**: the ADR-0014 pinned Proton SRP signing
key is shipped as `proton_srp_signing_key.asc` in `:core:crypto`
resources. `BouncyCastleProtonModulusVerifier` verifies the
modulus's OpenPGP cleartext-signed envelope against this key.
On `INVALID` (tampered modulus) or `NO_SIGNER_KEY` (resource
missing), login aborts. Validated against the live Proton API
on 2026-05-24 — the pinned key matches the key Proton uses to
sign the modulus in production.

### 5.2 The cross-app contact harvesting narrative (I5)

This is by design but worth surfacing: any app the user grants
`android.permission.READ_CONTACTS` to can read every contact
pcontacts writes to the system Contacts provider. SMS apps, dialers,
mail clients, social apps — every one of them gets the full set.

This is the same threat surface every account-syncing app has
(Google Contacts, Exchange, CardDAV clients, etc.). The user
opts into it explicitly when they install pcontacts and grants
READ_CONTACTS individually to each consuming app.

**No technical mitigation inside the app**. The whole point of the
app is to put contacts where other apps can use them. What the app
does do is make the exposure visible: the Privacy section lists the
user-installed and the OS-installed apps that hold `READ_CONTACTS`,
links to the system page where the permission can be revoked, and
explains (with a dedicated "De-Googled Android ROMs" screen, also
linked from the sign-in screen before the first sync) that on stock
Android the OS-installed set includes Google and OEM services the
user cannot remove. If you want decrypted contacts
that no other app can read, the right tool is Proton's own
Android Mail app's contact picker (which doesn't expose to
ContactsContract).

**What the list itself costs.** Android 11 and later hide other
apps from `getInstalledPackages()`, so listing the apps that hold
`READ_CONTACTS` needs `QUERY_ALL_PACKAGES`, which lets pcontacts see
every installed app. That inventory is itself sensitive: it can say
a lot about the device's owner. pcontacts reads it only to draw that
list, keeps no copy, never logs it and never sends it anywhere — it has no network path except Proton's API (and the
opt-in advisory check of ADR-0025, which sends only dependency
coordinates). The trade-off is deliberate: showing the exposure is
worth the permission, which F-Droid accepts; a Google Play listing
would need Play's separate review of `QUERY_ALL_PACKAGES`.

### 5.3 The lost-device narrative

User loses an unlocked device with the app in the foreground:

- The unlocked PGP user key may already be in heap (if a sync just
  ran). Plaintext vCards may still be in memory. Worst case window:
  the few seconds of an active sync run plus whatever the GC hasn't
  reclaimed.
- The sealed secrets are decryptable by any code running with our
  UID (the Keystore key answers to the UID) — so code with our
  package ID can read tokens + keyPassword. Mitigation: app-sandbox
  UID isolation.
- `RawContacts` rows are visible to every READ_CONTACTS-holding
  app on the device.

User loses a locked, screen-locked device:

- The secrets key `pcontacts.kekv1` lives in the Keystore, and the
  sealed values sit in the app's credential-encrypted storage, which
  Android (with file-based encryption, required since Android 10)
  opens only after the first unlock following a boot. So a
  powered-off / freshly-rebooted lost device protects the keyPassword
  via the lockscreen. The key itself asks for no user authentication:
  on a device that has been unlocked since boot, the lockscreen alone
  stands between a finder and the app.
- Bypass: a fingerprint / face-unlock spoof. We don't defend
  against that — the threat model is the device's lockscreen.

**Mitigation hook**: the user can sign out remotely from the
Proton web UI (revoke the session, or sign out of all devices).
The device's tokens stop working: the next refresh is refused
(400/401/422 `[V]`), the sync reports an auth error so the sync
framework stops trying, and a notification asks to sign in again
(D7; since 2.2.1 — earlier versions kept retrying). Revocation
cuts access to Proton only: `keyPassword` and the synced
contacts stay on the device, sealed and in the Contacts provider
respectively, until the app signs out or is uninstalled.

---

## 6. Mitigations summary

Implemented:
- SecretStore sealing every value under the Keystore AEAD key `pcontacts.kekv1` (no third-party crypto in the path).
- Durable logout: synchronous commit of the wipe, verified Keystore alias deletion, sign-out aborted and reported when either fails.
- `android:allowBackup="false"` + data_extraction_rules XML.
- DNS guard (`ProtonHostDnsGuard`), SPKI certificate pinning (`ProtonCertificatePins` — ISRG Root X1 + X2, release-gated).
- Per-Card signature verification with `is_verified=false` on failure
  (no silent drops).
- `caller_is_syncadapter=true` on every ContactsContract write URI.
- Delete-and-reinsert child Data rows (preserves aggregate user state).
- Single-flight `/auth/refresh` mutex; bounded retry (responseCount > 1 → null).
- Fibonacci backoff for 429 (cap 5 retries; a POST is not retried); Retry-After honoured, up to 30 s.
- 9001 surfaces as typed exception, never auto-retried.
- Custom Lint rules, run in every module: `PcontactsSensitiveLog`
  blocks `Log.*` / `println` outside the sanctioned bridge,
  `PcontactsSharedPreferences` blocks opening a preferences file outside
  `:core:storage`.
- Each secret sealed with its entry name as associated data; a token
  refresh that lands after sign-out writes nothing back; a sign-in left
  unfinished is wiped (2026-12-24).
- No redirect followed by either HTTP client.
- More than 10 deletions due at once held until the user confirms them
  (ADR-0017, 2026-12-24).
- `FLAG_SECURE` on the sign-in screen unless the user allows screenshots
  there; a nonce on the verification notification.
- ADR-0015 forbidden-dependency Gradle task wired into CI.
- R8 enabled for release builds with ProGuard rules covering BC, Room,
  Retrofit, kotlinx-serialization, ez-vcard, WorkManager,
  AbstractAccountAuthenticator, AbstractThreadedSyncAdapter.

Implemented (ADR-0017/0018):
- Outbox stores only `payload_hash` and metadata — no decrypted content
  at rest; re-fetches from ContactsContract on demand for each push.
- Signing key re-unlocked per sync run, not held between retries.
- Outbox wiped on logout alongside SecretStore and Room mapping
  (`LogoutOrchestrator` step 3).

Since delivered: instrumented ContactsContract tests on the API 26,
33 and 35 emulator pipeline, the reproducible-build gate (diffoscope),
the dependency vulnerability check (OWASP Dependency-Check, osv.dev since
2026-10-15), Compose UI tests for the
onboarding and settings screens (all in `.github/workflows/build.yml`),
the `verifyManifestInvariants` Gradle task that fails the build
when a merged manifest has `allowBackup` or `debuggable` set wrong,
and the license-compatibility check `:app:checkLicense` (POM licenses
against `config/allowed-licenses.json`), run in CI and before signing.

Deferred (tracked):
- Gradle dependency verification metadata (pinned checksums of every
  dependency).

Accepted residual risks:
- Enterprise-installed CAs on the device can still MITM if they
  chain to a trusted root outside ISRG. The SPKI pins reject
  non-ISRG chains, and Android 7+ user-installed CAs are not
  trusted by default (the platform default for targetSdk ≥ 24; the app
  ships no `network_security_config`).
- No defence against heap memory exfiltration on a rooted device.
- No defence against other READ_CONTACTS-holding apps reading
  synced contacts (by design).
- No defence against the user installing a malicious keyboard /
  IME / accessibility service that scrapes the lockscreen.

---

## 7. Reporting a security issue

Report privately, through either channel in
[`SECURITY.md`](../SECURITY.md): a GitHub security advisory
("Report a vulnerability" under the repository's **Security** tab,
visible only to the maintainer), or email to the maintainer at
**andrea.benetton@blueteam.ee** (also listed in the top-level
`NOTICE` file). Do NOT file a public issue or PR.

If a fix requires a coordinated disclosure, expect a 30-day
embargo from first acknowledgement; longer if multiple parties
are affected.
