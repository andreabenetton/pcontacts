// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.proton.api

/**
 * Static configuration the HTTP layer needs: base URL, the
 * `x-pm-appversion` value, optional locale.
 *
 * The `x-pm-appversion` value is a client identifier that selects a
 * server-side API *contract*, and Proton derives from it what the session
 * can do (ADR-0028). `[V]` live 2026-12-23: `android-mail@7.12.14` signs in
 * on an unauthenticated session opened first, and Proton lists that session
 * as `PgpV6Capable`; a session of `android-mail@3.0.12`, the value until
 * 2.6.2, is listed as not capable. Without a session, `auth/info` is
 * accepted only from 2.0.0 through 3.0.12 (`[V]` live 2026-07-28), which is
 * why the value and the session-first flow must change together.
 *
 * When the pinned version ages out, Proton responds with `Code: 5003`
 * (force upgrade) `[V]` or `5004` (API version unsupported) `[A]`.
 * [io.pcontacts.core.proton.api.http.AppVersionRejectionInterceptor]
 * detects these codes and throws
 * [io.pcontacts.core.proton.api.http.AppVersionRejectedException],
 * letting callers distinguish "needs app update" from transient IO
 * errors. See `docs/API_RESEARCH.md` §2 for the full validation
 * matrix.
 */
data class ProtonApiConfig(
    val baseUrl: String = "https://mail-api.proton.me/",
    val appVersion: String = "android-mail@$DEFAULT_APP_VERSION",
    val locale: String? = null
) {
    init {
        require(baseUrl.endsWith("/")) { "baseUrl must end with '/'" }
        require(appVersion.isNotBlank()) { "appVersion must not be blank" }
    }

    companion object {
        const val DEFAULT_APP_VERSION: String = "7.12.14"
    }
}
