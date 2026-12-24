// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.proton.api.http

import io.pcontacts.core.proton.api.Session
import okhttp3.Interceptor
import okhttp3.Response

/**
 * Attaches `x-pm-uid` and `Authorization: Bearer <AccessToken>` when the
 * session has them. Only `auth/v4/sessions`, which opens the unauthenticated
 * session, travels without them: `core/v4/auth/info` and `core/v4/auth` are
 * sent on that session's UID and token (ADR-0028), matching the Proton web
 * client behavior.
 *
 * The 401 → refresh dance is handled by `RefreshingAuthenticator` (the
 * OkHttp Authenticator API, not this Interceptor).
 */
class AuthInterceptor(
    private val session: Session
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val uid = session.uid()
        val token = session.accessToken()
        if (uid == null || token == null) {
            return chain.proceed(original)
        }
        val authed = original.newBuilder()
            .header("x-pm-uid", uid)
            .header("Authorization", "Bearer $token")
            .build()
        return chain.proceed(authed)
    }
}
