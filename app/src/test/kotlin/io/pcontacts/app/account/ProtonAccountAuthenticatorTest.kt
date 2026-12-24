// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.app.account

import android.accounts.Account
import android.accounts.AccountAuthenticatorResponse
import android.accounts.AccountManager
import android.app.Application
import android.content.Intent
import android.os.Looper
import android.os.Parcel
import androidx.test.core.app.ApplicationProvider
import io.pcontacts.app.R
import io.pcontacts.app.auth.LoginActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/** One account at a time (ADR-0004, 2026-12-24). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class ProtonAccountAuthenticatorTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val response = AccountAuthenticatorResponse(Parcel.obtain())

    private val authenticator = ProtonAccountAuthenticator(app)

    private fun addAccount() = authenticator.addAccount(response, PROTON_ACCOUNT_TYPE, null, null, null)

    private fun signIn() {
        AccountManager.get(app).addAccountExplicitly(Account("user@proton.me", PROTON_ACCOUNT_TYPE), null, null)
    }

    @Suppress("DEPRECATION")
    @Test
    fun add_account_opens_the_sign_in_form_while_nobody_is_signed_in() {
        val intent = addAccount().getParcelable<Intent>(AccountManager.KEY_INTENT)

        assertEquals(LoginActivity::class.java.name, intent?.component?.className)
    }

    @Test fun add_account_is_refused_and_says_why_while_an_account_is_signed_in() {
        // Review 2026-12-24: the form opened over the signed-in app; leaving it wiped the live
        // session, and finishing it as someone else put a second account over the first one's data.
        signIn()

        val answer = addAccount()
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(answer.containsKey(AccountManager.KEY_INTENT))
        assertEquals(AccountManager.ERROR_CODE_UNSUPPORTED_OPERATION, answer.getInt(AccountManager.KEY_ERROR_CODE))
        assertEquals(app.getString(R.string.account_already_signed_in), ShadowToast.getTextOfLatestToast())
    }

    @Test fun the_sign_in_form_closes_at_once_over_a_signed_in_app() {
        signIn()

        val activity = Robolectric.buildActivity(LoginActivity::class.java).create().get()

        assertTrue(activity.isFinishing)
    }
}
