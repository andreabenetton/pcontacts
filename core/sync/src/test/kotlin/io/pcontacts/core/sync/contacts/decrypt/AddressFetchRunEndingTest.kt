// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.sync.contacts.decrypt

import io.pcontacts.core.logging.NoOpSink
import io.pcontacts.core.logging.RedactingLogger
import io.pcontacts.core.proton.api.addresses.GetAddressesResponse
import io.pcontacts.core.proton.api.addresses.ProtonAddressesApi
import io.pcontacts.core.proton.api.http.AppVersionRejectedException
import io.pcontacts.core.proton.api.http.HumanVerificationRequiredException
import io.pcontacts.core.proton.api.http.SessionRevokedException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Loading the account's addresses may fail without ending the run: the user keys alone read
 * most cards. A failure of the whole run is not that (ADR-0029, rule 5): it used to be read as
 * "no address keys", and the run went on (review 2026-12-27).
 */
class AddressFetchRunEndingTest {

    private val logger = RedactingLogger(tag = "t", sink = NoOpSink)

    private suspend fun fetchFailingWith(failure: Exception): Result<List<*>> {
        val api = object : ProtonAddressesApi {
            override suspend fun getAddresses(): GetAddressesResponse = throw failure
        }
        return runCatching { ContactDecryptBootstrap.fetchAddressesOrEmpty(api, logger) }
    }

    @Test fun a_revoked_session_ends_the_run() = runTest {
        val failure = SessionRevokedException(httpStatus = 401)

        assertSame(failure, fetchFailingWith(failure).exceptionOrNull())
    }

    @Test fun a_refused_client_version_ends_the_run() = runTest {
        val failure = AppVersionRejectedException(protonCode = 5003)

        assertSame(failure, fetchFailingWith(failure).exceptionOrNull())
    }

    @Test fun a_verification_request_ends_the_run() = runTest {
        val failure = HumanVerificationRequiredException(verificationUrl = "https://verify.proton.me/?token=t")

        assertSame(failure, fetchFailingWith(failure).exceptionOrNull())
    }

    @Test fun an_address_service_failure_leaves_the_address_keys_out_and_the_run_goes_on() = runTest {
        val result = fetchFailingWith(IOException("timeout"))

        assertTrue(result.getOrThrow().isEmpty())
    }
}
