# Architecture Decision Records

ADRs follow the [Michael Nygard format](https://cognitect.com/blog/2011/11/15/documenting-architecture-decisions). Each one captures one decision, with the context that motivated it, the chosen direction, the alternatives considered, and the consequences we accept.

Status values: **Proposed**, **Accepted**, **Superseded by NNNN**, **Deprecated**.

If a decision changes, do not edit the existing ADR — write a new one that supersedes it, and update the old one's status header. A decision that is clarified or made stricter, or whose text has fallen behind the code, gets a dated **Amendment** section appended to its ADR; the body above it is left as written, and the Status header and the index row carry the amendment dates. An amendment never loosens a decision.

## Index

| ADR | Title | Status |
|---|---|---|
| [0001](0001-license-gpl-3-only.md) | License — GPL-3.0-only | Accepted (amended 2026-12-24) |
| [0002](0002-native-kotlin-crypto.md) | Crypto strategy — native Kotlin (BouncyCastle + ported SRP/bcrypt-SHA512) | Accepted (clarified by 0019) |
| [0003](0003-distribution-fdroid-first.md) | Distribution — F-Droid first, sideload-friendly | Accepted |
| [0004](0004-account-authenticator-sync-adapter.md) | System integration — AccountAuthenticator + SyncAdapter (+ WorkManager) | Accepted (amended 2026-12-24) |
| [0005](0005-vcard-library-ezvcard.md) | vCard library — ez-vcard, no ical.js port | Accepted |
| [0006](0006-mvp-read-only-single-account.md) | MVP scope — read-only, single account | Superseded by ADR-0018 |
| [0007](0007-client-side-decryption-only.md) | Decrypt client-side only — never use server-side export | Accepted (amended 2026-12-24) |
| [0008](0008-room-mapping-database.md) | Local mapping store — Room for ProtonID ↔ RawContactID | Accepted (amended 2026-11-17, 2026-12-24) |
| [0009](0009-secrets-storage.md) | Secrets storage — Keystore AES-GCM (direct, since 2.0.0); durable wipe; no backup | Accepted (amended 2026-09-22, 2026-10-06, 2026-12-24) |
| [0010](0010-contactscontract-write-strategy.md) | ContactsContract write strategy — delete-and-reinsert child rows | Accepted (amended 2026-11-17, 2026-11-18, 2026-12-24) |
| [0011](0011-gradle-module-structure.md) | Gradle module structure — feature/core split | Accepted (amended 2026-12-24) |
| [0012](0012-http-stack-okhttp-retrofit.md) | HTTP stack — OkHttp + Retrofit, single-flight refresh | Accepted (amended 2026-12-24; sign-in flow and client version: 0028) |
| [0013](0013-crypto-test-vectors.md) | Crypto correctness — capture vectors from `@protontech/crypto` once | Accepted (amended 2026-12-24) |
| [0014](0014-modulus-pinning.md) | SRP modulus pinning — verify each modulus against Proton's signing key | Accepted |
| [0015](0015-no-telemetry-no-google-services.md) | No telemetry, no Google Services, no proprietary deps | Accepted (amended 2026-09-22, 2026-12-24) |
| [0016](0016-no-accountmanager-token-retrieval.md) | No AccountManager token retrieval — getAuthToken returns re-auth intent | Accepted (amended 2026-12-24) |
| [0017](0017-bidirectional-sync-scope-and-policies.md) | Bidirectional sync — scope and policies | Accepted (amended 2026-09-22, 2026-10-01, 2026-10-07, 2026-10-14, 2026-10-15, 2026-11-17, 2026-11-18, 2026-12-24, 2026-12-27) |
| [0018](0018-scope-expansion-bidirectional-sync.md) | Scope expansion — bidirectional sync (supersedes ADR-0006) | Accepted (amended 2026-09-22, 2026-09-24, 2026-12-24) |
| [0019](0019-human-verification-webview-flow.md) | Human-verification (9001) handled via in-app WebView | Accepted (amended 2026-12-24) |
| [0020](0020-multi-key-decrypt-user-and-address-keys.md) | Decrypt path tries all unlocked user + address keys | Accepted (amended 2026-09-22, 2026-10-06, 2026-11-17, 2026-11-18, 2026-12-24) |
| [0021](0021-send-via-proton-mail-chip.md) | "Send via Proton Mail" custom data row + intent contract | Accepted |
| [0022](0022-contactsprovider-authoritative-self-healing.md) | ContactsProvider is authoritative — sync metadata self-heals | Accepted (amended 2026-09-22, 2026-09-24, 2026-12-24) |
| [0023](0023-one-way-contact-enrichment-into-proton.md) | One-way contact enrichment — pull linked accounts' fields into Proton | Accepted (amended 2026-09-22, 2026-09-24, 2026-10-15; narrowed by 0026) |
| [0024](0024-dependency-audit-snapshot-in-the-app.md) | The app ships a build-time dependency audit snapshot; no runtime lookup by default | Accepted (amended 2026-09-22, 2026-10-15) |
| [0025](0025-opt-in-runtime-advisory-check.md) | Opt-in runtime advisory check of the shipped artifacts against osv.dev | Accepted (amended 2026-12-24) |
| [0026](0026-move-orphan-phone-contacts-into-proton.md) | Orphan "PHONE" contacts may be moved into the Proton account, on confirmation | Accepted (amended 2026-09-24, 2026-10-01, 2026-12-24) |
| [0027](0027-group-membership-write-back.md) | Group membership changed on the phone is pushed to Proton | Accepted (amended 2026-12-24) |
| [0028](0028-session-first-sign-in-current-client-version.md) | Sign-in opens an unauthenticated session first and identifies as a current Proton client | Accepted (amended 2026-12-24) |
| [0029](0029-crash-consistency-and-recoverable-sync.md) | Crash consistency — unknown state never authorises a destructive step | Accepted (amended 2026-12-27) |

## Template

See [`template.md`](template.md) for new ADRs.

## Conventions

- ADR filenames: `NNNN-kebab-case-title.md`, four-digit zero-padded sequence.
- Number is permanent; never reuse a number, even if an ADR is deprecated.
- Keep an ADR to ~1 page. If it grows, the decision is probably two decisions.
- Cite Proton/WebClients source paths with the commit hash pinned in [`docs/API_RESEARCH.md`](../API_RESEARCH.md).
- Use the verification markers from the implementation plan when relevant: `[V]` verified, `[U]` unverified, `[A]` assumption, `[D]` discouraged.
