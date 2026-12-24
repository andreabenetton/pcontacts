// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.app.auth

import android.accounts.Account
import android.accounts.AccountManager
import android.content.ContentResolver
import android.content.Context
import android.provider.ContactsContract
import io.pcontacts.app.account.PROTON_ACCOUNT_TYPE
import io.pcontacts.app.contacts.ContactsAccountSettings
import io.pcontacts.app.sync.SyncRequests
import io.pcontacts.core.logging.Logger

/**
 * Finalizes a successful login: registers the Android [Account], marks
 * the contacts authority syncable, ensures the Contacts Provider
 * settings row (ungrouped contacts visible — see
 * [ContactsAccountSettings]), and requests the first sync so a fresh
 * account doesn't sit empty waiting for the scheduler.
 *
 * The ordering is deliberate: the settings row exists before the first
 * contact is written, and the sync request is issued before the caller
 * reports the authenticator result.
 */
internal object ProtonAccountRegistrar {

    fun register(
        context: Context,
        username: String,
        logger: Logger? = null
    ): Account {
        val accountManager = AccountManager.get(context)
        val account = Account(username, PROTON_ACCOUNT_TYPE)
        // No password, no initial userdata — tokens live in SecretStore.
        val added = accountManager.addAccountExplicitly(account, null, null)
        if (!added) {
            // Re-login into an existing account: keep it (and every
            // RawContacts row tied to it) and just refresh its state.
            logger?.info { "account already registered — refreshing state" }
        }
        ContentResolver.setIsSyncable(account, ContactsContract.AUTHORITY, 1)
        ContentResolver.setSyncAutomatically(account, ContactsContract.AUTHORITY, true)

        val settingsReady = ContactsAccountSettings.ensureVisibleAndSyncable(
            context.contentResolver,
            account,
            logger
        )
        if (!settingsReady) {
            logger?.warn { "contacts Settings row not initialized after login; next sync retries" }
        }

        SyncRequests.requestNow(context, account)
        return account
    }

    /**
     * Releases up to 2.7.0 also wrote the session UID into the account's user data, which
     * Android keeps unencrypted in its accounts database and nothing here ever read (review
     * 2026-12-24). The session lives in the SecretStore only; this removes the old copy.
     */
    fun dropLegacyUserData(context: Context) {
        val accountManager = AccountManager.get(context)
        accountManager.getAccountsByType(PROTON_ACCOUNT_TYPE).forEach { account ->
            if (accountManager.getUserData(account, LEGACY_UID_KEY) != null) {
                accountManager.setUserData(account, LEGACY_UID_KEY, null)
            }
        }
    }

    private const val LEGACY_UID_KEY = "proton_uid"
}
