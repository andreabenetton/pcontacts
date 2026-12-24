// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.sync.auth

import io.pcontacts.core.crypto.bcrypt.ComputeKeyPassword
import io.pcontacts.core.crypto.openpgp.BouncyCastleKeyUnlock
import io.pcontacts.core.crypto.openpgp.BouncyCastleOpenPgpService
import io.pcontacts.core.crypto.openpgp.KeyUnlockException
import io.pcontacts.core.crypto.srp.BouncyCastleProtonModulusVerifier
import io.pcontacts.core.crypto.srp.ProtonModulusEnvelope
import io.pcontacts.core.crypto.srp.ProtonModulusVerification
import io.pcontacts.core.crypto.srp.ProtonModulusVerifier
import io.pcontacts.core.crypto.srp.SrpClient
import io.pcontacts.core.crypto.srp.SrpProof
import io.pcontacts.core.logging.Logger
import io.pcontacts.core.logging.NoOpSink
import io.pcontacts.core.logging.RedactingLogger
import io.pcontacts.core.proton.api.InMemorySession
import io.pcontacts.core.proton.api.auth.AuthRequest
import io.pcontacts.core.proton.api.auth.AuthResponse
import io.pcontacts.core.proton.api.auth.InfoRequest
import io.pcontacts.core.proton.api.auth.InfoResponse
import io.pcontacts.core.proton.api.auth.ProtonAuthApi
import io.pcontacts.core.proton.api.auth.TwoFactorRequest
import io.pcontacts.core.proton.api.http.AppVersionRejectedException
import io.pcontacts.core.proton.api.http.HumanVerificationRequiredException
import io.pcontacts.core.proton.api.http.ProtonApiException
import io.pcontacts.core.proton.api.httpStatusCode
import io.pcontacts.core.proton.api.users.KeySaltDto
import io.pcontacts.core.proton.api.users.ProtonUsersApi
import io.pcontacts.core.proton.api.users.UserDto
import io.pcontacts.core.proton.api.users.UserKeyDto
import io.pcontacts.core.sync.contacts.decrypt.UserKeyPassphrases
import io.pcontacts.core.sync.contacts.protonCodeOf
import kotlinx.coroutines.CancellationException
import retrofit2.HttpException
import java.io.IOException
import java.math.BigInteger
import java.util.Base64

/**
 * Coordinates one SRP login attempt end-to-end: open an unauthenticated
 * session (ADR-0028), fetch `auth/info` on it,
 * derive `x`, run client-side SRP, post `auth`, validate `ServerProof`,
 * persist tokens, and signal whether a 2FA challenge is outstanding.
 *
 * Inputs are intentionally injectable so unit tests can:
 *   - point `api` at MockWebServer
 *   - hand `srp` a deterministically seeded `SecureRandom`
 *   - swap in `InMemorySecretStore` / `InMemorySession`
 *   - bypass server-proof verification with `serverProofVerifier`
 *     when the test would otherwise have to mirror the entire SRP
 *     server-side computation
 *
 * Verification markers across this file:
 *   `[V]` endpoint paths, DTO shapes, two-factor bit semantics,
 *         SRP `x` derivation, ChallengePayload (empty map accepted),
 *         modulus OpenPGP envelope + signature verification.
 *         All validated against live Proton API on 2026-05-24.
 */
