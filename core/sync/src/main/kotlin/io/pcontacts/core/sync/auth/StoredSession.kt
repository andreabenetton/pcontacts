// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.sync.auth

import io.pcontacts.core.proton.api.InMemorySession
import io.pcontacts.core.proton.api.retrofit.ProtonApiFactory
import io.pcontacts.core.storage.SecretStore

/** A session carrying the persisted tokens, so a request has `x-pm-uid` and `Authorization`. */
internal fun storedSession(secretStore: SecretStore) = InMemorySession().apply {
    val uid = secretStore.uid()
    val token = secretStore.accessToken()
    if (uid != null && token != null) update(uid = uid, accessToken = token)
}

/**
 * The 401 → `/auth/refresh` → retry wiring of [session], which [storedSession] built. Rotated
 * tokens go back into [secretStore] only while the session they were rotated for is still the
 * stored one: a refresh on its way during a sign-out used to write its tokens after the wipe
 * (review 2026-12-24). For the same reason the refresh token is read only for that session.
 */
internal fun storedRefreshConfig(secretStore: SecretStore, session: InMemorySession): ProtonApiFactory.RefreshConfig {
    val uid = session.uid()
    return ProtonApiFactory.RefreshConfig(
        mutableSession = session,
        getRefreshToken = { if (uid != null && secretStore.uid() == uid) secretStore.refreshToken() else null },
        onTokensRefreshed = { accessToken, refreshToken ->
            if (uid != null) secretStore.rotateTokens(uid, accessToken, refreshToken)
        }
    )
}
