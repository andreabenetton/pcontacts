// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.sync.contacts

import android.accounts.Account
import io.pcontacts.core.proton.api.http.AppVersionRejectedException
import io.pcontacts.core.proton.api.http.SessionRevokedException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A failure of the whole run ends the pull (ADR-0029, rule 5). Each fetch used to be "skipped
 * (fetch failed)", and the run ended as a completed one with every contact failed, so the
 * adapter never asked for the sign-in or the update (review 2026-12-24, M1 and M2).
 */
class ContactDetailSyncRunEndingTest {

    private val account = Account("alice@proton.me", "io.pcontacts.account")

    private suspend fun pullEndingWith(failure: Exception): Pair<Throwable?, DetailFakeContactMapDao> {
        val api = DetailFakeApi(
            metadataPages = listOf(metaPage(meta("c1", 100L), meta("c2", 100L))),
            contacts = emptyMap()
        ).apply { fetchFailure = failure }
        val dao = DetailFakeContactMapDao()
        val thrown = runCatching { newEngine(api, dao, DetailFakeApplier(base = 1L)).sync(account) }.exceptionOrNull()
        return thrown to dao
    }

    @Test fun a_revoked_session_ends_the_pull_and_writes_nothing() = runTest {
        val failure = SessionRevokedException(httpStatus = 401)

        val (thrown, dao) = pullEndingWith(failure)

        assertEquals(failure, thrown)
        assertTrue(dao.snapshot().isEmpty())
    }

    @Test fun a_refused_client_version_ends_the_pull_and_writes_nothing() = runTest {
        val failure = AppVersionRejectedException(5003)

        val (thrown, dao) = pullEndingWith(failure)

        assertEquals(failure, thrown)
        assertTrue(dao.snapshot().isEmpty())
    }
}
