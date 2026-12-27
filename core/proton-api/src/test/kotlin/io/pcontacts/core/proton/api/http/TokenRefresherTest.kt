// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.proton.api.http

import io.pcontacts.core.proton.api.InMemorySession
import io.pcontacts.core.proton.api.auth.AuthRequest
import io.pcontacts.core.proton.api.auth.AuthResponse
import io.pcontacts.core.proton.api.auth.InfoRequest
import io.pcontacts.core.proton.api.auth.InfoResponse
import io.pcontacts.core.proton.api.auth.ProtonAuthApi
import io.pcontacts.core.proton.api.auth.RefreshRequest
import io.pcontacts.core.proton.api.auth.RefreshResponse
import io.pcontacts.core.proton.api.auth.SessionResponse
import io.pcontacts.core.proton.api.auth.TwoFactorRequest
import io.pcontacts.core.proton.api.auth.TwoFactorResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class TokenRefresherTest {

    @Test fun first_refresh_rotates_session_and_persists_via_callback() {
        val session = InMemorySession(uid = "uid-1", accessToken = "stale-access")
        val persisted = mutableListOf<Pair<String, String>>()
        val refresher = TokenRefresher(
            refreshOnlyAuthApi = SuccessRefreshApi(newAccessToken = "fresh-access", newRefreshToken = "fresh-refresh"),
            mutableSession = session,
            getRefreshToken = { "stored-refresh" },
            onTokensRefreshed = { a, r -> persisted += a to r }
        )

        val ok = refresher.refreshIfStillStale(tokenObservedDuring401 = "stale-access")

        assertTrue(ok)
        assertEquals("fresh-access", session.accessToken())
        assertEquals(listOf("fresh-access" to "fresh-refresh"), persisted)
    }

    @Test fun second_caller_with_a_stale_observation_uses_the_already_refreshed_token() {
        val session = InMemorySession(uid = "uid-1", accessToken = "current-access")
        // After the "first refresh" happened, the session holds current-access.
        // A second 401 with the OLDER observation must NOT trigger another refresh.
        val fake = SuccessRefreshApi(newAccessToken = "should-not-be-issued", newRefreshToken = "x")
        val refresher = TokenRefresher(
            refreshOnlyAuthApi = fake,
            mutableSession = session,
            getRefreshToken = { "stored-refresh" },
            onTokensRefreshed = { _, _ -> }
        )

        val ok = refresher.refreshIfStillStale(tokenObservedDuring401 = "older-stale")

        assertTrue(ok)
        assertEquals(0, fake.callCount)   // single-flight short-circuit
    }

    @Test fun refresh_call_failure_returns_false_and_leaves_session_intact() {
        val session = InMemorySession(uid = "uid-1", accessToken = "stale")
        val refresher = TokenRefresher(
            refreshOnlyAuthApi = ThrowingRefreshApi(),
            mutableSession = session,
            getRefreshToken = { "stored-refresh" },
            onTokensRefreshed = { _, _ -> error("must not persist on failure") }
        )

        val ok = refresher.refreshIfStillStale(tokenObservedDuring401 = "stale")

        assertFalse(ok)
        assertEquals("stale", session.accessToken())
    }

    private fun refresherAnswering(status: Int) = TokenRefresher(
        refreshOnlyAuthApi = object : NoOpAuthApi() {
            override suspend fun refresh(request: RefreshRequest): RefreshResponse =
                throw retrofit2.HttpException(
                    retrofit2.Response.error<Any>(status, okhttp3.ResponseBody.Companion.run { "{}".toResponseBody() })
                )
        },
        mutableSession = InMemorySession(uid = "uid-1", accessToken = "stale"),
        getRefreshToken = { "stored-refresh" },
        onTokensRefreshed = { _, _ -> error("must not persist") }
    )

    @Test fun a_refresh_refused_with_400_401_or_422_means_the_session_was_revoked() {
        // [V] WebClients refreshHandlers.ts SESSION_INVALID_REFRESH_STATUSES. Seen live 2026-10-06:
        // turning on two-password mode on the web revoked the phone's session, and the sync
        // retried the 401 for good instead of asking to sign in again.
        for (status in listOf(400, 401, 422)) {
            val thrown = runCatching { refresherAnswering(status).refreshIfStillStale("stale") }.exceptionOrNull()
            assertTrue(
                "status $status: expected SessionRevokedException, was $thrown",
                thrown is SessionRevokedException
            )
        }
    }

    @Test fun a_refresh_answered_429_or_5xx_is_retried_later_not_a_revoked_session() {
        for (status in listOf(409, 429, 500, 503)) {
            assertFalse("status $status", refresherAnswering(status).refreshIfStillStale("stale"))
        }
    }

    @Test fun no_stored_refresh_token_returns_false_without_calling_the_api() {
        val session = InMemorySession(uid = "uid-1", accessToken = "stale")
        val fake = SuccessRefreshApi(newAccessToken = "x", newRefreshToken = "y")
        val refresher = TokenRefresher(
            refreshOnlyAuthApi = fake,
            mutableSession = session,
            getRefreshToken = { null },     // user logged out / never had a refresh token
            onTokensRefreshed = { _, _ -> error("must not persist") }
        )

        assertFalse(refresher.refreshIfStillStale(tokenObservedDuring401 = "stale"))
        assertEquals(0, fake.callCount)
    }

    @Test fun refresh_9001_propagates_HumanVerificationRequiredException() {
        val session = InMemorySession(uid = "uid-1", accessToken = "stale")
        val hvApi = object : NoOpAuthApi() {
            override suspend fun refresh(request: RefreshRequest): RefreshResponse =
                throw HumanVerificationRequiredException(
                    verificationUrl = "https://verify.proton.me/?token=t&methods=captcha"
                )
        }
        val refresher = TokenRefresher(
            refreshOnlyAuthApi = hvApi,
            mutableSession = session,
            getRefreshToken = { "stored-refresh" },
            onTokensRefreshed = { _, _ -> error("must not persist") }
        )

        val thrown = runCatching {
            refresher.refreshIfStillStale(tokenObservedDuring401 = "stale")
        }.exceptionOrNull()

        assertTrue(
            "expected HumanVerificationRequiredException, was $thrown",
            thrown is HumanVerificationRequiredException
        )
        // Session left intact — captcha completion happens out of band; on
        // retry the same refresh attempt will run with the new HV headers.
        assertEquals("stale", session.accessToken())
    }

    @Test fun a_refresh_refused_for_the_client_version_propagates_as_that_refusal() {
        val session = InMemorySession(uid = "uid-1", accessToken = "stale")
        val rejectingApi = object : NoOpAuthApi() {
            override suspend fun refresh(request: RefreshRequest): RefreshResponse =
                throw AppVersionRejectedException(protonCode = 5003)
        }
        val refresher = TokenRefresher(
            refreshOnlyAuthApi = rejectingApi,
            mutableSession = session,
            getRefreshToken = { "stored-refresh" },
            onTokensRefreshed = { _, _ -> error("must not persist") }
        )

        val thrown = runCatching {
            refresher.refreshIfStillStale(tokenObservedDuring401 = "stale")
        }.exceptionOrNull()

        // Returned as "refresh failed", the caller was left with the 401 that started the
        // refresh and the run went on as if one request had failed (review 2026-12-27).
        assertTrue("expected AppVersionRejectedException, was $thrown", thrown is AppVersionRejectedException)
        assertEquals("stale", session.accessToken())
    }

    @Test fun concurrent_callers_observing_the_same_stale_token_fire_exactly_one_refresh() {
        val session = InMemorySession(uid = "uid-1", accessToken = "stale")
        // A refresh API that counts invocations AND blocks until released so
        // we can pile concurrent callers behind the lock.
        val gate = CountDownLatch(1)
        val callCount = AtomicInteger(0)
        val gatedApi = object : NoOpAuthApi() {
            override suspend fun refresh(request: RefreshRequest): RefreshResponse {
                callCount.incrementAndGet()
                gate.await(2, TimeUnit.SECONDS)
                return RefreshResponse(
                    accessToken = "fresh", refreshToken = "fresh-r",
                    tokenType = "Bearer", expiresIn = 86400, uid = "uid-1"
                )
            }
        }
        val refresher = TokenRefresher(
            refreshOnlyAuthApi = gatedApi,
            mutableSession = session,
            getRefreshToken = { "stored-refresh" },
            onTokensRefreshed = { _, _ -> }
        )

        val pool = Executors.newFixedThreadPool(4)
        val results = (1..4).map {
            pool.submit<Boolean> { refresher.refreshIfStillStale("stale") }
        }
        // Give the first caller a moment to acquire the lock + enter the await.
        Thread.sleep(100)
        gate.countDown()
        results.forEach { f -> assertTrue(f.get(5, TimeUnit.SECONDS)) }
        pool.shutdown()

        // Exactly one refresh call across 4 concurrent attempts.
        assertEquals(1, callCount.get())
        assertEquals("fresh", session.accessToken())
    }

    // ---- fakes ----

    private class SuccessRefreshApi(
        private val newAccessToken: String,
        private val newRefreshToken: String
    ) : NoOpAuthApi() {
        var callCount = 0
            private set
        override suspend fun refresh(request: RefreshRequest): RefreshResponse {
            callCount += 1
            assertNotNull(request.refreshToken)
            return RefreshResponse(
                accessToken = newAccessToken,
                refreshToken = newRefreshToken,
                tokenType = "Bearer",
                expiresIn = 86400,
                uid = "uid-1"
            )
        }
    }

    private class ThrowingRefreshApi : NoOpAuthApi() {
        override suspend fun refresh(request: RefreshRequest): RefreshResponse {
            throw java.io.IOException("simulated network failure")
        }
    }

    private open class NoOpAuthApi : ProtonAuthApi {
        override suspend fun createSession(): SessionResponse = error("not used")
        override suspend fun getInfo(request: InfoRequest): InfoResponse = error("not used")
        override suspend fun auth(request: AuthRequest): AuthResponse = error("not used")
        override suspend fun auth2FA(request: TwoFactorRequest): TwoFactorResponse = error("not used")
        override suspend fun refresh(request: RefreshRequest): RefreshResponse = error("override me")
        override suspend fun revoke() {}
    }
}
