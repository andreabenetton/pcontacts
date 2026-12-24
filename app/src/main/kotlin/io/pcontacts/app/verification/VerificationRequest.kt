// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.app.verification

import android.content.Intent
import io.pcontacts.app.notifications.SyncNotifier
import io.pcontacts.core.storage.UserPreferences
import java.util.UUID

/**
 * The verification a launch intent asks for: the captcha at [url], or the fallback dialog when
 * there is no url. The main screen is exported, so any app can start it with these extras
 * (review 2026-12-24); only the notification this app posted carries the nonce the sync stored
 * with it, and a request is honoured once.
 */
internal class VerificationRequest(val url: String?) {

    companion object {
        /** Mints the nonce for a notification about to be posted, and remembers it. */
        fun newNonce(prefs: UserPreferences): String =
            UUID.randomUUID().toString().also { prefs.verificationNonce = it }

        /** The request [intent] carries, if this app made it. The extras are consumed either way. */
        fun take(intent: Intent?, prefs: UserPreferences): VerificationRequest? {
            if (intent?.getBooleanExtra(SyncNotifier.EXTRA_VERIFICATION_NEEDED, false) != true) return null
            val url = intent.getStringExtra(SyncNotifier.EXTRA_VERIFICATION_URL)
            val nonce = intent.getStringExtra(SyncNotifier.EXTRA_VERIFICATION_NONCE)
            intent.removeExtra(SyncNotifier.EXTRA_VERIFICATION_NEEDED)
            intent.removeExtra(SyncNotifier.EXTRA_VERIFICATION_URL)
            intent.removeExtra(SyncNotifier.EXTRA_VERIFICATION_NONCE)
            val expected = prefs.verificationNonce
            if (expected == null || nonce != expected) return null
            prefs.verificationNonce = null
            return VerificationRequest(url)
        }
    }
}
