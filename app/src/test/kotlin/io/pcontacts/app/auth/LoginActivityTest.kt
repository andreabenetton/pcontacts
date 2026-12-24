// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.app.auth

import android.app.Application
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import io.pcontacts.core.storage.SharedPreferencesUserPreferences
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class LoginActivityTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    private fun secure(activity: LoginActivity) =
        activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0

    @Test fun the_sign_in_screen_is_kept_out_of_screenshots_and_the_recents_thumbnail() {
        // Review 2026-12-24: the password and 2FA screens could be captured.
        val activity = Robolectric.buildActivity(LoginActivity::class.java).create().get()

        assertTrue(secure(activity))
    }

    @Test fun the_switch_lifts_the_protection_at_once_and_for_the_next_sign_in_too() {
        val activity = Robolectric.buildActivity(LoginActivity::class.java).create().get()

        activity.setScreenshotsAllowed(true)

        assertFalse("no restart needed", secure(activity))
        assertTrue(SharedPreferencesUserPreferences(app).signInScreenshotsAllowed)
        assertFalse(secure(Robolectric.buildActivity(LoginActivity::class.java).create().get()))
    }

    @Test fun switching_it_back_restores_the_protection() {
        SharedPreferencesUserPreferences(app).signInScreenshotsAllowed = true
        val activity = Robolectric.buildActivity(LoginActivity::class.java).create().get()

        activity.setScreenshotsAllowed(false)

        assertTrue(secure(activity))
        assertFalse(SharedPreferencesUserPreferences(app).signInScreenshotsAllowed)
    }
}
