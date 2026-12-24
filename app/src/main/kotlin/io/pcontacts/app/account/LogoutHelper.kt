// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

// detekt RedundantSuspendModifier requires type resolution to be accurate. We
// don't run detekt with TR, so `removeAccountBlocking` (which wraps a blocking
// AccountManager call via `withContext(ioDispatcher)`) gets flagged even though
// the suspend modifier is mandatory for the orchestrator's `suspend (Account)
// -> Boolean` lambda type.
@file:Suppress("RedundantSuspendModifier")

package io.pcontacts.app.account

import android.Manifest
import android.accounts.Account
import android.accounts.AccountManager
import android.content.ContentProviderClient
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import io.pcontacts.app.logging.AndroidLogcatSink
import io.pcontacts.app.sync.SyncRunGate
import io.pcontacts.app.verification.CaptchaWebData
import io.pcontacts.core.sync.AuthBootstrap
import io.pcontacts.core.sync.auth.LogoutResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Bridges the AccountManager + ContactsContract Android surfaces
 * to `LogoutOrchestrator`. The Settings UI's "Sign out" action
 * calls `signOut(account)`; the orchestrator handles the rest
 * (server revoke, ContactsContract wipe, Room wipe, SecretStore
 * wipe, AccountManager wipe).
 *
 * A sync that is running is stopped first, and nothing is wiped until
 * its work has ended: "Sign out" is available during a sync (issue
 * #121), and a run still writing would otherwise put contacts, mapping
 * rows or a refreshed token back after the wipe. If the run has not
 * ended within [syncStopTimeoutMillis] the sign-out is given up with
 * [LOGOUT_ERR_SYNC_RUNNING], nothing wiped, so the user can retry.
 *
 * A sign-out that has begun is not cancelled with its caller (review
 * 2026-12-24). The Settings screen runs it in a scope that ends with
 * the activity, so a rotation or a theme change during a sign-out
 * stopped it wherever it was: with the account switched off for sync
 * and never switched on again, or with the secrets wiped and the
 * account still there. Now it finishes, one sign-out at a time; a
 * second one, started from the screen that replaced the first, finds
 * the account gone and reports success.
 *
 * Holds the ContentProviderClient open only for the duration of
 * the call so we don't leak the provider connection.
 */
class LogoutHelper(
    private val context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val syncStopTimeoutMillis: Long = SYNC_STOP_TIMEOUT_MILLIS
) {

    suspend fun signOut(account: Account): LogoutResult = withContext(ioDispatcher) {
        require(account.type == PROTON_ACCOUNT_TYPE) {
            "LogoutHelper only handles accounts of type $PROTON_ACCOUNT_TYPE"
        }
        // From here the sign-out runs to its end, whatever becomes of the caller.
        withContext(NonCancellable) { signOutLock.withLock { signOutToTheEnd(account) } }
    }

    private suspend fun signOutToTheEnd(account: Account): LogoutResult {
        // An earlier sign-out that outlived its screen has finished meanwhile: nothing left to do.
        if (account !in AccountManager.get(context).getAccountsByType(PROTON_ACCOUNT_TYPE)) {
            return LogoutResult(contactsDeleted = 0, androidAccountRemoved = true, errors = emptyList())
        }
        val provider = contactsProviderOrNull()
        try {
            cancelAutoSync(account)
            if (!SyncRunGate.awaitIdle(syncStopTimeoutMillis)) return syncStillRunning(account)
            val orchestrator = AuthBootstrap.createLogoutOrchestrator(
                context = context,
                provider = provider,
                logSink = AndroidLogcatSink(),
                removeAndroidAccount = ::removeAccountBlocking
            )
            return orchestrator.logout(account).also { CaptchaWebData.clear() }
        } finally {
            // releaseUnstableContentProviderClient is API 24+; the unstable
            // variant doesn't kill our process if the provider dies, which
            // matters for the SyncAdapter's worker.
            @Suppress("DEPRECATION")
            provider?.release()
        }
    }

    /**
     * Null without Contacts access: the acquire would throw a SecurityException. The sign-out
     * runs all the same, so the session ends and the secrets go (review 2026-12-24); Android
     * deletes the account's contacts when the account is removed.
     */
    private fun contactsProviderOrNull(): ContentProviderClient? {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CONTACTS)
        if (granted != PackageManager.PERMISSION_GRANTED) return null
        return context.contentResolver.acquireContentProviderClient(ContactsContract.AUTHORITY)
    }

    /**
     * AccountManager.removeAccountExplicitly is synchronous and returns
     * true on success. Wrapped here so the orchestrator's lambda type
     * (`suspend (Account) -> Boolean`) is satisfied via `withContext`
     * for thread-correctness.
     */
    private suspend fun removeAccountBlocking(account: Account): Boolean =
        withContext(ioDispatcher) {
            AccountManager.get(context).removeAccountExplicitly(account)
        }

    private fun cancelAutoSync(account: Account) {
        // After logout we may briefly leave a phantom Account if removal
        // races with a periodic sync trigger; tell the sync framework to
        // forget about it explicitly. cancelSync also stops a run in
        // progress: the framework interrupts the adapter's thread.
        ContentResolver.setIsSyncable(account, ContactsContract.AUTHORITY, 0)
        ContentResolver.cancelSync(account, ContactsContract.AUTHORITY)
    }

    /** The account stays as it was, syncable again: [cancelAutoSync] had switched that off. */
    private fun syncStillRunning(account: Account): LogoutResult {
        ContentResolver.setIsSyncable(account, ContactsContract.AUTHORITY, 1)
        return LogoutResult(
            contactsDeleted = 0,
            androidAccountRemoved = false,
            errors = listOf(LOGOUT_ERR_SYNC_RUNNING)
        )
    }

    companion object {
        private val signOutLock = Mutex()
        const val LOGOUT_ERR_SYNC_RUNNING = "sync_still_running"
        private const val SYNC_STOP_TIMEOUT_MILLIS = 10_000L
    }
}
