// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.app.verification

import android.webkit.CookieManager
import io.pcontacts.app.logging.AndroidLogcatSink
import io.pcontacts.core.logging.Logger
import io.pcontacts.core.logging.RedactingLogger

/**
 * What the captcha page leaves in the app's WebView profile: cookies of Proton's hosts. They
 * are of no use once the token is delivered, and they outlived a sign-out (review 2026-12-24).
 * Cleared when the captcha screen closes and when the account goes. DOM storage is off for
 * that WebView, so cookies are all there is.
 */
internal object CaptchaWebData {

    fun clear(logger: Logger = RedactingLogger(tag = "HumanVerify", sink = AndroidLogcatSink())) {
        try {
            CookieManager.getInstance().run {
                removeAllCookies(null)
                flush()
            }
        } catch (e: RuntimeException) {
            // No WebView provider (some de-Googled ROMs): no captcha ever ran, nothing is stored.
            logger.warn(e) { "WebView cookies not cleared" }
        }
    }
}
