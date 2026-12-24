// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.app.account

import android.accounts.AccountManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.pcontacts.app.logging.AndroidLogcatSink
import io.pcontacts.app.sync.SyncRunGate
import io.pcontacts.app.verification.CaptchaWebData
import io.pcontacts.core.logging.RedactingLogger
import io.pcontacts.core.sync.AuthBootstrap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The account was removed in Android's account settings, not with the app's "Sign out"
 * (ADR-0004, 2026-12-24). Android removes the account and its contacts and tells the
 * authenticator's package with this broadcast; the session, the secrets and the mappings are
 * the app's to remove. Not exported: the system sends it as the system uid.
 */
class AccountRemovedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val cleanup = RemovedAccountCleanup.onBroadcast(context.applicationContext, intent) ?: return
        val pending = goAsync()
        cleanup.invokeOnCompletion { pending.finish() }
    }
}

/** A wipe of what a removed account left behind: one at a time, and never under an account. */
internal object RemovedAccountCleanup {

    private const val SYNC_STOP_TIMEOUT_MILLIS = 3_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var last: Job? = null

    /**
     * The wipe for an "account removed" broadcast about one of our accounts; null for any other
     * broadcast. It runs only over a finished sign-in ([leftBehind]): the app's own sign-out
     * has wiped everything before it removes the account, and the half session of a sign-in
     * that follows at once is not this broadcast's to touch.
     */
    fun onBroadcast(
        context: Context,
        intent: Intent,
        leftBehind: (Context) -> Boolean = AuthBootstrap::holdsSignedInSession,
        wipe: suspend (Context, String?) -> List<String> = ::wipeStoredAccount
    ): Job? {
        if (intent.action != AccountManager.ACTION_ACCOUNT_REMOVED) return null
        if (intent.getStringExtra(AccountManager.KEY_ACCOUNT_TYPE) != PROTON_ACCOUNT_TYPE) return null
        return start(context, intent.getStringExtra(AccountManager.KEY_ACCOUNT_NAME), leftBehind, wipe)
    }

    /**
     * Starts the wipe, after any wipe already running. Nothing is wiped while an account of
     * ours exists, or when [leftBehind] finds nothing. A failure is logged, never thrown: there
     * is nobody to report it to, and the sign-in form runs the wipe again before a sign-in.
     */
    @Synchronized
    fun start(
        context: Context,
        accountName: String?,
        leftBehind: (Context) -> Boolean = { true },
        wipe: suspend (Context, String?) -> List<String> = ::wipeStoredAccount
    ): Job {
        val previous = last
        val job = scope.launch {
            previous?.join()
            val logger = RedactingLogger(tag = "AccountRemoved", sink = AndroidLogcatSink())
            try {
                val signedIn = AccountManager.get(context).getAccountsByType(PROTON_ACCOUNT_TYPE).isNotEmpty()
                if (signedIn || !leftBehind(context)) return@launch
                // A run the framework is still stopping must not write mappings back after the wipe.
                SyncRunGate.awaitIdle(SYNC_STOP_TIMEOUT_MILLIS)
                val errors = wipe(context, accountName)
                logger.warn { "wiped what a removed account left behind; failed steps=$errors" }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                logger.error(t) { "wipe after account removal failed" }
            }
        }
        last = job
        return job
    }

    /** Suspends until no wipe is running. */
    suspend fun await() {
        synchronized(this) { last }?.join()
    }

    private suspend fun wipeStoredAccount(context: Context, accountName: String?): List<String> =
        AuthBootstrap.createAccountRemovalCleanup(context).wipeAfterAccountRemoval(accountName)
            .also { CaptchaWebData.clear() }
}
