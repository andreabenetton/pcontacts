// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.app.account

import android.accounts.AbstractAccountAuthenticator
import android.accounts.Account
import android.accounts.AccountAuthenticatorResponse
import android.accounts.AccountManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import io.pcontacts.app.R
import io.pcontacts.app.auth.LoginActivity

/**
 * System integration per ADR-0004. Registers a "Proton Contacts" account
 * type so the user can add it from Settings → Accounts and so our
 * RawContacts can claim `ACCOUNT_TYPE = PROTON_ACCOUNT_TYPE`.
 *
 * `addAccount` returns an Intent that opens LoginActivity for
 * SRP + 2FA authentication.
 *
 * `getAuthToken` intentionally does NOT return the Proton AccessToken.
 * Per ADR-0016, returning it via KEY_AUTHTOKEN would cause Android to
 * cache it plaintext in the system accounts database, contradicting the
 * encrypted-only storage stance of ADR-0009. The SyncAdapter reads
 * tokens from SecretStore directly and never calls getAuthToken.
 */
class ProtonAccountAuthenticator(
    private val context: Context
) : AbstractAccountAuthenticator(context) {

    override fun editProperties(
        response: AccountAuthenticatorResponse?,
        accountType: String?
    ): Bundle {
        // No editable properties.
        return Bundle()
    }

    override fun addAccount(
        response: AccountAuthenticatorResponse,
        accountType: String,
        authTokenType: String?,
        requiredFeatures: Array<out String>?,
        options: Bundle?
    ): Bundle {
        val signedIn = AccountManager.get(context).getAccountsByType(PROTON_ACCOUNT_TYPE).isNotEmpty()
        if (signedIn) return refuseSecondAccount()
        val intent = Intent(context, LoginActivity::class.java).apply {
            putExtra(AccountManager.KEY_ACCOUNT_AUTHENTICATOR_RESPONSE, response)
            putExtra(EXTRA_ACCOUNT_TYPE, accountType)
            putExtra(EXTRA_AUTH_TOKEN_TYPE, authTokenType)
        }
        return Bundle().apply {
            putParcelable(AccountManager.KEY_INTENT, intent)
        }
    }

    /**
     * One account at a time (ADR-0004, 2026-12-24): the secret store and the database hold one
     * session and one account's mappings. "Add account" in Android's settings used to open the
     * sign-in form over a signed-in app; leaving the form wiped the live session, and finishing
     * it put a second account over the first one's data. The system shows nothing for an error
     * answer here, so the reason is said in a toast.
     */
    private fun refuseSecondAccount(): Bundle {
        val message = context.getString(R.string.account_already_signed_in)
        Handler(Looper.getMainLooper()).post { Toast.makeText(context, message, Toast.LENGTH_LONG).show() }
        return Bundle().apply {
            putInt(AccountManager.KEY_ERROR_CODE, AccountManager.ERROR_CODE_UNSUPPORTED_OPERATION)
            putString(AccountManager.KEY_ERROR_MESSAGE, message)
        }
    }

    override fun confirmCredentials(
        response: AccountAuthenticatorResponse?,
        account: Account?,
        options: Bundle?
    ): Bundle? {
        // Credential confirmation handled by the SRP login flow in LoginActivity.
        return null
    }

    override fun getAuthToken(
        response: AccountAuthenticatorResponse?,
        account: Account?,
        authTokenType: String?,
        options: Bundle?
    ): Bundle {
        // ADR-0016: never return the real AccessToken here — Android would
        // cache it plaintext in accounts_ce.db. Return a re-auth intent so
        // callers see "user action required" rather than a leaked token.
        val intent = Intent(context, LoginActivity::class.java).apply {
            putExtra(AccountManager.KEY_ACCOUNT_AUTHENTICATOR_RESPONSE, response)
        }
        return Bundle().apply {
            putParcelable(AccountManager.KEY_INTENT, intent)
        }
    }

    override fun getAuthTokenLabel(authTokenType: String): String =
        "Proton Access Token"

    override fun updateCredentials(
        response: AccountAuthenticatorResponse?,
        account: Account?,
        authTokenType: String?,
        options: Bundle?
    ): Bundle? = null

    override fun hasFeatures(
        response: AccountAuthenticatorResponse?,
        account: Account?,
        features: Array<out String>?
    ): Bundle {
        // No optional features advertised yet.
        return Bundle().apply { putBoolean(AccountManager.KEY_BOOLEAN_RESULT, false) }
    }

    companion object {
        const val EXTRA_ACCOUNT_TYPE: String = "io.pcontacts.account.ACCOUNT_TYPE"
        const val EXTRA_AUTH_TOKEN_TYPE: String = "io.pcontacts.account.AUTH_TOKEN_TYPE"
    }
}
