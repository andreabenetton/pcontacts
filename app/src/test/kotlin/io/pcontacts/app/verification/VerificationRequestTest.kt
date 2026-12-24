// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.app.verification

import android.app.Application
import android.content.Intent
import io.pcontacts.app.notifications.SyncNotifier
import io.pcontacts.core.storage.InMemoryUserPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Review 2026-12-24: the exported main screen took verification extras from any app. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class VerificationRequestTest {

    private val prefs = InMemoryUserPreferences()
    private val url = "https://verify.proton.me/?token=abc"

    private fun intent(nonce: String?, url: String? = this.url) = Intent().apply {
        putExtra(SyncNotifier.EXTRA_VERIFICATION_NEEDED, true)
        url?.let { putExtra(SyncNotifier.EXTRA_VERIFICATION_URL, it) }
        nonce?.let { putExtra(SyncNotifier.EXTRA_VERIFICATION_NONCE, it) }
    }

    @Test fun the_apps_own_request_is_honoured_once() {
        val nonce = VerificationRequest.newNonce(prefs)

        assertEquals(url, VerificationRequest.take(intent(nonce), prefs)?.url)
        assertNull("the same notification replayed", VerificationRequest.take(intent(nonce), prefs))
    }

    @Test fun a_request_without_a_url_is_the_fallback_dialog() {
        val nonce = VerificationRequest.newNonce(prefs)

        val request = VerificationRequest.take(intent(nonce, url = null), prefs)

        assertNotNull(request)
        assertNull(request?.url)
    }

    @Test fun extras_from_another_app_are_dropped_and_leave_the_real_request_usable() {
        val nonce = VerificationRequest.newNonce(prefs)
        val foreign = intent(nonce = "guess")

        assertNull(VerificationRequest.take(foreign, prefs))
        assertNull(VerificationRequest.take(intent(nonce = null), prefs))
        assertFalse(foreign.hasExtra(SyncNotifier.EXTRA_VERIFICATION_URL))
        assertEquals(url, VerificationRequest.take(intent(nonce), prefs)?.url)
    }

    @Test fun nothing_is_honoured_when_no_verification_is_outstanding() {
        assertNull(VerificationRequest.take(intent(nonce = null), prefs))
        assertNull(VerificationRequest.take(Intent(), prefs))
        assertNull(VerificationRequest.take(null, prefs))
    }
}
