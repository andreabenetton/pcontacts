// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.app.sync

import android.Manifest
import android.accounts.Account
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.ContentProviderClient
import android.content.ContentResolver
import android.content.SyncResult
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import io.pcontacts.app.R
import io.pcontacts.app.account.PROTON_ACCOUNT_TYPE
import io.pcontacts.app.notifications.NotificationChannels
import io.pcontacts.app.notifications.SyncNotifier
import io.pcontacts.core.proton.api.http.AppVersionRejectedException
import io.pcontacts.core.proton.api.http.HumanVerificationRequiredException
import io.pcontacts.core.storage.InMemoryUserPreferences
import io.pcontacts.core.sync.contacts.SyncReport
import io.pcontacts.core.sync.contacts.WriteReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class ProtonSyncAdapterProblemNoticeTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val prefs = InMemoryUserPreferences()
    private val account = Account("user@proton.me", PROTON_ACCOUNT_TYPE)

    private lateinit var provider: ContentProviderClient

    @Before fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        NotificationChannels.createAll(app)
        Robolectric.buildContentProvider(StubProvider::class.java).create("com.android.contacts")
        provider = app.contentResolver.acquireContentProviderClient("com.android.contacts")!!
    }

    private fun adapter(readFailed: Int, writeFailed: Int = 0, quarantined: Int = 0) = ProtonSyncAdapter(
        app,
        syncRunner = { _, _, _ ->
            WriteReport(failed = writeFailed, quarantined = quarantined) to
                SyncReport(totalServer = 4, inserted = 0, updated = 0, deleted = 0, unchanged = 4, failed = readFailed)
        },
        userPreferences = prefs,
        settingsInitializer = { _, _, _ -> true }
    )

    private fun run(adapter: ProtonSyncAdapter, manual: Boolean = false) {
        val extras = Bundle().apply { if (manual) putBoolean(ContentResolver.SYNC_EXTRAS_MANUAL, true) }
        adapter.onPerformSync(account, extras, "com.android.contacts", provider, SyncResult())
    }

    private fun notifications() = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications

    @Test fun a_background_run_with_problems_notifies_once_per_count_and_a_clean_run_clears_it() {
        run(adapter(readFailed = 2, quarantined = 1))
        val posted = notifications().single()
        assertEquals(NotificationChannels.ACTION_REQUIRED, posted.channelId)
        assertTrue(posted.extras.getCharSequence(Notification.EXTRA_TEXT).toString().startsWith("3 "))
        assertEquals(3, prefs.syncProblemsNotified)

        run(adapter(readFailed = 2, quarantined = 1))
        assertEquals(1, notifications().size)

        run(adapter(readFailed = 0))
        assertTrue(notifications().isEmpty())
        assertEquals(0, prefs.syncProblemsNotified)
    }

    private fun holding(deletes: Int) = ProtonSyncAdapter(
        app,
        syncRunner = { _, _, _ ->
            WriteReport(heldDeletes = deletes) to
                SyncReport(totalServer = 4, inserted = 0, updated = 0, deleted = 0, unchanged = 4, failed = 0)
        },
        userPreferences = prefs,
        settingsInitializer = { _, _, _ -> true }
    )

    @Test fun a_held_batch_of_deletions_is_said_once_and_cleared_when_nothing_is_held() {
        // Review 2026-12-24: queued deletions went to Proton after an hour with nobody told.
        run(holding(deletes = 40))
        val posted = notifications().single()
        assertEquals(
            app.getString(R.string.notification_deletes_held_title),
            posted.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
        )

        run(holding(deletes = 41))
        assertEquals("not posted again while it shows", 1, notifications().size)

        run(holding(deletes = 0))
        assertTrue(notifications().isEmpty())
    }

    @Test fun a_manual_run_does_not_announce_held_deletions() {
        run(holding(deletes = 40), manual = true)
        assertTrue(notifications().isEmpty())
    }

    @Test fun a_manual_run_stays_quiet_because_the_card_is_on_screen() {
        run(adapter(readFailed = 2), manual = true)
        assertTrue(notifications().isEmpty())
        assertEquals(0, prefs.syncProblemsNotified)
    }

    private fun failing() = ProtonSyncAdapter(
        app,
        syncRunner = { _, _, _ -> throw IOException("no route to host") },
        userPreferences = prefs,
        settingsInitializer = { _, _, _ -> true }
    )

    @Test fun a_day_of_failed_runs_is_said_once_and_cleared_by_the_next_completed_run() {
        // Review 2026-12-24: this notification hung on a flag nothing ever set.
        prefs.syncIntervalHours = 6
        prefs.lastSyncRunAtMillis = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(25)

        run(failing())
        val posted = notifications().single()
        assertEquals(
            app.getString(R.string.notification_sync_failure_title),
            posted.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
        )

        run(failing())
        assertEquals("not posted again while it shows", 1, notifications().size)

        run(adapter(readFailed = 0))
        assertTrue(notifications().isEmpty())
    }

    @Test fun failed_runs_within_a_day_or_two_intervals_of_a_completed_run_stay_quiet() {
        prefs.lastSyncRunAtMillis = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(23)
        run(failing())
        assertTrue(notifications().isEmpty())

        // A 24-hour interval: one missed run is not yet "repeatedly".
        prefs.syncIntervalHours = 24
        prefs.lastSyncRunAtMillis = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(47)
        run(failing())
        assertTrue(notifications().isEmpty())
    }

    @Test fun a_first_sync_that_fails_posts_no_failure_notification() {
        prefs.lastSyncRunAtMillis = 0
        run(failing())
        assertTrue(notifications().isEmpty())
    }

    @Test fun a_verification_notification_carries_the_nonce_the_run_stored() {
        val challenged = ProtonSyncAdapter(
            app,
            syncRunner = { _, _, _ -> throw HumanVerificationRequiredException("https://verify.proton.me/?token=abc") },
            userPreferences = prefs,
            settingsInitializer = { _, _, _ -> true }
        )

        run(challenged)

        val sent = shadowOf(notifications().single().contentIntent).savedIntent
        assertEquals(prefs.verificationNonce, sent.getStringExtra(SyncNotifier.EXTRA_VERIFICATION_NONCE))
        assertTrue(prefs.verificationNonce!!.isNotEmpty())
    }

    @Test fun a_rejected_app_version_asks_for_an_update_not_a_verification() {
        val rejected = ProtonSyncAdapter(
            app,
            syncRunner = { _, _, _ -> throw AppVersionRejectedException(5003) },
            userPreferences = prefs,
            settingsInitializer = { _, _, _ -> true }
        )

        run(rejected)

        val posted = notifications().single()
        assertEquals(
            app.getString(R.string.notification_update_required_title),
            posted.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
        )
        assertFalse(
            "no captcha fallback behind it",
            shadowOf(posted.contentIntent).savedIntent.hasExtra(SyncNotifier.EXTRA_VERIFICATION_NEEDED)
        )
    }
}