class SrpLoginOrchestrator(
    private val api: ProtonAuthApi,
    private val usersApi: ProtonUsersApi,
    private val srp: SrpClient,
    private val secretStore: io.pcontacts.core.storage.SecretStore,
    private val session: InMemorySession,
    /**
     * Hook for tests. Production code uses the SrpClient-backed
     * constant-time verifier. Tests that don't mirror the full SRP server
     * pass `{ _, _ -> true }`.
     */
    private val serverProofVerifier: (server: ByteArray, expected: ByteArray) -> Boolean = srp::verifyServerProof,
    /**
     * ADR-0014 — verifies the OpenPGP detached signature on the SRP
     * Modulus. Default loads Proton's pinned public key from the
     * classpath (`proton_srp_signing_key.asc`). On `NO_SIGNER_KEY`
     * (resource missing or unparseable), login aborts — the key is
     * committed and must load successfully in production builds.
     * Tests inject `NoOpProtonModulusVerifier`.
     */
    private val modulusVerifier: ProtonModulusVerifier = BouncyCastleProtonModulusVerifier(
        pinnedPublicKeyArmored = BouncyCastleProtonModulusVerifier.loadPinnedKeyFromClasspath()
    ),
    private val logger: Logger = RedactingLogger(tag = "SrpLogin", sink = NoOpSink),
    /**
     * Whether the derived key password opens the primary user key (armored). Checked before it
     * is stored, as the web client does at sign-in (`[V]` loginHelper.handleUnlockKey); without
     * it a wrong key password only showed as KEY_UNLOCK_FAILED on every sync (issue #65).
     * Tests that fake the key pass `{ _, _ -> true }`.
     */
    private val primaryKeyOpens: (armoredKey: String, keyPassword: CharArray) -> Boolean = { key, keyPassword ->
        opensWithBouncyCastle(key, keyPassword, logger)
    }
) {

    @Volatile private var lastUsername: String? = null

    /**
     * `/auth`'s access token carries `scope=self` only when 2FA is required;
     * `scope=full` (needed for `/users`) lands only after `/auth/2fa` succeeds.
     * So when 2FA is required we stash a private copy of the user's password,
     * defer the keyPassword derivation, and finish it inside
     * `submitTwoFactorCode` — at which point the scope has been promoted and
     * `/users` no longer returns 403.
     *
     * The stash is zeroed on success, on 2FA rejection, and on any new
     * `login()` attempt. It is the only place the password lingers past
     * `login()` returning; on process death the GC drops it without zeroing
     * (acceptable — process memory is wiped).
     */
    @Volatile private var pendingTwoFactorPassword: CharArray? = null

    /** `/auth` said PasswordMode 2: the key password comes from the second password. */
    @Volatile private var twoPasswordMode = false

    /** True once keyPassword is persisted: [abort] then keeps the persisted session. */
    @Volatile private var completed = false

    // Set by [abort]; under [stateLock] with the write of the key password, so a sign-in the user
    // left while its last step ran stores nothing after the wipe.
    @Volatile private var aborted = false
    private val stateLock = Any()

    private sealed interface Step<out T> {
        data class Ok<T>(val value: T) : Step<T>

        // Carries any terminal LoginResult — Failed, HumanVerificationRequired,
        // or any future early-exit variant — so callers can bubble it up via
        // `orReturn { return it }` from `loginInternal`.
        data class Abort(val result: LoginResult) : Step<Nothing>
    }

    private inline fun <T> Step<T>.orReturn(block: (LoginResult) -> Nothing): T = when (this) {
        is Step.Ok -> value
        is Step.Abort -> block(result)
    }

    private data class VerifiedModulus(val n: BigInteger, val nBytesLE: ByteArray, val padLen: Int)

    suspend fun login(username: String, password: CharArray): LoginResult = try {
        loginInternal(username, password)
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        // The last net (review 2026-12-24): an `auth/info` answer whose modulus, salt or
        // ephemeral does not decode, or a secret-store write that fails. Nothing caught them,
        // and the exception took the app down from the view model's coroutine.
        logger.error(t) { "sign-in failed outside its steps (${typesOf(t)})" }
        try {
            clearHalfSession()
        } catch (e: RuntimeException) {
            // The store itself may be what failed.
            logger.warn(e) { "half session could not be cleared from the store" }
            session.update(uid = null, accessToken = null)
        }
        LoginResult.Failed(reason = "sign_in_failed")
    } finally {
        password.fill('\u0000')
    }

    // The returns mirror the SRP phases (info, auth version, modulus, proof, auth,
    // 2FA branch, key-derivation). Collapsing them buries the protocol shape.
    @Suppress("ReturnCount")
    private suspend fun loginInternal(username: String, password: CharArray): LoginResult {
        logger.info { "login: getInfo user=<redacted>" }
        lastUsername = username
        completed = false
        aborted = false
        twoPasswordMode = false
        clearPendingTwoFactorPassword()   // drop any stash from a prior attempt

        val info = fetchInfo(username).orReturn { return it }
        // [V] @protontech/crypto srp passwords.ts hashes versions 3 and 4 alike (ours); 0-2
        // hash differently, 0 meaning "try 2, 1, 0" (getAuthVersionWithFallback). The web
        // client upgrades such an account to 4 at sign-in (finalizeLogin, authVersion <
        // AUTH_VERSION). A proof from our hash could only be refused as a wrong password.
        if (info.version < MIN_AUTH_VERSION) {
            logger.warn { "auth/info Version ${info.version} predates 3 — sign in on proton.me first" }
            return LoginResult.Failed(reason = "auth_version_legacy")
        }
        val mod = decodeAndVerifyModulus(info).orReturn { return it }
        val proof = computeSrpProof(password, info, mod).orReturn { return it }
        val authResp = submitAuthAndVerifyProof(username, info, proof, mod.padLen).orReturn { return it }

        secretStore.setUid(authResp.uid)
        secretStore.setTokens(authResp.accessToken, authResp.refreshToken)
        session.update(uid = authResp.uid, accessToken = authResp.accessToken)

        // [V] PASSWORD_MODE.TWO_PASSWORD = 2 (packages/shared/lib/constants.ts).
        twoPasswordMode = authResp.passwordMode == PASSWORD_MODE_TWO_PASSWORD
        // [V] TwoFactor bit semantics from packages/shared/lib/authentication/twoFactor.ts.
        val needsTwoFactor = authResp.twoFactor and TWO_FACTOR_TOTP_BIT != 0
        if (needsTwoFactor) {
            // Stash a private copy of the password; submitTwoFactorCode will
            // consume it to finish keyPassword derivation once /auth/2fa has
            // promoted the access token from scope=self to scope=full. In
            // two-password mode the login password opens nothing: no stash.
            if (!twoPasswordMode) pendingTwoFactorPassword = password.copyOf()
            return LoginResult.TwoFactorRequired(uid = authResp.uid, username = username)
        }
        if (twoPasswordMode) return LoginResult.SecondPasswordRequired(uid = authResp.uid, username = username)

        // No 2FA — access token already carries scope=full; derive now. A 9001
        // here is resumed by re-running login: the caller still holds the password.
        return finishKeyDerivation(password, authResp.uid, username, LoginResult.HvStage.CREDENTIALS)
    }

    /**
     * Runs `/users` + `/keys/salts`, computes bcrypt-SHA512(password, salt),
     * and persists the result. Maps all failure modes to a typed
     * `LoginResult`. On non-HV failure also clears the half-written session
     * tokens so the next sync doesn't fire a misleading KEY_PASSWORD_MISSING
     * notification.
     */
    private suspend fun finishKeyDerivation(
        password: CharArray,
        uid: String,
        username: String,
        stage: LoginResult.HvStage
    ): LoginResult = try {
        if (!deriveAndPersistKeyPassword(password)) throw CancellationException("the sign-in was left")
        LoginResult.Success(uid = uid, username = username)
    } catch (e: HumanVerificationRequiredException) {
        logger.warn { "key-derivation step returned 9001 — human verification required" }
        verificationResult(e, uid, username, stage).also { if (it is LoginResult.Failed) clearHalfSession() }
    } catch (e: CancellationException) {
        throw e
    } catch (expected: KeyPasswordRejectedException) {
        keyPasswordRejected(uid, username)
    } catch (expected: KeySaltMissingException) {
        logger.warn { "primary key has no KeySalt — refused rather than storing the password" }
        clearHalfSession()
        LoginResult.Failed(reason = "key_salt_missing", uid = uid, username = username)
    } catch (t: Throwable) {
        // Which call Proton refused and how: without it a report cannot be told apart (issue #112).
        val endpoint = (t as? HttpException)?.response()?.raw()?.request?.url?.encodedPath
        val detail = (t as? UnusableKeyListException)?.detail ?: answerDetail(t, protonCodeIn(t), endpoint)
        logger.error(t) { "key-derivation step failed ($detail)" }
        secretStore.setUid(null)
        secretStore.setTokens(null, null)
        session.update(uid = null, accessToken = null)
        LoginResult.Failed(
            reason = "key_derivation_failed",
            uid = uid,
            username = username,
            detail = detail
        )
    }

    /**
     * The derived key password does not open the primary key. In two-password mode the second
     * password was wrong: the session stays and the user tries again (`[V]` the web client stays
     * on its unlock step, "Incorrect second password"). Otherwise the login password signed in
     * but cannot open the keys; the half session goes, as for any failed key derivation.
     */
    private fun keyPasswordRejected(uid: String, username: String): LoginResult.Failed {
        if (twoPasswordMode) {
            logger.warn { "second password does not open the primary key" }
            return LoginResult.Failed(reason = "second_password_rejected", uid = uid, username = username)
        }
        logger.warn { "login password does not open the primary key" }
        clearHalfSession()
        return LoginResult.Failed(reason = "key_unlock_failed", uid = uid, username = username)
    }

    /**
     * A 9001 as the caller must treat it. With a captcha URL the in-app WebView answers it
     * (ADR-0019). Without one, when Proton names what it wants instead — `[V]` WebClients
     * `HumanVerificationMethodType`: `ownership-email`, `ownership-sms`, `session-notification`;
     * `[A]` what an account with Proton Sentinel gets (issue #112) — this app cannot answer it:
     * fail closed with the names, so the user is told. No URL and no names stays as it was.
     */
    private fun verificationResult(
        e: HumanVerificationRequiredException,
        uid: String? = null,
        username: String? = null,
        stage: LoginResult.HvStage = LoginResult.HvStage.CREDENTIALS
    ): LoginResult {
        if (e.verificationUrl != null || e.methods.isEmpty()) {
            return LoginResult.HumanVerificationRequired(e.verificationUrl, uid, username, stage)
        }
        val methods = e.methods.joinToString(", ")
        logger.warn { "9001 offers no captcha (methods: $methods) — this app cannot answer it" }
        return LoginResult.Failed(
            reason = "verification_unsupported",
            uid = uid,
            username = username,
            detail = methods
        )
    }

    private fun clearHalfSession() {
        secretStore.setUid(null)
        secretStore.setTokens(null, null)
        session.update(uid = null, accessToken = null)
    }

    private fun clearPendingTwoFactorPassword() {
        pendingTwoFactorPassword?.fill('\u0000')
        pendingTwoFactorPassword = null
    }

    /**
     * The user left the flow before it finished (cancelled the code
     * screen, closed the activity): the stashed password is zeroed at
     * once and the half-established session — `/auth` already persisted
     * tokens — is wiped from the store and the session object. After a
     * completed login whose Android account exists ([accountRegistered])
     * this is a no-op for the persisted secrets. A completed login that
     * never got its account (Back between the last step and the account
     * being added) is wiped like a half one, key password included:
     * nothing would ever use or remove it (review 2026-12-24).
     */
    fun abort(accountRegistered: Boolean = true) = synchronized(stateLock) {
        aborted = true
        clearPendingTwoFactorPassword()
        if (!(completed && accountRegistered)) {
            secretStore.setUid(null)
            secretStore.setTokens(null, null)
            secretStore.setKeyPassword(null)
        }
        session.clear()
        completed = false
    }

    /**
     * Resumes a login that a 9001 interrupted after `/auth/2fa` had
     * accepted the code (`HvStage.KEY_DERIVATION`): the stashed password
     * is used once more for `/users` + `/keys/salts`, then zeroed. `[U]`
     * Proton honouring the verification token on those calls for the
     * same session is unvalidated live; a second 9001 fails closed.
     */
    suspend fun retryKeyDerivation(): LoginResult {
        val uid = session.uid()
        val username = lastUsername ?: ""
        if (uid.isNullOrBlank()) return LoginResult.Failed(reason = "no_session")
        val pending = pendingTwoFactorPassword
            ?: return LoginResult.Failed(reason = "unexpected_state", uid = uid, username = username)
        val result = try {
            finishKeyDerivation(pending, uid, username, LoginResult.HvStage.KEY_DERIVATION)
        } finally {
            clearPendingTwoFactorPassword()
        }
        return if (result is LoginResult.HumanVerificationRequired) {
            logger.warn { "key derivation returned 9001 again after verification — failing closed" }
            LoginResult.Failed(reason = "verification_rejected", uid = uid, username = username)
        } else {
            result
        }
    }

    /**
     * An HTTP status means Proton answered — a rejection, never a
     * connectivity problem; only a transport failure (no status) may
     * surface as one. On 401 the auth session itself is gone (`[A]`
     * e.g. the attempt limit) so retrying this session cannot succeed:
     * fail closed to a fresh sign-in and drop the stashed password.
     * Other 4xx keep the stash so the user can retry on the same
     * screen (`[V]` wrong TOTP → HTTP 422, validated against live
     * Proton account 2026-09-05; retry-then-success also validated).
     */
    private fun classifyTwoFactorFailure(
        t: Throwable,
        uid: String,
        username: String
    ): LoginResult.Failed {
        val httpCode = t.httpStatusCode()
        val reason = when {
            t is ProtonApiException -> {
                logger.warn { "auth2FA refused — Code ${t.protonCode} inside a 2xx" }
                "two_factor_rejected"
            }
            httpCode == null -> {
                logger.error(t) { "auth2FA call failed (transport)" }
                "two_factor_failed"
            }
            httpCode == 401 -> {
                logger.warn { "auth2FA returned HTTP 401 — session invalidated" }
                clearPendingTwoFactorPassword()
                "no_session"
            }
            httpCode < 500 -> {
                logger.warn { "auth2FA rejected — HTTP $httpCode" }
                "two_factor_rejected"
            }
            else -> {
                logger.warn { "auth2FA server error — HTTP $httpCode" }
                "two_factor_server_error"
            }
        }
        return LoginResult.Failed(reason = reason, uid = uid, username = username)
    }

    /**
     * `auth/info` on an unauthenticated session (ADR-0028). A session already in [session] is
     * used again: the one a wrong password or a captcha left there (`[V]` WebClients
     * `unAuthenticatedApi.ts` keeps its UID after a failed `auth`). One that Proton no longer
     * knows answers 401 and is replaced once, as the web client does.
     */
    private suspend fun fetchInfo(username: String): Step<InfoResponse> = try {
        val kept = session.uid() != null
        if (!kept) openSession(api, session)
        val info = try {
            api.getInfo(InfoRequest(username = username))
        } catch (e: HttpException) {
            if (!kept || e.code() != HTTP_UNAUTHORIZED) throw e
            logger.info { "auth/info returned 401 on the kept session — opening a new one" }
            openSession(api, session)
            api.getInfo(InfoRequest(username = username))
        }
        Step.Ok(info)
    } catch (e: HumanVerificationRequiredException) {
        // 9001 before /auth — the captcha path Proton uses on fresh IPs.
        // Surface as HV; the UI launches the captcha then retries.
        logger.warn { "session or auth/info returned 9001 — human verification required" }
        Step.Abort(verificationResult(e))
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        // openSession empties the session before it asks for a new one: nothing held
        // means that call failed, anything held means auth/info did.
        Step.Abort(authFailure(t, firstRequest = if (session.uid() == null) SESSIONS_PATH else INFO_PATH))
    }

    private fun decodeAndVerifyModulus(info: InfoResponse): Step<VerifiedModulus> {
        val decoded = ProtonModulusEnvelope.decode(info.modulus)
        val armoredSig = decoded.armoredSignature
            ?: run {
                logger.warn { "modulus arrived without an OpenPGP envelope — aborting (ADR-0014)" }
                return Step.Abort(LoginResult.Failed(reason = "modulus_unsigned"))
            }

        when (modulusVerifier.verify(decoded.cleartextBase64, armoredSig)) {
            ProtonModulusVerification.VALID -> { /* proceed */ }
            ProtonModulusVerification.INVALID -> {
                logger.warn { "modulus signature INVALID — treating as MITM, aborting login" }
                return Step.Abort(LoginResult.Failed(reason = "modulus_signature_invalid"))
            }
            ProtonModulusVerification.NO_SIGNER_KEY -> {
                logger.warn { "modulus signature NOT verified — pinned Proton SRP key failed to load (ADR-0014)" }
                return Step.Abort(LoginResult.Failed(reason = "modulus_pin_missing"))
            }
        }

        // [V] Proton's API sends BigInteger values in little-endian byte
        // order (go-srp's fromNat/toNat convention). Reverse before
        // constructing BigIntegers; pass raw LE bytes to hashPassword.
        val nBytesLE = Base64.getDecoder().decode(decoded.cleartextBase64)
        val n = BigInteger(1, nBytesLE.reversedArray())
        return Step.Ok(VerifiedModulus(n = n, nBytesLE = nBytesLE, padLen = (n.bitLength() + 7) / 8))
    }

    private fun computeSrpProof(
        password: CharArray,
        info: InfoResponse,
        mod: VerifiedModulus
    ): Step<SrpProof> {
        // [V] SRP x derivation receives the raw LE modulus bytes — go-srp's
        // hashPassword uses them as-is (no reversal).
        val x = SrpXDerivation.deriveX(password, info.salt, mod.nBytesLE)
        val bBytesLE = Base64.getDecoder().decode(info.serverEphemeral)
        val b = BigInteger(1, bBytesLE.reversedArray())

        return try {
            Step.Ok(srp.login(N = mod.n, serverEphemeralB = b, x = x))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.error(t) { "srp client computation failed" }
            Step.Abort(LoginResult.Failed(reason = "srp_failed"))
        }
    }

    private suspend fun submitAuthAndVerifyProof(
        username: String,
        info: InfoResponse,
        proof: SrpProof,
        padLen: Int
    ): Step<AuthResponse> {
        val authResp = try {
            api.auth(
                AuthRequest(
                    username = username,
                    clientEphemeral = Base64.getEncoder().encodeToString(toLittleEndianBytes(proof.clientEphemeralA, padLen)),
                    clientProof = Base64.getEncoder().encodeToString(proof.clientProofM1),
                    srpSession = info.srpSession,
                    payload = emptyMap()    // [V] ChallengePayload — empty map accepted (2026-05-24)
                )
            )
        } catch (e: HumanVerificationRequiredException) {
            // [V] Proton returns Code:9001 on `/auth` before issuing the 2FA
            // challenge when the IP/session lacks human-verification proof
            // (WebClients `withApiHandlers.ts` shows the captcha modal, then
            // retries the same `/auth` with the `x-pm-human-verification-token*`
            // headers; on success the response carries `TwoFactor:1` and the
            // 2FA prompt follows). We surface the requirement so the Login UI
            // can open the captcha WebView (ADR-0019) and re-invoke login() after.
            logger.warn { "auth returned 9001 — human verification required" }
            return Step.Abort(verificationResult(e))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            return Step.Abort(authFailure(t))
        }

        val serverProof = try {
            Base64.getDecoder().decode(authResp.serverProof)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.error(t) { "server proof base64 decode failed" }
            return Step.Abort(LoginResult.Failed(reason = "server_proof_decode_failed", uid = authResp.uid))
        }

        if (!serverProofVerifier(serverProof, proof.expectedServerProofM2)) {
            logger.warn { "server proof mismatch — possible MITM, aborting login" }
            return Step.Abort(LoginResult.Failed(reason = "server_proof_mismatch", uid = authResp.uid))
        }

        return Step.Ok(authResp)
    }

    /**
     * Only Proton's wrong-password answer means wrong credentials (`[V]` PASSWORD_WRONG_ERROR
     * = 8002, WebClients api/auth.ts; loginWithFallback.ts tests `e.data.Code` alone). A lost
     * connection says so, with the exception types; any other refusal carries its HTTP status
     * and Proton code to the user, so it can be reported (issue #81: everything used to read
     * as a wrong password).
     * A block (`[V]` BANNED = 2028, WebClients errors.ts; `[U]` how long it lasts and whether it
     * is on the account or the network) is told apart: asking to retry soon is wrong there (#112).
     * A refused client version (`[V]` Code 5003, AppVersionRejectionInterceptor) is not a lost
     * connection either, though it arrives as an IOException (#112).
     *
     * [firstRequest] names the endpoint when the failure is one step earlier, in opening the
     * session or in `auth/info`. That step used to read "could not reach Proton" whatever
     * Proton had answered (#112). `[V]` HTTP 400/422 there mean the client version is refused
     * (live 2026-12-23: 422, Code 8004 for a session asked as `android-mail@3.0.12`).
     */
    private fun authFailure(t: Throwable, firstRequest: String? = null): LoginResult.Failed {
        val httpCode = t.httpStatusCode()
        val protonCode = protonCodeIn(t)
        logger.error(t) { "${firstRequest ?: "auth"} call failed http=$httpCode code=$protonCode" }
        val detail = answerDetail(t, protonCode, firstRequest)
        val http4xx = httpCode == HTTP_BAD_REQUEST || httpCode == HTTP_UNPROCESSABLE
        val versionRefused = isVersionRejection(t) || (firstRequest != null && http4xx)
        val unreachable = if (firstRequest == null) "auth_unreachable" else "info_failed"
        val lostConnection = protonRefusalIn(t) == null && t is IOException
        return when {
            protonCode == PROTON_PASSWORD_WRONG -> LoginResult.Failed(reason = "auth_failed")
            protonCode == PROTON_BANNED -> LoginResult.Failed(reason = "auth_banned", detail = detail)
            versionRefused -> LoginResult.Failed(reason = "appversion_rejected", detail = detail)
            lostConnection -> LoginResult.Failed(reason = unreachable, detail = typesOf(t))
            else -> LoginResult.Failed(reason = "auth_refused", detail = detail)
        }
    }

    // OkHttp hands a suspend call an interceptor's ProtonApiException wrapped in an
    // IOException ("canceled due to …"): the refusal is the cause, not the connection.
    private fun protonRefusalIn(t: Throwable): ProtonApiException? =
        generateSequence(t) { it.cause }.filterIsInstance<ProtonApiException>().firstOrNull()

    private fun protonCodeIn(t: Throwable): Int? =
        protonRefusalIn(t)?.protonCode ?: (t as? HttpException)?.let(::protonCodeOf)

    /** Proton's answer for the user to report: HTTP status and Proton `Code`, failing both the exception types; then [endpoint]. */
    private fun answerDetail(t: Throwable, protonCode: Int?, endpoint: String? = null): String =
        listOfNotNull(t.httpStatusCode()?.let { "HTTP $it" }, protonCode?.let { "code $it" })
            .ifEmpty { listOf(typesOf(t)) }
            .plus(listOfNotNull(endpoint))
            .joinToString(", ")

    /**
     * Fetches User + KeySalts, computes `keyPassword = bcrypt-SHA-512(
     * password, primaryKeySalt)` (Plan §2.7 step 12), and stores the
     * bcrypt string bytes under the Keystore AEAD key (ADR-0009).
     *
     * `[V]` — the PGP key unlock with the bcrypt string itself
     * (matching the Proton web client's `decryptPrivateKey(armored,
     * keyPassword)` call); validated against live Proton account
     * (2026-05-24): key unlocks, cards decrypt + verify.
     *
     * Returns false, having stored nothing, when [abort] ran meanwhile.
     */
    private suspend fun deriveAndPersistKeyPassword(password: CharArray): Boolean {
        val user = usersApi.getUser().user
        val primary = user.keys.firstOrNull { it.primary == 1 && it.active == 1 }
            ?: throw UnusableKeyListException("no active primary key among ${user.keys.size} user keys")
        val saltB64 = saltOf(primary, usersApi.getKeySalts().keySalts)
        val keyPassword = ComputeKeyPassword.derive(password, saltB64)
        val keyPasswordChars = keyPassword.toCharArray()
        try {
            // An organization member's primary key opens with its member token, not the key
            // password itself (review 2026-11-17, F8; WebClients getDecryptedUserKeysHelper).
            val passphrase = primaryPassphrase(user, primary, keyPasswordChars)
            try {
                if (!primaryKeyOpens(primary.privateKey, passphrase)) throw KeyPasswordRejectedException()
            } finally {
                passphrase.fill('\u0000')
            }
        } finally {
            keyPasswordChars.fill('\u0000')
        }
        return synchronized(stateLock) {
            if (!aborted) {
                secretStore.setKeyPassword(keyPassword.toByteArray(Charsets.UTF_8))
                completed = true
            }
            completed
        }
    }

    /** The primary key's passphrase; an organization key or member token that does not hold is a rejection. */
    private fun primaryPassphrase(user: UserDto, primary: UserKeyDto, keyPassword: CharArray): CharArray = try {
        UserKeyPassphrases.of(user, keyPassword.copyOf(), BouncyCastleOpenPgpService()).let { passphrases ->
            try {
                passphrases.forKey(primary)
            } finally {
                passphrases.wipe()
            }
        }
    } catch (e: KeyUnlockException) {
        logger.warn { "organization key or member token did not open at sign-in: ${e.message}" }
        throw KeyPasswordRejectedException()
    }

    /**
     * Second stage in two-password mode, after `/auth` (and `/auth/2fa` when 2FA is on): derives
     * the key password from the second password, as the web client's unlock step does. A wrong
     * one leaves the session for another try; a 9001 is resumed by [retryKeyDerivation].
     */
    suspend fun submitSecondPassword(password: CharArray): LoginResult = try {
        val uid = session.uid()
        val username = lastUsername ?: ""
        when {
            uid.isNullOrBlank() -> LoginResult.Failed(reason = "no_session")
            !twoPasswordMode -> LoginResult.Failed(reason = "unexpected_state", uid = uid, username = username)
            else -> {
                // The stash lets retryKeyDerivation() finish after a captcha without asking again.
                clearPendingTwoFactorPassword()
                val pending = password.copyOf().also { pendingTwoFactorPassword = it }
                val result = finishKeyDerivation(pending, uid, username, LoginResult.HvStage.KEY_DERIVATION)
                if (result !is LoginResult.HumanVerificationRequired) clearPendingTwoFactorPassword()
                result
            }
        }
    } finally {
        password.fill('\u0000')
    }

    /**
     * Second stage of a 2FA login. Call this after `login()` returned
     * `TwoFactorRequired` and the user has entered their TOTP code.
     *
     * `[V]` 1000 is Proton's app-level success Code on 2xx responses.
     * HTTP rejections surface as Retrofit `HttpException` and are
     * classified: 401 → `no_session` (auth session invalidated), other
     * 4xx → `two_factor_rejected` (`[V]` wrong TOTP → HTTP 422 —
     * validated against live Proton account, 2026-09-05; the warn log
     * carries the status), 5xx → `two_factor_server_error`. Only transport
     * failures (no HTTP response at all) map to `two_factor_failed` —
     * the UI renders that one as a connectivity problem.
     */
    // Six returns mirror the six failure modes of /auth/2fa (no session,
    // human-verification, transport/HTTP classification, server reject,
    // missing stash, and the final key-derivation hand-off). Collapsing
    // them obscures which path the caller hit.
    @Suppress("ReturnCount")
    suspend fun submitTwoFactorCode(code: String): LoginResult {
        val uid = session.uid()
        if (uid.isNullOrBlank()) {
            logger.warn { "submitTwoFactorCode called without a live session" }
            return LoginResult.Failed(reason = "no_session")
        }

        val username = lastUsername ?: ""

        val response = try {
            api.auth2FA(TwoFactorRequest(twoFactorCode = code))
        } catch (e: HumanVerificationRequiredException) {
            // 9001 between SRP and TOTP — Proton can re-challenge if IP
            // reputation degrades mid-session. UI surfaces captcha; the
            // existing 2FA UID stays in `session` so the retried /auth/2fa
            // (after captcha) still carries x-pm-uid + Authorization.
            logger.warn { "auth2FA returned 9001 — human verification required" }
            return verificationResult(e, uid, username, LoginResult.HvStage.TWO_FACTOR)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            return classifyTwoFactorFailure(t, uid, username)
        }

        if (response.code != PROTON_SUCCESS_CODE) {
            logger.warn { "auth2FA returned non-success Code=${response.code}" }
            clearPendingTwoFactorPassword()
            return LoginResult.Failed(reason = "two_factor_rejected", uid = uid, username = username)
        }

        // 2FA accepted — the access token has been promoted from scope=self
        // to scope=full, so /users and /keys/salts are now reachable. Finish
        // the keyPassword derivation deferred by loginInternal; in two-password
        // mode it waits for the second password.
        if (twoPasswordMode) return LoginResult.SecondPasswordRequired(uid = uid, username = username)
        val pending = pendingTwoFactorPassword
        if (pending == null) {
            logger.warn { "submitTwoFactorCode success but no stashed password — login flow corrupted" }
            return LoginResult.Failed(reason = "unexpected_state", uid = uid, username = username)
        }
        // The code is accepted: a 9001 from here on belongs to key derivation.
        // The stash survives exactly that outcome, for retryKeyDerivation().
        val result = finishKeyDerivation(pending, uid, username, LoginResult.HvStage.KEY_DERIVATION)
        if (result !is LoginResult.HumanVerificationRequired) clearPendingTwoFactorPassword()
        return result
    }

    /**
     * `[V]` Proton SRP uses little-endian encoding for BigInteger values
     * on the wire (go-srp's `fromNat`). Big-endian pad, then reverse.
     */
    private fun toLittleEndianBytes(value: BigInteger, length: Int): ByteArray {
        val raw = value.toByteArray()
        val stripped = if (raw.isNotEmpty() && raw[0] == 0.toByte() && raw.size > 1) {
            raw.copyOfRange(1, raw.size)
        } else {
            raw
        }
        require(stripped.size <= length) { "value does not fit in $length bytes" }
        val padded = ByteArray(length)
        System.arraycopy(stripped, 0, padded, length - stripped.size, stripped.size)
        padded.reverse()
        return padded
    }

    private class KeyPasswordRejectedException : Exception()

    private class KeySaltMissingException : Exception()

    /**
     * Proton's answers were accepted but do not hold what sign-in needs. [detail] is shown and
     * logged, so a report says which (issue #112): counts only, nothing from the account.
     */
    private class UnusableKeyListException(val detail: String) : Exception(detail)

    private companion object {
        const val TWO_FACTOR_TOTP_BIT = 1
        const val PROTON_SUCCESS_CODE = 1000
        const val PASSWORD_MODE_TWO_PASSWORD = 2
        const val PROTON_PASSWORD_WRONG = 8002
        const val PROTON_BANNED = 2028
        const val MIN_AUTH_VERSION = 3
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_BAD_REQUEST = 400
        const val HTTP_UNPROCESSABLE = 422
        const val SESSIONS_PATH = "/auth/v4/sessions"
        const val INFO_PATH = "/core/v4/auth/info"
        const val NAMED_CAUSES = 3

        /** The exception types behind [t], outermost first: what a failure without an answer has to report. */
        fun typesOf(t: Throwable): String = generateSequence(t) { it.cause }
            .map { it.javaClass.simpleName }
            .distinct()
            .take(NAMED_CAUSES)
            .joinToString(" < ")

        // An interceptor's exception reaches a suspend call as the cause of an IOException.
        fun isVersionRejection(t: Throwable): Boolean =
            generateSequence(t) { it.cause }.any { it is AppVersionRejectedException }

        /** Replaces what [session] holds with a new unauthenticated session (ADR-0028). */
        suspend fun openSession(api: ProtonAuthApi, session: InMemorySession) {
            session.clear()
            val opened = api.createSession()
            session.update(uid = opened.uid, accessToken = opened.accessToken)
        }

        /** The salt of [primary] among [salts], or why sign-in cannot go on without it. */
        fun saltOf(primary: UserKeyDto, salts: List<KeySaltDto>): String {
            val saltDto = salts.firstOrNull { it.keyId == primary.id }
                ?: throw UnusableKeyListException("no salt entry for the primary key among ${salts.size}")
            // [V] loginHelper.handleUnlockKey opens a key without a salt ("old auth versions") with the
            // password itself; stored, that would be the user's password. Fail closed: signing in once
            // on proton.me upgrades such keys (loginActions.handleKeyUpgrade). Threat model §1.
            return saltDto.keySalt ?: throw KeySaltMissingException()
        }

        // The reason (wrong passphrase, or a protection this build cannot open) goes to the log (#65).
        fun opensWithBouncyCastle(armoredKey: String, keyPassword: CharArray, logger: Logger): Boolean = try {
            BouncyCastleKeyUnlock.unlock(armoredKey, keyPassword)
            true
        } catch (e: KeyUnlockException) {
            logger.warn { "primary user key did not open at sign-in: ${e.message}" }
            false
        }
    }
}
