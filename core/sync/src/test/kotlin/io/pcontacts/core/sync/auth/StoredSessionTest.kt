// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.sync.auth

import io.pcontacts.core.storage.InMemorySecretStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StoredSessionTest {

    private val store = InMemorySecretStore().apply {
        setUid("uid-1")
        setTokens("access", "refresh")
    }

    @Test fun a_refresh_of_the_stored_session_reads_and_stores_its_tokens() {
        val config = storedRefreshConfig(store, storedSession(store))

        assertEquals("refresh", config.getRefreshToken())
        config.onTokensRefreshed("access-2", "refresh-2")

        assertEquals("access-2", store.accessToken())
        assertEquals("refresh-2", store.refreshToken())
    }

    @Test fun a_refresh_that_lands_after_the_sign_out_writes_nothing_back() {
        // Review 2026-12-24: a sync's refresh on its way during sign-out wrote its tokens after the wipe.
        val config = storedRefreshConfig(store, storedSession(store))
        store.logout()

        config.onTokensRefreshed("access-2", "refresh-2")

        assertNull(store.accessToken())
        assertNull(store.refreshToken())
    }

    @Test fun a_client_of_the_old_session_never_uses_the_tokens_of_a_new_sign_in() {
        val config = storedRefreshConfig(store, storedSession(store))
        store.logout()
        store.setUid("uid-2")
        store.setTokens("access-b", "refresh-b")

        assertNull(config.getRefreshToken())
        config.onTokensRefreshed("access-2", "refresh-2")

        assertEquals("access-b", store.accessToken())
    }
}
