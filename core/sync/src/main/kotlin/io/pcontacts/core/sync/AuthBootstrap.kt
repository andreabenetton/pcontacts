// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.sync

import android.accounts.Account
import android.content.ContentProviderClient
import android.content.Context
import io.pcontacts.core.contactswriter.BatchApplier
import io.pcontacts.core.crypto.srp.SrpClient
import io.pcontacts.core.logging.LogSink
import io.pcontacts.core.logging.NoOpSink
import io.pcontacts.core.logging.RedactingLogger
import io.pcontacts.core.proton.api.InMemorySession
import io.pcontacts.core.proton.api.ProtonApiConfig
import io.pcontacts.core.proton.api.retrofit.ProtonApiFactory
import io.pcontacts.core.storage.EncryptedSecretStore
import io.pcontacts.core.storage.SecretStore
import io.pcontacts.core.storage.SharedPreferencesUserPreferences
import io.pcontacts.core.storage.db.DatabaseFactory
import io.pcontacts.core.sync.auth.LogoutOrchestrator
import io.pcontacts.core.sync.auth.SecretStoreHumanVerificationSource
import io.pcontacts.core.sync.auth.SrpLoginOrchestrator
import io.pcontacts.core.sync.auth.storedRefreshConfig
import io.pcontacts.core.sync.auth.storedSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Single composition root for the login + logout flows. `:app`'s
 * LoginActivity calls `createLoginOrchestrator(applicationContext)`
 * and hands the result to the LoginViewModel. The account-removal
 * surface calls `createLogoutOrchestrator(...)` with the live
 * ContentProviderClient + an AccountManager-bound removal callback.
 *
 * Keeping the wiring here means :feature:onboarding never has to
 * know about ProtonApiFactory, EncryptedSecretStore, or SrpClient
 * — and the boundary rule from ADR-0011 ("feature modules reach
 * :core:crypto / :core:proton-api only through :core:sync") stays
 * mechanically true at the import level.
 */
object AuthBootstrap {

    /**
     * Whether this install was just upgraded from 1.x: opening the secret
     * store purges the old file (ADR-0009) and raises the flag, which the
     * app then acts on by signing the stale account out and explaining the
     * one-time re-login on the sign-in screen. Cheap: no Keystore access.
     */
    fun storageUpgradePending(context: Context): Boolean {
        val appContext = context.applicationContext
        EncryptedSecretStore.create(appContext)
        return SharedPreferencesUserPreferences(appContext).secretsStorageUpgraded
    }

    fun createLoginOrchestrator(
        context: Context,
        logSink: LogSink = NoOpSink
    ): SrpLoginOrchestrator {
        val appContext = context.applicationContext
        val secretStore: SecretStore = EncryptedSecretStore.create(appContext)
        val session = InMemorySession()
        val apis = ProtonApiFactory(
            config = ProtonApiConfig(),
            session = session,
            humanVerificationTokens = SecretStoreHumanVerificationSource(secretStore)
        )
        return SrpLoginOrchestrator(
            api = apis.auth,
            usersApi = apis.users,
            srp = SrpClient(),
            secretStore = secretStore,
            session = session,
            logger = RedactingLogger(tag = "SrpLogin", sink = logSink)
        )
    }

    /**
     * Builds a LogoutOrchestrator. The caller passes a
     * ContentProviderClient (for ContactsContract delete) and an
     * AccountManager-bound removal callback — both are
     * permission-sensitive resources only :app holds.
     *
     * Hydrates the session from persisted tokens so the /auth DELETE
     * carries x-pm-uid + Authorization.
     *
     * [provider] is null when the app has lost Contacts access. The sign-out
     * still runs (review 2026-12-24: it was refused, so someone who had
     * revoked the permission could not end the session or wipe the secrets);
     * the contacts are then left to Android, which deletes the rows of an
     * account when the account is removed.
     */
    fun createLogoutOrchestrator(
        context: Context,
        provider: ContentProviderClient?,
        logSink: LogSink = NoOpSink,
        removeAndroidAccount: suspend (Account) -> Boolean
    ): LogoutOrchestrator {
        val appContext = context.applicationContext
        val secretStore = EncryptedSecretStore.create(appContext)
        val refreshConfig = storedRefreshConfig(secretStore, storedSession(secretStore))
        val applier = provider?.let(::BatchApplier)
        return logoutOrchestrator(
            appContext,
            secretStore,
            refreshConfig,
            deleteAllContactsFor = { account ->
                if (applier == null) 0 else withContext(Dispatchers.IO) { applier.deleteAllForAccount(account) }
            },
            removeAndroidAccount = removeAndroidAccount,
            logSink = logSink
        )
    }

    /**
     * A LogoutOrchestrator for an Android account that was removed outside the app; the caller
     * runs [LogoutOrchestrator.wipeAfterAccountRemoval] on it. That revokes the session after
     * the store is wiped, so the refresh token is read here and kept in memory, and tokens a
     * refresh returns are not stored again.
     */
    fun createAccountRemovalCleanup(context: Context, logSink: LogSink = NoOpSink): LogoutOrchestrator {
        val appContext = context.applicationContext
        val secretStore = EncryptedSecretStore.create(appContext)
        val session = storedSession(secretStore)
        val refreshToken = secretStore.refreshToken()
        val refreshConfig = ProtonApiFactory.RefreshConfig(
            mutableSession = session,
            getRefreshToken = { refreshToken },
            onTokensRefreshed = { _, _ -> }
        )
        return logoutOrchestrator(
            appContext,
            secretStore,
            refreshConfig,
            deleteAllContactsFor = { 0 },
            removeAndroidAccount = { true },
            logSink = logSink
        )
    }

    /**
     * Whether the store holds a finished sign-in (a session and the key password), as opposed
     * to nothing or to the half session of a sign-in still under way.
     */
    fun holdsSignedInSession(context: Context): Boolean {
        val secretStore = EncryptedSecretStore.create(context.applicationContext)
        val keyPassword = secretStore.keyPassword() ?: return false
        keyPassword.fill(0)
        return secretStore.uid() != null
    }

    private fun logoutOrchestrator(
        appContext: Context,
        secretStore: SecretStore,
        refreshConfig: ProtonApiFactory.RefreshConfig,
        deleteAllContactsFor: suspend (Account) -> Int,
        removeAndroidAccount: suspend (Account) -> Boolean,
        logSink: LogSink
    ): LogoutOrchestrator {
        val apis = ProtonApiFactory(
            config = ProtonApiConfig(),
            session = refreshConfig.mutableSession,
            refreshConfig = refreshConfig,
            humanVerificationTokens = SecretStoreHumanVerificationSource(secretStore)
        )
        val db = DatabaseFactory.create(appContext)
        return LogoutOrchestrator(
            authApi = apis.auth,
            secretStore = secretStore,
            session = refreshConfig.mutableSession,
            contactMapDao = db.contactMapDao(),
            outboxDao = db.outboxDao(),
            syncStateDao = db.syncStateDao(),
            userPreferences = SharedPreferencesUserPreferences(appContext),
            deleteAllContactsFor = deleteAllContactsFor,
            removeAndroidAccount = removeAndroidAccount,
            clearAdjustments = db.protonAdjustmentDao()::deleteAll,
            // What a sign-out did and what failed in it: with the default sink it was written nowhere.
            logger = RedactingLogger(tag = "Logout", sink = logSink)
        )
    }
}
