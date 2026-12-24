// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.sync.auth

import io.pcontacts.core.crypto.srp.ProtonModulusVerification
import io.pcontacts.core.crypto.srp.ProtonModulusVerifier
import io.pcontacts.core.crypto.srp.SrpClient
import io.pcontacts.core.proton.api.InMemorySession
import io.pcontacts.core.proton.api.ProtonApiConfig
import io.pcontacts.core.proton.api.retrofit.ProtonApiFactory
import io.pcontacts.core.storage.InMemorySecretStore
import io.pcontacts.core.storage.SecretStore
import io.pcontacts.core.storage.SecretStoreWriteException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.QueueDispatcher
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.math.BigInteger
import java.security.SecureRandom
import java.util.Base64

// One test per orchestrator path over one shared MockWebServer fixture; splitting it would copy the fixture.
@Suppress("LargeClass")
class SrpLoginOrchestratorTest {

    // 1024-bit MODP group from RFC 3526 §2 — small enough for fast tests
    // yet still hits every code path the 2048-bit production modulus does.
    private val N1024 = BigInteger(
        "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E08" +
            "8A67CC74020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B" +
            "302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9" +
            "A637ED6B0BFF5CB6F406B7EDEE386BFB5A899FA5AE9F24117C4B1FE6" +
            "49286651ECE65381FFFFFFFFFFFFFFFF",
        16
    )

    private val saltBytes = ByteArray(16) { it.toByte() }
    private val serverEphemeralBytes = ByteArray(128) { ((it * 7) and 0xFF).toByte() }
    // Base64 of [0..15] — a valid 16-byte bcrypt salt.
    private val SAMPLE_SALT_B64 = "AAECAwQFBgcICQoLDA0ODw=="

    private lateinit var server: MockWebServer
    private lateinit var secretStore: InMemorySecretStore
    private lateinit var session: InMemorySession

    @Before fun setUp() {
        server = MockWebServer().apply {
            // Default MockWebServer queue blocks until a response is enqueued.
            // The orchestrator's persistSession now requires /users + /keys/salts
            // to succeed for login to return Success or TwoFactorRequired; tests
            // that drive only the pre-auth path (modulus / appversion / SRP-fail)
            // never reach those calls. Tests that fail intentionally on /users
            // (key_derivation_failed) rely on this 404 fallback.
            dispatcher = QueueDispatcher().apply {
                setFailFast(MockResponse().setResponseCode(404))
            }
            start()
        }
        secretStore = InMemorySecretStore()
        // Most tests start on an unauthenticated session that is already open (ADR-0028), as
        // after a wrong password; the tests about opening it start from an empty one.
        session = InMemorySession(uid = "kept-uid", accessToken = "kept-token")
    }

    @After fun tearDown() {
        server.shutdown()
    }

    @Test fun login_success_persists_tokens_and_propagates_session() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-success", twoFactor = 0)
        enqueueUserResponse(primaryKeyId = "kp-1")
        enqueueKeySaltsResponse(primaryKeyId = "kp-1", saltB64 = SAMPLE_SALT_B64)

        val result = newOrchestrator().login(username = "alice@proton.test", password = "p4ssw0rd".toCharArray())

