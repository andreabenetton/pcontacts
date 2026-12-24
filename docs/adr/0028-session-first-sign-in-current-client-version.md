<!--
  SPDX-License-Identifier: GPL-3.0-only
  SPDX-FileCopyrightText: 2026 pcontacts contributors
-->

# ADR-0028: Sign-in opens an unauthenticated session first and identifies as a current Proton client

- **Status:** Accepted (amended 2026-12-24 — a user's account with post-quantum keys signs in)
- **Date:** 2026-12-23
- **Deciders:** project owner
- **Related:** ADR-0012 (HTTP stack), ADR-0019 (human verification), ADR-0009 (secrets storage)

## Context

Sign-in used to send `core/v4/auth/info` with no session at all. Proton's server accepts that
only from `android-mail@2.0.0`–`3.0.12` (`[V]` live 2026-07-28); any newer version gets 401, so
the app was pinned to `3.0.12` (`docs/API_RESEARCH.md` §2).

Proton's current clients open an unauthenticated session before anything else. `[V]` WebClients
(commit pinned in `docs/API_RESEARCH.md`): `createSession` is `POST auth/v4/sessions`
(`packages/shared/lib/api/auth.ts`); `packages/shared/lib/unauthApi/unAuthenticatedApi.ts` sends
it with the header `x-enforce-unauthsession: true` and no body, reads `UID` and `AccessToken`
from the answer, and sends every later request on that UID until `auth` signs the same session
in. After a failed `auth` it keeps the session; it replaces, never refreshes, one that expired.

Proton treats a session of the old version as outdated. `[V]` live 2026-12-23, same account,
`GET auth/v4/sessions`: a session opened as `android-mail@3.0.12` reports `PgpV6Capable: false`,
one opened as `android-mail@7.12.14` reports `true`. `[V]` WebClients
`usePostQuantumOptInAvailability.ts` withholds the post-quantum opt-in while any session reports
`false`, and one user who opted in could not sign in again (issue #112). `[U]` whether Proton
refuses an outdated client on such an account.

`[V]` live 2026-12-23:

| Request | `android-mail@3.0.12` | `android-mail@7.12.14` |
|---|---|---|
| `POST auth/v4/sessions`, no header | 422 Code 8004 | 200 |
| `POST auth/v4/sessions`, with the header | 200 | 200 |
| `auth/info` on that session | 200 | 200 |
| `auth`, `auth/2fa`, `users`, `keys/salts` on it | not tried | 200; `auth` returns the same UID with a new access token |

## Decision

Every sign-in first opens an unauthenticated session (`POST auth/v4/sessions` with
`x-enforce-unauthsession: true`), sends `auth/info` and `auth` on it, and the app identifies as
`android-mail@7.12.14`, the Proton Mail for Android release current on 2026-12-23.

The unauthenticated session lives in memory only; nothing reaches the `SecretStore` before `auth`
succeeds, as before. It is reused while the sign-in screen is open (wrong password, captcha
retry), and replaced once when `auth/info` answers 401 on it. Its refresh token is not kept. No
device fingerprint is sent: the challenge payload stays empty (`[V]` accepted live).

## Alternatives considered

- **Stay on the direct flow and `3.0.12`.** Sessions stay flagged outdated, users cannot opt in to
  post-quantum keys while signed in, and the window can close without notice.
- **Open the session but keep `3.0.12`.** Works today (`[V]`), but the session is still outdated.
- **An own client identifier.** `[V]` Proton rejects client ids it does not know
  (`docs/API_RESEARCH.md` §2).

## Consequences

- One more request per sign-in, to `*.proton.me` like the others (ADR-0015).
- The version sent is no longer a frozen value at the top of a legacy window. When Proton stops
  accepting it (Code 5003, already told apart by `AppVersionRejectionInterceptor`), a release
  with a newer value is needed; the daily API canary signs in with the same code and reports it.
- A session signed in before the update keeps working, and nobody has to sign in again: `[V]` live
  2026-12-23, a session opened by 2.6.2 synced with the new version and Proton then listed that
  same session as `PgpV6Capable: true`.
- `[A]` An account with post-quantum keys signs in: not validated, no such account is at hand.

## Validation

`ProtonAuthApiTest` (path, header, no body, no credentials) and `SrpLoginOrchestratorTest` (the
session is opened first, reused, replaced on 401). `LiveProtonLoginTest` and the daily canary run
the same flow against the live API. A 401 from `auth/info` on a fresh session, or Code 5003,
forces a revisit.

## Amendment (2026-12-24): a user's account with post-quantum keys signs in

§Consequences leaves one assumption open: "`[A]` An account with post-quantum keys signs in: not
validated, no such account is at hand." A user reported on issue #112 on 2026-12-24 that, with
2.7.0 installed and Proton Sentinel on, they turned post-quantum encryption on; pcontacts asked
to sign in again, and the sign-in worked first time. Up to 2.6.2 the same opt-in had ended in a
failed sign-in for other users (#112, #120).

So the assumption holds on one account that is not the project's: `[V]` by that report, for
sign-in with 2.7.0. Still open: `[A]` the same on an account of the project's own, and what the
other users who reported the failure see with 2.7.0. Reading and writing cards under a v6 key is
covered by the captured vectors (ADR-0013, ADR-0020), not by a live account of ours.
