// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.proton.api.http

import io.pcontacts.core.proton.api.InMemorySession
import io.pcontacts.core.proton.api.ProtonApiConfig
import io.pcontacts.core.proton.api.Session
import io.pcontacts.core.proton.api.retrofit.ProtonApiFactory
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import retrofit2.HttpException

/** The assembled client, driven through MockWebServer. */
class OkHttpClientFactoryTest {

    private lateinit var server: MockWebServer

    @Before fun setUp() {
        server = MockWebServer().apply { start() }
    }

    @After fun tearDown() {
        server.shutdown()
    }

    private companion object {
        /** Long enough for OkHttp's dispatcher thread to rethrow, were it going to. */
        const val SETTLE_MS = 200L
    }

    private fun apis(session: InMemorySession = InMemorySession(uid = "uid-1", accessToken = "access")) =
        ProtonApiFactory(config = ProtonApiConfig(baseUrl = server.url("/").toString()), session = session)

    @Test fun a_secret_store_failure_inside_the_chain_fails_the_call_and_not_the_process() = runTest {
        // Review 2026-12-24: OkHttp rethrew it on its dispatcher thread, where nothing catches it.
        val uncaught = mutableListOf<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught += e }
        val brokenStore = object : Session {
            override fun uid(): String = error("Keystore unavailable")
            override fun accessToken(): String? = null
        }
        try {
            val apis = ProtonApiFactory(ProtonApiConfig(baseUrl = server.url("/").toString()), brokenStore)
            try {
                apis.users.getUser()
                fail("the call went through")
            } catch (e: RequestSetupException) {
                assertTrue(e.cause is IllegalStateException)
            }
            Thread.sleep(SETTLE_MS)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
        assertTrue("nothing reached a thread's uncaught handler: $uncaught", uncaught.isEmpty())
        assertEquals(0, server.requestCount)
    }

    @Test fun a_redirect_is_not_followed() = runTest {
        // Review 2026-12-24: a redirect to an IP literal skips the DNS guard, and the request
        // went there with its session headers.
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/elsewhere").toString()))
        server.enqueue(MockResponse().setBody("""{"Code":1000,"User":{"ID":"user-1","Keys":[]}}"""))

        try {
            apis().users.getUser()
            fail("the redirect was followed")
        } catch (e: HttpException) {
            assertEquals(302, e.code())
        }
        assertEquals(1, server.requestCount)
    }
}