        assertEquals(LoginResult.Success(uid = "uid-success", username = "alice@proton.test"), result)
        assertEquals("uid-success", secretStore.uid())
        assertEquals("access-token-XYZ", secretStore.accessToken())
        assertEquals("refresh-token-XYZ", secretStore.refreshToken())
        assertEquals("uid-success", session.uid())
        assertEquals("access-token-XYZ", session.accessToken())
    }

    @Test fun login_with_two_factor_returns_TwoFactorRequired_and_still_persists() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-2fa", twoFactor = 1)
        // No /users + /keys/salts: /auth's access token is scope=self
        // until /auth/2fa promotes it to scope=full, so keyPassword
        // derivation is deferred to submitTwoFactorCode.

        val result = newOrchestrator().login("bob@proton.test", "x".toCharArray())

        assertEquals(LoginResult.TwoFactorRequired(uid = "uid-2fa", username = "bob@proton.test"), result)
        // Tokens already land — the orchestrator is now in a state where
        // /core/v4/auth/2fa can be called with x-pm-uid + Authorization set.
        assertEquals("uid-2fa", secretStore.uid())
        assertNotNull(secretStore.accessToken())
    }

    @Test fun login_opens_an_unauthenticated_session_first_and_signs_in_on_it() = runTest {
        session.clear()
        enqueueSessionResponse(uid = "opened-uid", accessToken = "opened-token")
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "opened-uid", twoFactor = 0)
        enqueueUserResponse(primaryKeyId = "kp-1")
        enqueueKeySaltsResponse(primaryKeyId = "kp-1", saltB64 = SAMPLE_SALT_B64)

        val result = newOrchestrator().login("alice@proton.test", "p4ssw0rd".toCharArray())

        assertEquals(LoginResult.Success(uid = "opened-uid", username = "alice@proton.test"), result)
        val open = server.takeRequest()
        assertEquals("/auth/v4/sessions", open.path)
        assertNull(open.getHeader("x-pm-uid"))
        for (path in listOf("/core/v4/auth/info", "/core/v4/auth")) {
            val onSession = server.takeRequest()
            assertEquals(path, onSession.path)
            assertEquals("opened-uid", onSession.getHeader("x-pm-uid"))
            assertEquals("Bearer opened-token", onSession.getHeader("Authorization"))
        }
        // /auth signed the same session in: its token replaces the unauthenticated one.
        assertEquals("access-token-XYZ", session.accessToken())
    }

    @Test fun a_session_kept_from_an_earlier_attempt_is_used_again() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "kept-uid", twoFactor = 1)

        newOrchestrator().login("bob@proton.test", "x".toCharArray())

        val info = server.takeRequest()
        assertEquals("/core/v4/auth/info", info.path)
        assertEquals("kept-uid", info.getHeader("x-pm-uid"))
        assertEquals("Bearer kept-token", info.getHeader("Authorization"))
    }

    @Test fun a_kept_session_that_answers_401_is_replaced_once() = runTest {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"Code":401,"Error":"Invalid access token"}"""))
        enqueueSessionResponse(uid = "new-uid", accessToken = "new-token")
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "new-uid", twoFactor = 1)

        val result = newOrchestrator().login("bob@proton.test", "x".toCharArray())

        assertEquals(LoginResult.TwoFactorRequired(uid = "new-uid", username = "bob@proton.test"), result)
        assertEquals("kept-uid", server.takeRequest().getHeader("x-pm-uid"))
        assertEquals("/auth/v4/sessions", server.takeRequest().path)
        assertEquals("new-uid", server.takeRequest().getHeader("x-pm-uid"))
    }

    @Test fun a_new_session_that_answers_401_is_not_replaced() = runTest {
        session.clear()
        enqueueSessionResponse(uid = "opened-uid", accessToken = "opened-token")
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"Code":401,"Error":"Invalid access token"}"""))

        val result = newOrchestrator().login("u", "p".toCharArray())

        assertEquals(
            LoginResult.Failed(reason = "auth_refused", detail = "HTTP 401, code 401, /core/v4/auth/info"),
            result
        )
        assertEquals(2, server.requestCount)
    }

    @Test fun a_session_that_cannot_be_opened_fails_before_any_credential_is_sent() = runTest {
        session.clear()
        server.enqueue(MockResponse().setResponseCode(500).setBody("server error"))

        val result = newOrchestrator().login("u", "p".toCharArray())

        assertEquals(LoginResult.Failed(reason = "auth_refused", detail = "HTTP 500, /auth/v4/sessions"), result)
        assertEquals(1, server.requestCount)
        assertNull(session.uid())
        assertNull(secretStore.uid())
    }

    @Test fun a_refused_client_version_when_opening_the_session_says_so() = runTest {
        session.clear()
        server.enqueue(MockResponse().setResponseCode(422).setBody("""{"Code":8004,"Error":"Operation not allowed"}"""))

        val result = newOrchestrator().login("u", "p".toCharArray())

        assertTrue("was $result", result is LoginResult.Failed && result.reason == "appversion_rejected")
    }

    // Issue #112: this step read "could not reach Proton" whatever Proton had answered.
    @Test fun an_answer_to_auth_info_is_a_refusal_with_its_status_and_endpoint_and_persists_nothing() = runTest {
        server.enqueue(MockResponse().setResponseCode(500).setBody("server error"))

        val result = newOrchestrator().login("u", "p".toCharArray())

        assertEquals(LoginResult.Failed(reason = "auth_refused", detail = "HTTP 500, /core/v4/auth/info"), result)
        assertNull(secretStore.uid())
        assertNull(secretStore.accessToken())
    }

    @Test fun server_proof_mismatch_aborts_and_does_not_persist() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-mismatch", twoFactor = 0)

        val orchestrator = SrpLoginOrchestrator(
            api = api(),
            usersApi = usersApi(),
            srp = SrpClient(random = seededRandom()),
            secretStore = secretStore,
            session = session,
            serverProofVerifier = { _, _ -> false },   // simulate MITM-style server-proof rejection
            modulusVerifier = acceptAllModulus
        )

        val result = orchestrator.login("u", "p".toCharArray())

        assertTrue(
            "expected Failed(server_proof_mismatch), was $result",
            result is LoginResult.Failed && result.reason == "server_proof_mismatch"
        )
        // Persistence runs only AFTER the verifier accepts.
        assertNull(secretStore.uid())
        assertNull(secretStore.accessToken())
    }

    @Test fun outgoing_auth_body_carries_required_srp_fields() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-body", twoFactor = 0)

        newOrchestrator().login("alice@proton.test", "p4ssw0rd".toCharArray())

        server.takeRequest()   // /info
        val authReq = server.takeRequest()
        assertEquals("/core/v4/auth", authReq.path)
        val body = authReq.body.readUtf8()
        assertTrue("missing Username: $body", body.contains("\"Username\":\"alice@proton.test\""))
        assertTrue("missing ClientEphemeral", body.contains("\"ClientEphemeral\""))
        assertTrue("missing ClientProof", body.contains("\"ClientProof\""))
        assertTrue("missing SRPSession", body.contains("\"SRPSession\":\"session-id\""))
    }

    @Test fun info_9001_returns_HumanVerificationRequired_before_srp_starts() = runTest {
        // Pre-session captcha path — 9001 on /auth/info itself, before SRP.
        server.enqueue(
            MockResponse()
                .setResponseCode(422)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"Code":9001,"Error":"Human verification required",""" +
                        """"Details":{"HumanVerificationToken":"pre-session-tok",""" +
                        """"HumanVerificationMethods":["captcha"]}}"""
                )
        )

        val result = newOrchestrator().login("u", "p".toCharArray())

        assertTrue(
            "expected HumanVerificationRequired, was $result",
            result is LoginResult.HumanVerificationRequired
        )
        assertEquals(
            "https://verify.proton.me/?token=pre-session-tok&methods=captcha",
            (result as LoginResult.HumanVerificationRequired).verificationUrl
        )
        assertNull(secretStore.uid())
    }

    @Test fun submitTwoFactorCode_9001_returns_HumanVerificationRequired() = runTest {
        // Bootstrap a 2FA session — SRP succeeds, TwoFactorRequired surfaces.
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-2fa-hv", twoFactor = 1)
        val orchestrator = newOrchestrator()
        orchestrator.login("u", "p".toCharArray())
        repeat(2) { server.takeRequest() }   // /info, /auth (no /users yet — scope=self)

        // Now 9001 fires on the TOTP submit — Proton can re-challenge here
        // if IP reputation degrades mid-session.
        server.enqueue(
            MockResponse()
                .setResponseCode(422)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"Code":9001,"Error":"Human verification required",""" +
                        """"Details":{"HumanVerificationToken":"mid-2fa-tok",""" +
                        """"HumanVerificationMethods":["captcha"]}}"""
                )
        )

        val result = orchestrator.submitTwoFactorCode("123456")

        assertTrue(
            "expected HumanVerificationRequired, was $result",
            result is LoginResult.HumanVerificationRequired
        )
        val hv = result as LoginResult.HumanVerificationRequired
        assertEquals("uid-2fa-hv", hv.uid)
        assertEquals("https://verify.proton.me/?token=mid-2fa-tok&methods=captcha", hv.verificationUrl)
    }

    @Test fun auth_9001_with_captcha_details_returns_HumanVerificationRequired_with_url() = runTest {
        enqueueInfoResponse()
        // [V] WebClients withApiHandlers.ts: a 9001 on /auth carries
        // Details.HumanVerificationToken + Methods; the captcha URL is
        // derived from those by HumanVerificationInterceptor.
        server.enqueue(
            MockResponse()
                .setResponseCode(422)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"Code":9001,"Error":"Human verification required",""" +
                        """"Details":{"HumanVerificationToken":"abc123",""" +
                        """"HumanVerificationMethods":["captcha","email"]}}"""
                )
        )

        val result = newOrchestrator().login("u", "p".toCharArray())

        assertTrue(
            "expected HumanVerificationRequired, was $result",
            result is LoginResult.HumanVerificationRequired
        )
        assertEquals(
            "https://verify.proton.me/?token=abc123&methods=captcha",
            (result as LoginResult.HumanVerificationRequired).verificationUrl
        )
        // No session persisted — captcha must complete first.
        assertNull(secretStore.uid())
        assertNull(secretStore.accessToken())
    }

    // Issue #112: what an account with Proton Sentinel is asked for. The null URL this used to
    // return made the sign-in form reset without a word.
    @Test fun auth_9001_offering_no_captcha_fails_closed_naming_the_methods() = runTest {
        enqueueInfoResponse()
        server.enqueue(
            MockResponse()
                .setResponseCode(422)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"Code":9001,"Error":"Human verification required",""" +
                        """"Details":{"HumanVerificationToken":"t1",""" +
                        """"HumanVerificationMethods":["ownership-email","ownership-sms"]}}"""
                )
        )

        val result = newOrchestrator().login("u", "p".toCharArray())

        assertEquals(
            LoginResult.Failed(reason = "verification_unsupported", detail = "ownership-email, ownership-sms"),
            result
        )
    }

    @Test fun auth_9001_naming_no_method_keeps_the_null_url_result() = runTest {
        enqueueInfoResponse()
        server.enqueue(
            MockResponse()
                .setResponseCode(422)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"Code":9001,"Error":"Human verification required"}""")
        )

        val result = newOrchestrator().login("u", "p".toCharArray())

        assertEquals(LoginResult.HumanVerificationRequired(verificationUrl = null), result)
    }

    @Test fun key_derivation_9001_offering_no_captcha_fails_closed_and_drops_the_half_session() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-held", twoFactor = 0)
        server.enqueue(
            MockResponse()
                .setResponseCode(422)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"Code":9001,"Details":{"HumanVerificationToken":"t1",""" +
                        """"HumanVerificationMethods":["session-notification","ownership-email"]}}"""
                )
        )

        val result = newOrchestrator().login("u", "p".toCharArray())

        assertEquals(
            LoginResult.Failed(
                reason = "verification_unsupported",
                uid = "uid-held",
                username = "u",
                detail = "session-notification, ownership-email"
            ),
            result
        )
        assertNull(secretStore.uid())
        assertNull(secretStore.accessToken())
    }

    @Test fun submitTwoFactorCode_after_9001_retries_on_the_same_session_with_a_fresh_code() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-2fa-hv", twoFactor = 1)
        val orchestrator = newOrchestrator()
        orchestrator.login("u", "p".toCharArray())
        repeat(2) { server.takeRequest() }   // /info, /auth
        server.enqueue(
            MockResponse()
                .setResponseCode(422)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"Code":9001,"Error":"Human verification required",""" +
                        """"Details":{"HumanVerificationToken":"t","HumanVerificationMethods":["captcha"]}}"""
                )
        )
        assertTrue(orchestrator.submitTwoFactorCode("123456") is LoginResult.HumanVerificationRequired)
        server.takeRequest()    // the refused /auth/2fa

        // [U] Proton accepting /auth/2fa on the same session once the captcha is
        // solved is unvalidated live; the contract the UI relies on is that the
        // orchestrator keeps the session and submits the fresh code with its headers.
        server.enqueue(MockResponse().setBody("""{"Code":1000,"Scopes":["self","full"]}"""))
        enqueueUserResponse(primaryKeyId = "kp-2fa-h")
        enqueueKeySaltsResponse(primaryKeyId = "kp-2fa-h", saltB64 = SAMPLE_SALT_B64)

        val second = orchestrator.submitTwoFactorCode("654321")

        assertEquals(LoginResult.Success(uid = "uid-2fa-hv", username = "u"), second)
        val recorded = server.takeRequest()
        assertEquals("/core/v4/auth/2fa", recorded.path)
        assertEquals("uid-2fa-hv", recorded.getHeader("x-pm-uid"))
        assertTrue(recorded.body.readUtf8().contains("\"TwoFactorCode\":\"654321\""))
    }

    private fun enqueue9001() {
        server.enqueue(
            MockResponse()
                .setResponseCode(422)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"Code":9001,"Error":"Human verification required",""" +
                        """"Details":{"HumanVerificationToken":"t","HumanVerificationMethods":["captcha"]}}"""
                )
        )
    }

    /** SRP login into a 2FA session, `/auth/2fa` accepted; the next call is `/users`. */
    private suspend fun orchestratorPastTwoFactor(): SrpLoginOrchestrator {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-2fa-kd", twoFactor = 1)
        val orchestrator = newOrchestrator()
        orchestrator.login("u", "p".toCharArray())
        repeat(2) { server.takeRequest() }
        server.enqueue(MockResponse().setBody("""{"Code":1000,"Scopes":["self","full"]}"""))
        return orchestrator
    }

    @Test fun a_9001_after_the_code_was_accepted_is_resumed_by_retrying_key_derivation_not_a_new_code() = runTest {
        val orchestrator = orchestratorPastTwoFactor()
        enqueue9001() // /users refuses

        val interrupted = orchestrator.submitTwoFactorCode("123456")

        assertTrue(
            "expected HumanVerificationRequired, was $interrupted",
            interrupted is LoginResult.HumanVerificationRequired
        )
        assertEquals(LoginResult.HvStage.KEY_DERIVATION, (interrupted as LoginResult.HumanVerificationRequired).stage)
        assertNull("nothing derived yet", secretStore.keyPassword())
        repeat(2) { server.takeRequest() } // /auth/2fa, the refused /users

        enqueueUserResponse(primaryKeyId = "kp-kd")
        enqueueKeySaltsResponse(primaryKeyId = "kp-kd", saltB64 = SAMPLE_SALT_B64)
        val resumed = orchestrator.retryKeyDerivation()

        assertEquals(LoginResult.Success(uid = "uid-2fa-kd", username = "u"), resumed)
        assertNotNull("keyPassword derived from the retained stash", secretStore.keyPassword())
        assertEquals("/core/v4/users", server.takeRequest().path)
        // The stash is gone: a further retry has nothing to work with.
        assertEquals("unexpected_state", (orchestrator.retryKeyDerivation() as LoginResult.Failed).reason)
    }

    @Test fun a_second_9001_on_key_derivation_after_verification_fails_closed() = runTest {
        val orchestrator = orchestratorPastTwoFactor()
        enqueue9001()
        orchestrator.submitTwoFactorCode("123456")
        repeat(2) { server.takeRequest() }
        enqueue9001()

        val result = orchestrator.retryKeyDerivation()

        assertEquals("verification_rejected", (result as LoginResult.Failed).reason)
        assertNull(secretStore.keyPassword())
    }

    @Test fun the_2fa_and_credentials_stages_are_reported_as_such() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-stage", twoFactor = 1)
        val orchestrator = newOrchestrator()
        orchestrator.login("u", "p".toCharArray())
        repeat(2) { server.takeRequest() }
        enqueue9001() // /auth/2fa refuses
        val twoFactor = orchestrator.submitTwoFactorCode("123456") as LoginResult.HumanVerificationRequired
        assertEquals(LoginResult.HvStage.TWO_FACTOR, twoFactor.stage)

        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-nokd", twoFactor = 0)
        enqueue9001() // /users refuses on a no-2FA login: the caller re-runs login
        val credentials = newOrchestrator().login("v", "p".toCharArray()) as LoginResult.HumanVerificationRequired
        assertEquals(LoginResult.HvStage.CREDENTIALS, credentials.stage)
    }

    @Test fun abort_during_two_factor_zeroes_the_stash_and_wipes_the_half_session() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-abort", twoFactor = 1)
        val orchestrator = newOrchestrator()
        orchestrator.login("u", "p".toCharArray())
        assertNotNull(secretStore.accessToken())

        orchestrator.abort()

        assertNull(secretStore.uid())
        assertNull(secretStore.accessToken())
        assertNull(secretStore.refreshToken())
        assertNull(session.uid())
        assertEquals("no_session", (orchestrator.submitTwoFactorCode("123456") as LoginResult.Failed).reason)
    }

    @Test fun a_completed_login_that_never_got_its_account_is_wiped_key_password_included() = runTest {
        // Review 2026-12-24: Back between the last step and the account being added left a
        // session and a sealed key password that nothing used or removed.
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-done", twoFactor = 0)
        enqueueUserResponse(primaryKeyId = "kp-1")
        enqueueKeySaltsResponse(primaryKeyId = "kp-1", saltB64 = SAMPLE_SALT_B64)
        val orchestrator = newOrchestrator()
        orchestrator.login("u", "p".toCharArray())
        assertNotNull(secretStore.keyPassword())

        orchestrator.abort(accountRegistered = false)

        assertNull(secretStore.uid())
        assertNull(secretStore.accessToken())
        assertNull(secretStore.keyPassword())
    }

    @Test fun a_sign_in_left_while_its_last_step_runs_stores_no_key_password() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-left", twoFactor = 0)
        enqueueUserResponse(primaryKeyId = "kp-1")
        enqueueKeySaltsResponse(primaryKeyId = "kp-1", saltB64 = SAMPLE_SALT_B64)
        lateinit var orchestrator: SrpLoginOrchestrator
        // The key check is the last thing before the key password is stored: the user leaves here.
        orchestrator = newOrchestrator(
            primaryKeyOpens = { _, _ ->
                orchestrator.abort(accountRegistered = false)
                true
            }
        )

        val outcome = runCatching { orchestrator.login("u", "p".toCharArray()) }

        assertTrue("a left sign-in ends as cancelled: $outcome", outcome.exceptionOrNull() is CancellationException)
        assertNull(secretStore.keyPassword())
        assertNull(secretStore.uid())
        assertNull(secretStore.accessToken())
    }

    @Test fun abort_after_a_completed_login_keeps_the_persisted_session() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-done", twoFactor = 0)
        enqueueUserResponse(primaryKeyId = "kp-1")
        enqueueKeySaltsResponse(primaryKeyId = "kp-1", saltB64 = SAMPLE_SALT_B64)
        val orchestrator = newOrchestrator()
        orchestrator.login("u", "p".toCharArray())

        orchestrator.abort()

        assertEquals("uid-done", secretStore.uid())
        assertNotNull(secretStore.accessToken())
        assertNotNull(secretStore.keyPassword())
    }

    @Test fun submitTwoFactorCode_success_returns_Success_and_carries_session_headers() = runTest {
        // Bootstrap: full SRP login → TwoFactorRequired persists session.
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-2fa", twoFactor = 1)
        val orchestrator = newOrchestrator()
        val first = orchestrator.login("u", "p".toCharArray())
        assertTrue("expected TwoFactorRequired, was $first", first is LoginResult.TwoFactorRequired)
        server.takeRequest()    // /info
        server.takeRequest()    // /auth

        // 2FA submit promotes the access token; keyPassword derivation
        // (the deferred /users + /keys/salts pair) runs immediately after
        // the /auth/2fa response.
        server.enqueue(MockResponse().setBody("""{"Code":1000,"Scopes":["self","full"]}"""))
        enqueueUserResponse(primaryKeyId = "kp-2fa-h")
        enqueueKeySaltsResponse(primaryKeyId = "kp-2fa-h", saltB64 = SAMPLE_SALT_B64)
        val second = orchestrator.submitTwoFactorCode("654321")

        assertEquals(LoginResult.Success(uid = "uid-2fa", username = "u"), second)

        val recorded = server.takeRequest()
        assertEquals("/core/v4/auth/2fa", recorded.path)
        assertEquals("uid-2fa", recorded.getHeader("x-pm-uid"))
        assertEquals("Bearer access-token-XYZ", recorded.getHeader("Authorization"))
        assertTrue(recorded.body.readUtf8().contains("\"TwoFactorCode\":\"654321\""))
    }

    @Test fun submitTwoFactorCode_without_session_returns_no_session() = runTest {
        session.clear()
        // No login() preceded; session is empty.
        val result = newOrchestrator().submitTwoFactorCode("000000")
        assertTrue(
            "expected Failed(no_session), was $result",
            result is LoginResult.Failed && result.reason == "no_session"
        )
    }

    @Test fun submitTwoFactorCode_http422_returns_two_factor_rejected() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-2fa-fail", twoFactor = 1)
        val orchestrator = newOrchestrator()
        orchestrator.login("u", "p".toCharArray())
        repeat(2) { server.takeRequest() }   // /info, /auth (no /users — scope=self)

        // Wrong/expired TOTP: Proton answered, so this must never be
        // labeled a connectivity failure.
        server.enqueue(MockResponse().setResponseCode(422).setBody("""{"Code":8002,"Error":"Invalid code"}"""))
        val result = orchestrator.submitTwoFactorCode("999999")

        assertTrue(
            "expected Failed(two_factor_rejected), was $result",
            result is LoginResult.Failed && result.reason == "two_factor_rejected"
        )
        assertEquals("uid-2fa-fail", result.uid)
    }

    @Test fun submitTwoFactorCode_retry_after_rejection_succeeds() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-2fa-retry", twoFactor = 1)
        val orchestrator = newOrchestrator()
        orchestrator.login("u", "p".toCharArray())
        repeat(2) { server.takeRequest() }   // /info, /auth

        // First attempt rejected (422) — the stashed password must survive
        // so the user can retry on the same screen.
        server.enqueue(MockResponse().setResponseCode(422).setBody("""{"Code":8002,"Error":"Invalid code"}"""))
        val first = orchestrator.submitTwoFactorCode("000001")
        assertTrue(first is LoginResult.Failed && first.reason == "two_factor_rejected")

        server.enqueue(MockResponse().setBody("""{"Code":1000,"Scopes":["self","full"]}"""))
        enqueueUserResponse(primaryKeyId = "kp-2fa-r")
        enqueueKeySaltsResponse(primaryKeyId = "kp-2fa-r", saltB64 = SAMPLE_SALT_B64)
        val second = orchestrator.submitTwoFactorCode("654321")

        assertEquals(LoginResult.Success(uid = "uid-2fa-retry", username = "u"), second)
    }

    @Test fun submitTwoFactorCode_http401_returns_no_session_and_drops_stash() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-2fa-401", twoFactor = 1)
        val orchestrator = newOrchestrator()
        orchestrator.login("u", "p".toCharArray())
        repeat(2) { server.takeRequest() }   // /info, /auth

        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"Code":401,"Error":"Invalid access token"}"""))
        val first = orchestrator.submitTwoFactorCode("000002")
        assertTrue(
            "expected Failed(no_session), was $first",
            first is LoginResult.Failed && first.reason == "no_session"
        )

        // The stash is gone: even a subsequently accepted code cannot
        // finish key derivation for this dead session.
        server.enqueue(MockResponse().setBody("""{"Code":1000,"Scopes":["self","full"]}"""))
        val second = orchestrator.submitTwoFactorCode("654321")
        assertTrue(
            "expected Failed(unexpected_state), was $second",
            second is LoginResult.Failed && second.reason == "unexpected_state"
        )
    }

    @Test fun submitTwoFactorCode_http500_returns_two_factor_server_error() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-2fa-500", twoFactor = 1)
        val orchestrator = newOrchestrator()
        orchestrator.login("u", "p".toCharArray())
        repeat(2) { server.takeRequest() }   // /info, /auth

        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        val result = orchestrator.submitTwoFactorCode("000003")

        assertTrue(
            "expected Failed(two_factor_server_error), was $result",
            result is LoginResult.Failed && result.reason == "two_factor_server_error"
        )
    }

    @Test fun submitTwoFactorCode_refusal_inside_a_2xx_is_rejected_not_unreachable() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-2fa-refused", twoFactor = 1)
        val orchestrator = newOrchestrator()
        orchestrator.login("u", "p".toCharArray())
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""{"Code":2011,"Error":"Refused"}""")
        )

        val result = orchestrator.submitTwoFactorCode("000005")

        assertEquals(
            LoginResult.Failed(reason = "two_factor_rejected", uid = "uid-2fa-refused", username = "u"),
            result
        )
    }

    @Test fun submitTwoFactorCode_transport_failure_returns_two_factor_failed() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-2fa-io", twoFactor = 1)
        val orchestrator = newOrchestrator()
        orchestrator.login("u", "p".toCharArray())
        repeat(2) { server.takeRequest() }   // /info, /auth

        // No HTTP response at all — the only case that may surface as
        // "could not reach Proton". Every attempt, OkHttp's silent retries included; per request,
        // as /auth/2fa reuses the connection, where DISCONNECT_AT_START would serve an empty 200.
        (server.dispatcher as QueueDispatcher).setFailFast(
            MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        )
        val result = orchestrator.submitTwoFactorCode("000004")

        assertTrue(
            "expected Failed(two_factor_failed), was $result",
            result is LoginResult.Failed && result.reason == "two_factor_failed"
        )
    }

    @Test fun submitTwoFactorCode_non_success_code_returns_two_factor_rejected() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-2fa-reject", twoFactor = 1)
        val orchestrator = newOrchestrator()
        orchestrator.login("u", "p".toCharArray())
        repeat(2) { server.takeRequest() }   // /info, /auth (no /users — scope=self)

        // HTTP 200 but app-level Code is not 1000.
        server.enqueue(MockResponse().setBody("""{"Code":9001,"Scopes":[]}"""))
        val result = orchestrator.submitTwoFactorCode("111111")

        assertTrue(
            "expected Failed(two_factor_rejected), was $result",
            result is LoginResult.Failed && result.reason == "two_factor_rejected"
        )
    }

    @Test fun login_success_derives_and_persists_keyPassword_from_primary_key_salt() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-key", twoFactor = 0)
        // Post-auth, the orchestrator fetches /users then /keys/salts.
        enqueueUserResponse(primaryKeyId = "kp-1")
        enqueueKeySaltsResponse(primaryKeyId = "kp-1", saltB64 = SAMPLE_SALT_B64)

        val result = newOrchestrator().login("u", "p4ssw0rd".toCharArray())

        assertEquals(LoginResult.Success(uid = "uid-key", username = "u"), result)
        val stored = secretStore.keyPassword()
        assertNotNull("keyPassword must be persisted on successful login", stored)
        // ComputeKeyPassword.derive now returns the 31-char trailing hash
        // (matching Proton's computeKeyPassword output).
        assertEquals(
            "keyPassword must be 31 characters (bcrypt trailing hash)",
            31,
            String(stored!!, Charsets.UTF_8).length
        )
    }

    // --- What a refused /auth means (issue #81) ---

    @Test fun auth_wrong_password_code_8002_is_wrong_credentials() = runTest {
        enqueueInfoResponse()
        server.enqueue(
            MockResponse().setResponseCode(422).setBody("""{"Code":8002,"Error":"Incorrect login credentials"}""")
        )

        val result = newOrchestrator().login("u", "p".toCharArray())

        assertEquals(LoginResult.Failed(reason = "auth_failed"), result)
        assertNull(secretStore.uid())
    }

    @Test fun auth_422_with_another_code_is_a_refusal_carrying_status_and_code() = runTest {
        enqueueInfoResponse()
        server.enqueue(MockResponse().setResponseCode(422).setBody("""{"Code":2011,"Error":"Not allowed"}"""))

        val result = newOrchestrator().login("u", "p".toCharArray())

        assertEquals(LoginResult.Failed(reason = "auth_refused", detail = "HTTP 422, code 2011"), result)
    }

    // Issue #112: [V] 2028 is BANNED (WebClients errors.ts). "Try again in a few minutes" is the
    // wrong advice for a block, so it is not an ordinary refusal.
    @Test fun auth_2028_is_a_block_told_apart_from_other_refusals() = runTest {
        enqueueInfoResponse()
        server.enqueue(MockResponse().setResponseCode(422).setBody("""{"Code":2028,"Error":"Blocked"}"""))

        val result = newOrchestrator().login("u", "p".toCharArray())

        assertEquals(LoginResult.Failed(reason = "auth_banned", detail = "HTTP 422, code 2028"), result)
        assertNull(secretStore.uid())
    }

    // Issue #112: [V] Code 5003 is "this client version is refused" (AppVersionRejectionInterceptor).
    // It arrives as an IOException and used to read "could not reach Proton".
    @Test fun a_refused_client_version_at_auth_is_not_a_lost_connection() = runTest {
        enqueueInfoResponse()
        server.enqueue(
            MockResponse()
                .setResponseCode(422)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"Code":5003,"Error":"Upgrade required"}""")
        )

        val result = newOrchestrator().login("u", "p".toCharArray())

        assertTrue("was $result", result is LoginResult.Failed && result.reason == "appversion_rejected")
    }

    // A block at auth/info is HTTP 422 as well; it used to read "update pcontacts".
    @Test fun a_block_at_auth_info_is_a_block_not_a_refused_client_version() = runTest {
        server.enqueue(MockResponse().setResponseCode(422).setBody("""{"Code":2028,"Error":"Blocked"}"""))

        val result = newOrchestrator().login("u", "p".toCharArray())

        assertEquals(
            LoginResult.Failed(reason = "auth_banned", detail = "HTTP 422, code 2028, /core/v4/auth/info"),
            result
        )
    }

    @Test fun a_reply_to_auth_info_that_cannot_be_read_names_the_exception_and_the_endpoint() = runTest {
        server.enqueue(MockResponse().setBody("""{"Code":1000}"""))

        val result = newOrchestrator().login("u", "p".toCharArray())

        assertEquals(
            LoginResult.Failed(reason = "auth_refused", detail = "MissingFieldException, /core/v4/auth/info"),
            result
        )
    }

    @Test fun a_lost_connection_at_auth_info_says_so_and_names_the_exception() = runTest {
        (server.dispatcher as QueueDispatcher).setFailFast(
            MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        )

        val result = newOrchestrator().login("u", "p".toCharArray())

        assertTrue(
            "expected Failed(info_failed) naming the exception, was $result",
            result is LoginResult.Failed && result.reason == "info_failed" && result.detail.orEmpty().contains("Exception")
        )
    }

    @Test fun auth_429_is_a_refusal_not_wrong_credentials() = runTest {
        enqueueInfoResponse()
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"Code":2011,"Error":"Too many"}"""))

        val result = newOrchestrator().login("u", "p".toCharArray())

        assertEquals(LoginResult.Failed(reason = "auth_refused", detail = "HTTP 429, code 2011"), result)
    }

    @Test fun auth_non_success_code_inside_2xx_is_a_refusal_carrying_the_code() = runTest {
        enqueueInfoResponse()
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""{"Code":2011,"Error":"Refused"}""")
        )

        val result = newOrchestrator().login("u", "p".toCharArray())

        assertEquals(LoginResult.Failed(reason = "auth_refused", detail = "code 2011"), result)
    }

    @Test fun auth_response_that_does_not_parse_is_a_refusal_not_wrong_credentials() = runTest {
        enqueueInfoResponse()
        server.enqueue(MockResponse().setBody("""{"Code":1000,"UID":"uid"}"""))

        val result = newOrchestrator().login("u", "p".toCharArray())

        assertTrue(
            "expected Failed(auth_refused) with a detail, was $result",
            result is LoginResult.Failed && result.reason == "auth_refused" && !result.detail.isNullOrBlank()
        )
    }

    @Test fun auth_transport_failure_is_unreachable_not_wrong_credentials() = runTest {
        enqueueInfoResponse()
        // Every attempt, OkHttp's silent retries included, loses the connection. Per request:
        // /auth reuses the /info connection, where DISCONNECT_AT_START would not apply.
        (server.dispatcher as QueueDispatcher).setFailFast(
            MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        )

        val result = newOrchestrator().login("u", "p".toCharArray())

        assertTrue(
            "expected Failed(auth_unreachable) naming the exception, was $result",
            result is LoginResult.Failed && result.reason == "auth_unreachable" && result.detail.orEmpty().contains("Exception")
        )
    }

    @Test fun auth_version_below_3_is_refused_before_any_proof_is_sent() = runTest {
        for (version in 0..2) {
            enqueueInfoResponse(version = version)

            val result = newOrchestrator().login("u", "p".toCharArray())

            assertEquals(LoginResult.Failed(reason = "auth_version_legacy"), result)
        }
        assertEquals("only the three auth/info calls", 3, server.requestCount)
    }

    @Test fun auth_version_3_signs_in_with_the_same_hash_as_4() = runTest {
        enqueueInfoResponse(version = 3)
        enqueueAuthResponse(uid = "uid-v3", twoFactor = 0)
        enqueueUserResponse(primaryKeyId = "kp-1")
        enqueueKeySaltsResponse(primaryKeyId = "kp-1", saltB64 = SAMPLE_SALT_B64)

        val result = newOrchestrator().login("u", "p".toCharArray())

        assertEquals(LoginResult.Success(uid = "uid-v3", username = "u"), result)
    }

    @Test fun login_zeros_password_array_on_success() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-zero", twoFactor = 0)

        val password = "p4ssw0rd".toCharArray()
        newOrchestrator().login("u", password)

        assertTrue(
            "password array must be zeroed after login",
            password.all { it == '\u0000' }
        )
    }

    @Test fun login_zeros_password_array_on_failure() = runTest {
        server.enqueue(MockResponse().setResponseCode(500).setBody("error"))

        val password = "s3cret".toCharArray()
        newOrchestrator().login("u", password)

        assertTrue(
            "password array must be zeroed even when login fails",
            password.all { it == '\u0000' }
        )
    }

    @Test fun an_auth_info_answer_that_does_not_decode_fails_the_sign_in_and_does_not_throw() = runTest {
        // Review 2026-12-24: the Base64 decode threw past every catch and took the app down.
        enqueueInfoResponse(bB64 = "not base64 !!")
        val password = "p4ssw0rd".toCharArray()

        val result = newOrchestrator().login("alice@proton.test", password)

        assertEquals(LoginResult.Failed(reason = "sign_in_failed"), result)
        assertNull(secretStore.uid())
        assertTrue(password.all { it == '\u0000' })
    }

    @Test fun a_secret_store_that_refuses_the_session_fails_the_sign_in_and_does_not_throw() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-success", twoFactor = 0)
        val refusing = object : SecretStore by secretStore {
            override fun setUid(value: String?) = throw SecretStoreWriteException("uid")
        }
        val orchestrator = SrpLoginOrchestrator(
            api = api(),
            usersApi = usersApi(),
            srp = SrpClient(random = seededRandom()),
            secretStore = refusing,
            session = session,
            serverProofVerifier = { _, _ -> true },
            modulusVerifier = acceptAllModulus
        )

        val result = orchestrator.login("alice@proton.test", "p4ssw0rd".toCharArray())

        assertEquals(LoginResult.Failed(reason = "sign_in_failed"), result)
        assertNull("no half session is left for a sync to trip over", session.uid())
        assertNull(secretStore.accessToken())
    }

    @Test fun modulus_without_pgp_envelope_yields_modulus_unsigned() = runTest {
        enqueueRawModulusInfoResponse()

        val result = newOrchestrator().login("u", "p".toCharArray())

        assertTrue(
            "expected Failed(modulus_unsigned), was $result",
            result is LoginResult.Failed && result.reason == "modulus_unsigned"
        )
        assertNull(secretStore.uid())
    }

    @Test fun info_http_422_yields_appversion_rejected() = runTest {
        server.enqueue(MockResponse().setResponseCode(422).setBody("""{"Code":10,"Error":"Old version"}"""))

        val result = newOrchestrator().login("u", "p".toCharArray())

        assertTrue(
            "expected Failed(appversion_rejected), was $result",
            result is LoginResult.Failed && result.reason == "appversion_rejected"
        )
        assertNull(secretStore.uid())
    }

    @Test fun info_http_400_yields_appversion_rejected() = runTest {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"Code":10,"Error":"Bad version"}"""))

        val result = newOrchestrator().login("u", "p".toCharArray())

        assertTrue(
            "expected Failed(appversion_rejected), was $result",
            result is LoginResult.Failed && result.reason == "appversion_rejected"
        )
    }

    @Test fun login_fails_when_users_endpoint_fails_and_clears_half_persisted_tokens() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-no-key", twoFactor = 0)
        // No /users response enqueued — MockWebServer's default dispatcher
        // returns 404 → Retrofit throws → key-derivation step fails.

        val result = newOrchestrator().login("u", "p".toCharArray())

        // The earlier silent-swallow path returned Success with tokens
        // persisted but no keyPassword, which surfaced as a misleading
        // KEY_PASSWORD_MISSING reauth notification on the next sync.
        // Surface Failed instead so the UI re-prompts immediately, and
        // wipe the half-written tokens so SecretStore stays consistent.
        assertTrue(
            "expected Failed(key_derivation_failed), was $result",
            result is LoginResult.Failed && result.reason == "key_derivation_failed"
        )
        assertNull(secretStore.uid())
        assertNull(secretStore.accessToken())
        assertNull(secretStore.refreshToken())
        assertNull(secretStore.keyPassword())
    }

    // Issue #112: Proton accepted the password, then refused the next call with an HTTP 400 the
    // log could not name. The status, the Proton code and the endpoint now reach the user.
    @Test fun key_derivation_refusal_on_users_names_status_code_and_endpoint() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-refused", twoFactor = 0)
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"Code":10408,"Error":"Pending"}"""))

        val result = newOrchestrator().login("u", "p".toCharArray())

        assertEquals(
            LoginResult.Failed(
                reason = "key_derivation_failed",
                uid = "uid-refused",
                username = "u",
                detail = "HTTP 400, code 10408, /core/v4/users"
            ),
            result
        )
        assertNull(secretStore.accessToken())
    }

    @Test fun a_user_without_an_active_primary_key_fails_saying_so() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-nokey", twoFactor = 0)
        server.enqueue(MockResponse().setBody("""{"Code":1000,"User":{"ID":"user-1","Keys":[]}}"""))

        val result = newOrchestrator().login("u", "p".toCharArray())

        val expected = LoginResult.Failed(
            reason = "key_derivation_failed",
            uid = "uid-nokey",
            username = "u",
            detail = "no active primary key among 0 user keys"
        )
        assertEquals(expected, result)
        assertNull(secretStore.accessToken())
    }

    @Test fun a_primary_key_without_a_salt_entry_fails_saying_so() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-nosalt", twoFactor = 0)
        enqueueUserResponse(primaryKeyId = "kp-1")
        enqueueKeySaltsResponse(primaryKeyId = "another-key", saltB64 = "c29tZXNhbHQ=")

        val result = newOrchestrator().login("u", "p".toCharArray())

        val expected = LoginResult.Failed(
            reason = "key_derivation_failed",
            uid = "uid-nosalt",
            username = "u",
            detail = "no salt entry for the primary key among 1"
        )
        assertEquals(expected, result)
        assertNull(secretStore.accessToken())
    }

    @Test fun key_derivation_refusal_on_the_salts_names_that_endpoint() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-refused", twoFactor = 0)
        enqueueUserResponse(primaryKeyId = "kp-1")
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"Code":10408,"Error":"Pending"}"""))

        val result = newOrchestrator().login("u", "p".toCharArray())

        assertEquals(
            LoginResult.Failed(
                reason = "key_derivation_failed",
                uid = "uid-refused",
                username = "u",
                detail = "HTTP 400, code 10408, /core/v4/keys/salts"
            ),
            result
        )
    }

    // --- Two-password mode and the key check at sign-in (issue #65) ---

    private fun keyPasswordFor(password: String): String =
        io.pcontacts.core.crypto.bcrypt.ComputeKeyPassword.derive(password.toCharArray(), SAMPLE_SALT_B64)

    @Test fun two_password_mode_asks_for_the_second_password_instead_of_deriving_from_the_login_one() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-2p", twoFactor = 0, passwordMode = 2)

        val result = newOrchestrator().login("carol@proton.test", "login-pass".toCharArray())

        // [V] WebClients loginHelper.getAuthTypes: PasswordMode TWO_PASSWORD -> an unlock step.
        assertEquals(LoginResult.SecondPasswordRequired(uid = "uid-2p", username = "carol@proton.test"), result)
        assertNull("no key password from the login password", secretStore.keyPassword())
        assertEquals("the session stays for the unlock step", "uid-2p", secretStore.uid())
    }

    @Test fun the_second_password_derives_the_key_password() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-2p", twoFactor = 0, passwordMode = 2)
        enqueueUserResponse(primaryKeyId = "kp-1")
        enqueueKeySaltsResponse(primaryKeyId = "kp-1", saltB64 = SAMPLE_SALT_B64)
        val tried = mutableListOf<String>()
        val orchestrator = newOrchestrator { _, pass ->
            tried += String(pass)
            true
        }
        orchestrator.login("carol", "login-pass".toCharArray())

        val second = "second-pass".toCharArray()
        val result = orchestrator.submitSecondPassword(second)

        assertEquals(LoginResult.Success(uid = "uid-2p", username = "carol"), result)
        assertEquals(keyPasswordFor("second-pass"), String(secretStore.keyPassword()!!, Charsets.UTF_8))
        assertEquals(listOf(keyPasswordFor("second-pass")), tried)
        assertTrue("the second password is zeroed", second.all { it == '\u0000' })
    }

    @Test fun a_wrong_second_password_is_rejected_and_the_session_kept_for_another_try() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-2p", twoFactor = 0, passwordMode = 2)
        enqueueUserResponse(primaryKeyId = "kp-1")
        enqueueKeySaltsResponse(primaryKeyId = "kp-1", saltB64 = SAMPLE_SALT_B64)
        enqueueUserResponse(primaryKeyId = "kp-1")
        enqueueKeySaltsResponse(primaryKeyId = "kp-1", saltB64 = SAMPLE_SALT_B64)
        val right = keyPasswordFor("right")
        val orchestrator = newOrchestrator { _, pass -> String(pass) == right }
        orchestrator.login("carol", "login-pass".toCharArray())

        val wrong = orchestrator.submitSecondPassword("wrong".toCharArray())

        assertEquals(
            LoginResult.Failed(reason = "second_password_rejected", uid = "uid-2p", username = "carol"),
            wrong
        )
        assertNull(secretStore.keyPassword())
        assertEquals("uid-2p", secretStore.uid())
        assertEquals(
            LoginResult.Success(uid = "uid-2p", username = "carol"),
            orchestrator.submitSecondPassword("right".toCharArray())
        )
    }

    @Test fun with_two_factor_the_second_password_comes_after_the_code() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-2p2f", twoFactor = 1, passwordMode = 2)
        server.enqueue(MockResponse().setBody("""{"Code":1000,"Scopes":["full"]}"""))
        val orchestrator = newOrchestrator()

        assertEquals(
            LoginResult.TwoFactorRequired(uid = "uid-2p2f", username = "dave"),
            orchestrator.login("dave", "login-pass".toCharArray())
        )
        assertEquals(
            LoginResult.SecondPasswordRequired(uid = "uid-2p2f", username = "dave"),
            orchestrator.submitTwoFactorCode("123456")
        )
        assertNull(secretStore.keyPassword())
    }

    @Test fun one_password_mode_whose_key_does_not_open_fails_at_sign_in_not_at_every_sync() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-locked", twoFactor = 0)
        enqueueUserResponse(primaryKeyId = "kp-1")
        enqueueKeySaltsResponse(primaryKeyId = "kp-1", saltB64 = SAMPLE_SALT_B64)

        val result = newOrchestrator { _, _ -> false }.login("erin", "p".toCharArray())

        assertEquals(
            LoginResult.Failed(reason = "key_unlock_failed", uid = "uid-locked", username = "erin"),
            result
        )
        assertNull(secretStore.keyPassword())
        assertNull("no half session left behind", secretStore.uid())
        assertNull(secretStore.accessToken())
    }

    @Test fun a_key_without_a_salt_is_refused_so_no_password_is_ever_stored() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-nosalt", twoFactor = 0)
        enqueueUserResponse(primaryKeyId = "kp-1")
        enqueueKeySaltsResponse(primaryKeyId = "kp-1", saltB64 = null)

        val result = newOrchestrator().login("frank", "plain".toCharArray())

        // The web client would use the password itself as the key password ("old auth
        // versions"); stored, that would be the user's password. Fail closed instead: signing in
        // once on proton.me upgrades such keys (loginActions.handleKeyUpgrade).
        assertEquals(LoginResult.Failed(reason = "key_salt_missing", uid = "uid-nosalt", username = "frank"), result)
        assertNull("no password stored as the key password", secretStore.keyPassword())
        assertNull("no half session left behind", secretStore.uid())
    }

    @Test fun submitSecondPassword_outside_two_password_mode_is_refused() = runTest {
        enqueueInfoResponse()
        enqueueAuthResponse(uid = "uid-x", twoFactor = 1)
        val orchestrator = newOrchestrator()
        orchestrator.login("gina", "p".toCharArray())

        val result = orchestrator.submitSecondPassword("s".toCharArray())

        assertEquals(LoginResult.Failed(reason = "unexpected_state", uid = "uid-x", username = "gina"), result)
    }

    // --- helpers ---

    private val acceptAllModulus = object : ProtonModulusVerifier {
        override fun verify(cleartext: String, armoredSignature: String) = ProtonModulusVerification.VALID
    }

    private fun newOrchestrator(
        primaryKeyOpens: (String, CharArray) -> Boolean = { _, _ -> true }
    ): SrpLoginOrchestrator = SrpLoginOrchestrator(
        api = api(),
        usersApi = usersApi(),
        srp = SrpClient(random = seededRandom()),
        secretStore = secretStore,
        session = session,
        serverProofVerifier = { _, _ -> true },
        modulusVerifier = acceptAllModulus,
        primaryKeyOpens = primaryKeyOpens
    )

    private fun apiFactory() = ProtonApiFactory(
        config = ProtonApiConfig(baseUrl = server.url("/").toString()),
        session = session
    )

    private fun api() = apiFactory().auth

    private fun usersApi() = apiFactory().users

    private fun seededRandom() = SecureRandom.getInstance("SHA1PRNG").apply { setSeed(byteArrayOf(7, 7, 7)) }

    private fun enqueueUserResponse(primaryKeyId: String) {
        server.enqueue(MockResponse().setBody(
            """
            {
                "Code":1000,
                "User":{
                    "ID":"user-1",
                    "Keys":[
                        {"ID":"$primaryKeyId","Version":3,"Primary":1,"Active":1,
                         "PrivateKey":"-----BEGIN PGP PRIVATE KEY BLOCK-----...",
                         "Fingerprint":"deadbeef","Flags":3}
                    ]
                }
            }
            """.trimIndent()
        ))
    }

    private fun enqueueKeySaltsResponse(primaryKeyId: String, saltB64: String?) {
        val salt = if (saltB64 == null) "null" else "\"$saltB64\""
        server.enqueue(MockResponse().setBody(
            """
            {
                "Code":1000,
                "KeySalts":[
                    {"ID":"$primaryKeyId","KeySalt":$salt}
                ]
            }
            """.trimIndent()
        ))
    }

    private fun modulusBytes(): ByteArray = N1024.toByteArray().let {
        if (it.isNotEmpty() && it[0] == 0.toByte() && it.size > 1) it.copyOfRange(1, it.size) else it
    }

    private fun wrapInPgpEnvelope(b64: String): String =
        "-----BEGIN PGP SIGNED MESSAGE-----\\nHash: SHA256\\n\\n$b64\\n" +
            "-----BEGIN PGP SIGNATURE-----\\nFAKE\\n-----END PGP SIGNATURE-----\\n"

    private fun enqueueSessionResponse(uid: String, accessToken: String) {
        server.enqueue(
            MockResponse().setBody(
                """{"Code":1000,"AccessToken":"$accessToken","RefreshToken":"r","TokenType":"Bearer","Scopes":[],"UID":"$uid"}"""
            )
        )
    }

    private fun enqueueInfoResponse(
        version: Int = 4,
        bB64: String = Base64.getEncoder().encodeToString(serverEphemeralBytes)
    ) {
        val modulusB64 = Base64.getEncoder().encodeToString(modulusBytes())
        val saltB64 = Base64.getEncoder().encodeToString(saltBytes)
        server.enqueue(MockResponse().setBody(
            """
            {
                "Modulus":"${wrapInPgpEnvelope(modulusB64)}",
                "ServerEphemeral":"$bB64",
                "Version":$version,
                "Salt":"$saltB64",
                "SRPSession":"session-id",
                "Code":1000
            }
            """.trimIndent()
        ))
    }

    private fun enqueueRawModulusInfoResponse() {
        val modulusB64 = Base64.getEncoder().encodeToString(modulusBytes())
        val saltB64 = Base64.getEncoder().encodeToString(saltBytes)
        val bB64 = Base64.getEncoder().encodeToString(serverEphemeralBytes)
        server.enqueue(MockResponse().setBody(
            """
            {
                "Modulus":"$modulusB64",
                "ServerEphemeral":"$bB64",
                "Version":4,
                "Salt":"$saltB64",
                "SRPSession":"session-id",
                "Code":1000
            }
            """.trimIndent()
        ))
    }

    private fun enqueueAuthResponse(uid: String, twoFactor: Int, passwordMode: Int = 1) {
        server.enqueue(MockResponse().setBody(
            """
            {
                "AccessToken":"access-token-XYZ",
                "RefreshToken":"refresh-token-XYZ",
                "TokenType":"Bearer",
                "ExpiresIn":86400,
                "UID":"$uid",
                "UserID":"user-1",
                "PasswordMode":$passwordMode,
                "TwoFactor":$twoFactor,
                "ServerProof":"${Base64.getEncoder().encodeToString(ByteArray(64) { 0x42 })}",
                "Code":1000
            }
            """.trimIndent()
        ))
    }
}
