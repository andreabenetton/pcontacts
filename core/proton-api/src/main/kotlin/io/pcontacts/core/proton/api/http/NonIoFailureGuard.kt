// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.proton.api.http

import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

/**
 * First in the chain, so it sees what every other interceptor and the authenticator throw.
 *
 * OkHttp reports an [IOException] to the caller. Anything else it also rethrows on its own
 * dispatcher thread for a call made with `enqueue`, which is how Retrofit makes a suspend call:
 * nothing catches it there and the process dies. The session, the verification tokens and the
 * refreshed tokens are read from and written to the secret store inside this chain, and a
 * Keystore or commit failure there is not an [IOException]. Here it becomes one: the call
 * fails and the sync reports it.
 */
internal class NonIoFailureGuard : Interceptor {

    // Whatever it is, the alternative is a crash; the cause travels with the exception.
    @Suppress("TooGenericExceptionCaught")
    override fun intercept(chain: Interceptor.Chain): Response =
        try {
            chain.proceed(chain.request())
        } catch (e: RuntimeException) {
            throw RequestSetupException(e)
        }
}

/** A request failed inside the client, before or after the network, on something that is not I/O. */
class RequestSetupException(cause: RuntimeException) :
    IOException("request failed inside the client: ${cause.javaClass.simpleName}", cause)
