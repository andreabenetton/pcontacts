# ADR-0012: HTTP stack — OkHttp + Retrofit, single-flight refresh, Fibonacci backoff

- **Status:** Accepted (amended 2026-12-24 — what the client does now; sign-in flow and client version: ADR-0028)
- **Date:** 2026-05-22
- **Deciders:** project owner
- **Related:** ADR-0014

## Context

The Proton API requires a non-trivial HTTP pipeline:

1. **Default headers** on every request: `accept: application/vnd.protonmail.v1+json` `[V]`, `x-pm-appversion: <client>@<semver>` `[V]` (validated: `android-mail@3.0.12` accepted 2026-05-24), `x-pm-uid` (after login) `[V]`, `Authorization: Bearer <AccessToken>` (after login) `[V]`, optional `x-pm-locale`.
2. **401 → single-flight refresh.** The web client (`packages/shared/lib/api/helpers/refreshHandlers.ts`) ensures only one refresh fires per UID despite concurrent failures, with a 15-second cross-tab lock and ~50 ms post-refresh delay. We mirror this on Android: a mutex around `POST auth/refresh`, retry the original request once on success, surface a re-auth UI on failure.
3. **429 → Fibonacci backoff** honoring `Retry-After`. `auth` endpoint suppresses 429 handling (`ignoreHandler`) — we mirror.
4. **9001 (human verification challenge).** Surface to UI; never auto-loop. Append `x-pm-human-verification-token` + `*-type` headers on the replayed request after the user solves the challenge.
5. **Certificate pinning** (ADR-0014 covers the modulus signing key; this ADR covers SPKI pinning of the api.proton.me TLS chain).

The library options:

- **OkHttp + Retrofit + kotlinx.serialization** — the canonical Android stack. Interceptor model handles the above patterns directly.
- **Ktor client** — pure Kotlin, multiplatform. Solid but slightly less mature interceptor primitives on Android and less ecosystem tooling (e.g. `MockWebServer` story is weaker).

We pick OkHttp + Retrofit because the interceptor + `EventListener` model matches the web client's request-lifecycle hooks closely, and `MockWebServer` is the best-in-class HTTP fixture tool.

## Decision

Use **OkHttp 4.x + Retrofit 2.x + kotlinx.serialization** in `:core:proton-api`.

**Single `OkHttpClient` instance** (per `Account`), built with:

```
.addInterceptor(HeaderInterceptor)         // accept, x-pm-appversion, x-pm-locale
.addInterceptor(AuthInterceptor)           // x-pm-uid, Authorization (when present)
.addInterceptor(HumanVerificationInterceptor) // x-pm-human-verification-* (when present)
.addInterceptor(LoggingInterceptor.redacting()) // bodies elided on /auth and /contacts/*
.addNetworkInterceptor(RetryInterceptor)   // 429 Fibonacci backoff
.authenticator(RefreshAuthenticator)       // 401 → single-flight refresh
.certificatePinner(ProtonCertPinner)       // SPKI pins for api.proton.me
.connectTimeout(15, SECONDS)
.readTimeout(30, SECONDS)
.callTimeout(60, SECONDS)
.build()
```

**`RefreshAuthenticator`:**

