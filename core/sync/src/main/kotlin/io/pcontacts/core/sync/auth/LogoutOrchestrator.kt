// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.sync.auth

import android.accounts.Account
import io.pcontacts.core.logging.Logger
import io.pcontacts.core.logging.NoOpSink
import io.pcontacts.core.logging.RedactingLogger
import io.pcontacts.core.proton.api.InMemorySession
import io.pcontacts.core.proton.api.auth.ProtonAuthApi
import io.pcontacts.core.storage.SecretStore
import io.pcontacts.core.storage.UserPreferences
import io.pcontacts.core.storage.db.dao.ContactMapDao
import io.pcontacts.core.storage.db.dao.OutboxDao
import io.pcontacts.core.storage.db.dao.SyncStateDao
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Per plan §5 + §17 task 19. End-to-end logout in five steps:
 *
 *   1. Server-side revoke   — DELETE /core/v4/auth so the session UID is
 *                             invalidated and the access/refresh tokens
 *                             can no longer be used.
 *   2. Delete RawContacts   — Remove every Data row our account owns
 *                             from the system Contacts app.
 *   3. Clear Room mapping   — Wipe `contact_map` + the per-account
 *                             `sync_state` row so a future sign-in
 *                             starts from a clean slate.
 *   4. SecretStore.logout() — Zero every persisted secret (UID,
 *                             AccessToken, RefreshToken, keyPassword)
 *                             and delete the Keystore AEAD KEK
 *                             (ADR-0009).
 *   5. AccountManager wipe  — Remove the Android `Account` so the
 *                             system Settings → Accounts screen stops
 *                             showing it.
 *
 * Steps 1–3 are best-effort: a failure logs (non-sensitive) and
 * continues, because the user has chosen to sign out and the local
 * cleanup MUST happen even if the server is unreachable. Step 4 is
 * mandatory: it is what makes the device "safe to hand to someone
 * else", and `SecretStore.logout()` is durable (synchronous commit,
 * verified Keystore alias deletion) and throws when it is not. When it
 * throws, the sign-out is **aborted**: step 5 is skipped so the
 * Android account stays, the UI reports the failure, and the user can
 * retry — never a signed-out screen over secrets still on disk. Step 5
 * is the UX bookkeeping.
 *
 * Per CLAUDE.md anti-patterns the AccountManager call lives in :app
 * (the only module that depends on AccountManager); we take it as a
 * lambda.
 */
// Every parameter is an injectable seam (API, stores, DAOs, platform lambdas).
@Suppress("LongParameterList")
class LogoutOrchestrator(
    private val authApi: ProtonAuthApi,
    private val secretStore: SecretStore,
    private val session: InMemorySession,
    private val contactMapDao: ContactMapDao,
    private val outboxDao: OutboxDao,
    private val syncStateDao: SyncStateDao,
    private val userPreferences: UserPreferences,
    /** Deletes every RawContact owned by `account`; returns the row count. */
    private val deleteAllContactsFor: suspend (Account) -> Int,
    /** Removes the Android Account; returns true on success. */
    private val removeAndroidAccount: suspend (Account) -> Boolean,
    /** Empties `proton_adjustment`: its rows name contacts of the account that is leaving. */
    private val clearAdjustments: suspend () -> Unit = {},
    private val logger: Logger = RedactingLogger(tag = "Logout", sink = NoOpSink)
) {

    // Every extra throw rethrows a cancellation: a cancelled logout must not look like a finished one.
    @Suppress("ThrowsCount")
    suspend fun logout(account: Account): LogoutResult {
        val errors = ArrayList<String>(5)

        // 1) Server-side revoke. Failure here is non-fatal — the user
        //    expects to sign out even when offline. Without a session
        //    (the 1.x secret file was purged, ADR-0009) there is nothing
        //    to revoke: the old session stays valid server-side until it
        //    expires or the user revokes it in the Proton account settings.
        if (session.uid() == null) {
            logger.warn { "no session to revoke; the previous session expires on its own" }
        } else {
            try {
                authApi.revoke()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                logger.warn(t) { "server-side revoke failed; continuing with local wipe" }
                errors += LOGOUT_ERR_REVOKE
            }
        }

        // 2) Delete RawContacts.
        val contactsDeleted = try {
            deleteAllContactsFor(account)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.error(t) { "delete RawContacts failed" }
            errors += LOGOUT_ERR_CONTACTS
            0
        }

        // 3) Clear Room mapping + per-account sync state + outbox + the
        //    account's sync bookkeeping in the preferences.
        clearSyncState(account.name, errors)

        // 4) SecretStore wipe + Keystore alias deletion + session clear.
        //    Mandatory: on failure the account stays so the user can retry.
        try {
            secretStore.logout()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.error(t) { "SecretStore.logout() failed; keeping the Android account so sign-out can be retried" }
            errors += LOGOUT_ERR_SECRETSTORE
            session.clear()
            return LogoutResult(
                contactsDeleted = contactsDeleted,
                androidAccountRemoved = false,
                errors = errors.toList()
            )
        }
        session.clear()

        // 5) Remove the Android Account so the system Settings screen
        //    reflects the signed-out state.
        val androidAccountRemoved = try {
            removeAndroidAccount(account)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.error(t) { "AccountManager.removeAccountExplicitly failed" }
            errors += LOGOUT_ERR_ACCOUNT_MANAGER
            false
        }

        logger.info {
            "logout done — contactsDeleted=$contactsDeleted " +
                "accountRemoved=$androidAccountRemoved errors=${errors.size}"
        }
        return LogoutResult(
            contactsDeleted = contactsDeleted,
            androidAccountRemoved = androidAccountRemoved,
            errors = errors.toList()
        )
    }

    /**
     * The Android account was removed outside the app (the system's account settings), so no
     * sign-out ran: the session stayed valid and the secrets and mappings stayed on the device
     * (review 2026-12-24). What is on the device goes first, the secrets before anything else;
     * the session is revoked afterwards with what [session] still holds in memory, for at most
     * [revokeTimeoutMillis], because the caller may be a broadcast receiver on a short clock.
     * The contacts are not touched: the Contacts provider removes the rows of an account that
     * is gone. [accountName] is null when the caller does not know which account it was.
     * Returns the steps that failed.
     */
    suspend fun wipeAfterAccountRemoval(
        accountName: String?,
        revokeTimeoutMillis: Long = REVOKE_TIMEOUT_MILLIS
    ): List<String> {
        val errors = ArrayList<String>(3)
        try {
            secretStore.logout()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.error(t) { "SecretStore.logout() failed after the account was removed" }
            errors += LOGOUT_ERR_SECRETSTORE
        }
        clearSyncState(accountName, errors)
        if (session.uid() != null && !revokeWithin(revokeTimeoutMillis)) {
            logger.warn { "the removed account's session was not revoked; it expires on its own" }
            errors += LOGOUT_ERR_REVOKE
        }
        session.clear()
        logger.info { "wipe after account removal done errors=${errors.size}" }
        return errors
    }

    private suspend fun revokeWithin(timeoutMillis: Long): Boolean = withTimeoutOrNull(timeoutMillis) {
        try {
            authApi.revoke()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.warn(t) { "server-side revoke failed" }
            false
        }
    } ?: false

    private suspend fun clearSyncState(accountName: String?, errors: MutableList<String>) {
        try {
            contactMapDao.deleteAll()
            outboxDao.deleteAll()
            accountName?.let { syncStateDao.delete(it) }
            clearAdjustments()
            userPreferences.clearSyncState()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.error(t) { "clear Room mapping failed" }
            errors += LOGOUT_ERR_ROOM
        }
    }

    companion object {
        private const val REVOKE_TIMEOUT_MILLIS = 5_000L
        const val LOGOUT_ERR_REVOKE = "revoke_failed"
        const val LOGOUT_ERR_CONTACTS = "contacts_delete_failed"
        const val LOGOUT_ERR_ROOM = "room_clear_failed"
        const val LOGOUT_ERR_SECRETSTORE = "secretstore_wipe_failed"
        const val LOGOUT_ERR_ACCOUNT_MANAGER = "account_remove_failed"
    }
}

/**
 * Summary surfaced to the UI / log. `successful` is true iff every
 * step finished without error; otherwise inspect `errors` (string
 * codes, non-sensitive) to surface the right message.
 */
data class LogoutResult(
    val contactsDeleted: Int,
    val androidAccountRemoved: Boolean,
    val errors: List<String>
) {
    val successful: Boolean get() = errors.isEmpty()
}