- Uses a per-UID `Mutex` so concurrent 401s collapse to one refresh.
- On `POST auth/refresh` success: update tokens via `SecretStore`, sleep 50 ms (matches web client's cookie-propagation pause), return new `Request` with the rotated `Authorization` header.
- On refresh failure: clear session, surface a re-auth signal via a `MutableSharedFlow<AuthEvent>` collected by `:feature:onboarding`.

**`RetryInterceptor` (429):**

- Honor `Retry-After` header if present.
- Otherwise, Fibonacci backoff sequence (1s, 1s, 2s, 3s, 5s, 8s, 13s; cap at 30s) up to 7 attempts.
- Skip retry for the `/auth` endpoint family (matches `ignoreHandler` in `refreshHandlers.ts`).

**`HumanVerificationInterceptor`:**

- Detects `9001` JSON error code in response body.
- Surfaces a `HumanVerificationChallenge` event to the UI (with the embedded HV URL / method / token).
- Does **not** auto-replay; waits for the UI to call `submitChallengeToken(token, type)` then attaches headers on the next request.

**`LoggingInterceptor` redaction:**

- Body logging entirely disabled for paths matching `/auth*`, `/contacts/v4/contacts*`, `/users`, `/keys*`.
- Header logging strips `Authorization`, `x-pm-uid`, `x-pm-human-verification-token`.
- Disabled by default in release builds (controlled by `BuildConfig.HTTP_LOGS`).

**Retrofit service interfaces** are Kotlin `interface` with `suspend fun` methods returning the response DTO directly. Errors throw `ProtonApiException` with code + class + URL, never with body content.

## Alternatives considered

- **Ktor client.** Rejected — same capability, weaker testing story for our use case.
- **Roll a thin HTTP client over `HttpURLConnection`.** Rejected — would re-implement Retry/Refresh/Auth/Pinning poorly.
- **No interceptors; do it all in Retrofit converters.** Rejected — wrong layer; converters don't see retries.

## Consequences

- The HTTP layer is a single `:core:proton-api` module with a clean test surface (MockWebServer + recorded JSON fixtures).
- Every authenticated request goes through both `AuthInterceptor` and `RefreshAuthenticator` — token rotation is transparent to callers.
- 9001 challenges always require a user-in-the-loop. Periodic background sync that hits a challenge will fail this run and surface a notification asking the user to open the app and solve the challenge.
- Certificate pins are baked into the build (BuildConfig). Pin rotation requires an app update; we ship two pins (current + backup) to avoid bricking on rotation.

## Validation

- MockWebServer test: 401 response triggers one `auth/refresh` then retries the original request once. Two concurrent 401s trigger exactly one refresh.
- MockWebServer test: 429 with `Retry-After: 5` waits ~5 s and retries; without `Retry-After` it follows the Fibonacci sequence.
- MockWebServer test: 9001 surfaces a `HumanVerificationChallenge` event and does not auto-replay.
- Log scrape test: under `assembleDebug`, run a sync against MockWebServer, capture `Log.*` output, assert no `Bearer`/`Password`/`Signature`/JSON-body strings appear.
- Pinning test: a MockWebServer with a wrong leaf SPKI is rejected at the TLS layer.

## Implementation status

Shipped:

- `OkHttpClientFactory.create(config, session, authenticator?)` — the single OkHttp constructor in the codebase. Two-stage instantiation in `ProtonApiFactory` keeps the `/auth/refresh` call itself OUT of the authenticator chain (no recursion).
- `HeadersInterceptor` (accept, x-pm-appversion, x-pm-locale) + `AuthInterceptor` (x-pm-uid, Authorization).
- `ProtonHostDnsGuard` — DNS resolver that refuses non-`*.proton.me` hosts (localhost allowed for MockWebServer tests). 7 tests including lookalike-domain rejection.
- `ProtonCertificatePins` — `CertificatePinner` driven by `/proton_certificate_pins.txt` on the classpath. Resource file is committed with two ISRG root pins (Root X1 RSA + Root X2 EC), captured 2026-05-24 and cross-verified against the live `api.proton.me` chain. Root-level pinning survives leaf (~90-day) and intermediate rotations; breaks only if Proton migrates away from the ISRG CA entirely.
- `RefreshingAuthenticator` + `TokenRefresher` — 401 → `/auth/refresh` → retry. Single-flight via `ReentrantLock`; bounded retry (`responseCount > 1 → null`) prevents loops. Persistence callbacks (refresh_token getter + onTokensRefreshed) keep :core:proton-api independent of :core:storage. 5 + 2 tests.
- `FibonacciBackoffInterceptor` — 429 with 1s/2s/3s/5s/8s schedule (cap 5 retries), `Retry-After` honoured. Application-layer interceptor (network interceptors must proceed exactly once; can't retry). 5 tests.
- `HumanVerificationInterceptor` — peeks JSON response body for `"Code":9001`, throws `HumanVerificationRequiredException` (extends `IOException` so Retrofit propagates it from suspend functions). 4 tests including non-JSON-body bypass.
- Settings UI carries Sign Out + Sync Now actions; the SyncAdapter maps `HumanVerificationRequiredException` and `DecryptUnavailableException` to `syncResult.stats.numAuthExceptions` so the sync framework stops retrying.

Deferred:

- `LoggingInterceptor` with body redaction (the custom `PcontactsSensitiveLog` Lint rule already covers the static-call surface).
- `BuildConfig.PROTON_SRP_KEY_FINGERPRINT` for the cert-pin-rotation companion to ADR-0014.
- Captcha / human-verification submission UI — delivered by ADR-0019 (in-app WebView + `HumanVerificationHeadersInterceptor`); closed.

## Amendment (2026-12-24): what the client does now

1. **Client version and sign-in flow are ADR-0028's.** The app sends `android-mail@7.12.14` on
   an unauthenticated session opened first; the `3.0.12` value in §Context is history.
2. **No redirect is followed** (`followRedirects(false)`, `followSslRedirects(false)`). The DNS
   guard is never asked about an IP-literal target, so a redirect to one would have left
   `*.proton.me` unchecked; a 3xx now fails the call. `[A]` Proton's API answers none on the
   paths this app calls.
3. **A failure that is not I/O fails the call, not the process.** `NonIoFailureGuard` is the
   first interceptor: an exception inside the chain that is not an `IOException` (the secret
   store, the Keystore) becomes one. OkHttp rethrows anything else on its own thread.
4. **Warnings reach the log.** The interceptors and the authenticator log through the
   process-wide sink of `:core:logging`, redacted as every record is (ADR-0015).
5. **A POST is not retried on 429**, and no single wait, `Retry-After` included, exceeds 30 s.
6. **A second `OkHttpClient` exists** in `:core:advisories`, for the opt-in check of ADR-0025;
   it resolves `api.osv.dev` only and follows no redirect either. `OkHttpClientFactory` is no
   longer the only constructor in the codebase; it is the only one for Proton.
