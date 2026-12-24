// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.app.sync

import android.accounts.Account
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.ContentProvider
import android.content.ContentProviderClient
import android.content.ContentValues
import android.content.SyncResult
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import io.pcontacts.app.R
import io.pcontacts.core.proton.api.http.AppVersionRejectedException
import io.pcontacts.core.proton.api.http.HumanVerificationRequiredException
import io.pcontacts.core.proton.api.http.ProtonApiException
import io.pcontacts.core.proton.api.http.SessionRevokedException
import io.pcontacts.core.storage.InMemoryUserPreferences
import io.pcontacts.core.storage.UserPreferences
import io.pcontacts.core.sync.contacts.SyncReport
import io.pcontacts.core.sync.contacts.WriteReport
import io.pcontacts.core.sync.contacts.decrypt.DecryptUnavailableException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class ProtonSyncAdapterErrorPropagationTest {

    private val account = Account("test@proton.me", "io.pcontacts")
    private val extras = Bundle.EMPTY
    private val authority = "com.android.contacts"
    private lateinit var provider: ContentProviderClient

    @Before fun setUp() {
        Robolectric.buildContentProvider(StubProvider::class.java)
            .create("com.android.contacts")
        provider = ApplicationProvider.getApplicationContext<Application>()
            .contentResolver.acquireContentProviderClient("com.android.contacts")!!
    }

    private fun adapter(
        prefs: UserPreferences = InMemoryUserPreferences(),
        runner: suspend (android.content.Context, ContentProviderClient, Account) -> Pair<WriteReport, SyncReport>
    ): ProtonSyncAdapter =
        ProtonSyncAdapter(
            ApplicationProvider.getApplicationContext(),
            syncRunner = runner,
            userPreferences = prefs
        )

    @Test
    fun a_run_counts_as_in_progress_for_sign_out_until_it_has_ended() {
        var idleDuringRun = true
        val adapter = adapter { _, _, _ ->
            idleDuringRun = SyncRunGate.awaitIdle(timeoutMillis = 10)
            WriteReport() to SyncReport(totalServer = 0, inserted = 0, updated = 0, deleted = 0, unchanged = 0)
        }

        adapter.onPerformSync(account, extras, authority, provider, SyncResult())

        assertEquals(false, idleDuringRun)
        assertTrue(kotlinx.coroutines.runBlocking { SyncRunGate.awaitIdle(timeoutMillis = 0) })
    }

    @Test
    fun a_run_whose_account_was_removed_records_no_result_and_no_error() {
        // Review 2026-12-24 (H3): the wipe revokes the session under the run, which then ended
        // as "sign in again" for an account that no longer existed.
        val prefs = InMemoryUserPreferences()
        val refused = adapter(prefs) { _, _, _ ->
            SyncRunGate.retire()
            throw SessionRevokedException(httpStatus = 401)
        }
        val completed = adapter(prefs) { _, _, _ ->
            SyncRunGate.retire()
            WriteReport() to SyncReport(totalServer = 0, inserted = 0, updated = 0, deleted = 0, unchanged = 0)
        }
        val syncResult = SyncResult()

        refused.onPerformSync(account, extras, authority, provider, syncResult)
        completed.onPerformSync(account, extras, authority, provider, syncResult)

        assertEquals(0L, syncResult.stats.numAuthExceptions)
        assertNull(prefs.lastSyncErrorCode)
        assertEquals("no run is recorded", 0L, prefs.lastSyncRunAtMillis)
        val notifications = ApplicationProvider.getApplicationContext<Application>()
            .getSystemService(NotificationManager::class.java)
        assertTrue(shadowOf(notifications).allNotifications.isEmpty())
    }

    @Test
    fun the_log_names_the_account_by_a_tag_not_by_its_address() {
        // Review 2026-12-24 (L1): the sync-start line wrote the account's email address.
        ShadowLog.clear()
        val adapter = adapter { _, _, _ ->
            WriteReport() to SyncReport(totalServer = 0, inserted = 0, updated = 0, deleted = 0, unchanged = 0)
        }

        adapter.onPerformSync(account, extras, authority, provider, SyncResult())

        val lines = ShadowLog.getLogs().map { it.msg }
        assertTrue(lines.any { it.contains("sync start accountTag=${account.name.hashCode()}") })
        assertTrue(lines.none { it.contains("test@proton.me") })
    }

    @Test
    fun a_run_the_system_stops_is_neither_a_failure_nor_an_error() {
        val prefs = InMemoryUserPreferences()
        val adapter = adapter(prefs) { _, _, _ -> throw InterruptedException() }
        val syncResult = SyncResult()

        adapter.onPerformSync(account, extras, authority, provider, syncResult)

        assertEquals(0L, syncResult.stats.numIoExceptions)
        assertEquals(null, prefs.lastSyncErrorCode)
    }

    @Test
    fun an_interrupted_network_call_after_the_system_stop_is_not_a_network_error() {
        val prefs = InMemoryUserPreferences()
        lateinit var adapter: ProtonSyncAdapter
        adapter = adapter(prefs) { _, _, _ ->
            adapter.onSyncCanceled()
            throw java.io.InterruptedIOException("interrupted")
        }
        val syncResult = SyncResult()

        adapter.onPerformSync(account, extras, authority, provider, syncResult)

        assertEquals(0L, syncResult.stats.numIoExceptions)
        assertEquals(null, prefs.lastSyncErrorCode)
    }

    @Test
    fun outOfMemoryError_propagates_out_of_onPerformSync() {
        val adapter = adapter { _, _, _ -> throw OutOfMemoryError("test OOM") }
        val syncResult = SyncResult()
        try {
            adapter.onPerformSync(account, extras, authority, provider, syncResult)
            fail("OutOfMemoryError must propagate, not be swallowed")
        } catch (_: OutOfMemoryError) {
            // expected
        }
        assertEquals("OOM must not be recorded as IO failure", 0L, syncResult.stats.numIoExceptions)
    }

    @Test
    fun stackOverflowError_propagates_out_of_onPerformSync() {
        val adapter = adapter { _, _, _ -> throw StackOverflowError("test SOE") }
        val syncResult = SyncResult()
        try {
            adapter.onPerformSync(account, extras, authority, provider, syncResult)
            fail("StackOverflowError must propagate, not be swallowed")
        } catch (_: StackOverflowError) {
            // expected
        }
        assertEquals("SOE must not be recorded as IO failure", 0L, syncResult.stats.numIoExceptions)
    }

    @Test
    fun nonNetworkException_is_recorded_as_generic_not_a_connection_error() {
        val prefs = InMemoryUserPreferences()
        val adapter = adapter(prefs) { _, _, _ -> throw IllegalStateException("boom") }
        val syncResult = SyncResult()
        adapter.onPerformSync(account, extras, authority, provider, syncResult)
        assertEquals(1L, syncResult.stats.numIoExceptions)
        // A bug/bad-data failure must NOT be labelled a connection problem.
        assertEquals("generic", prefs.lastSyncErrorCode)
        assertEquals(0L, prefs.lastSyncSuccessAtMillis)
    }

    @Test
    fun a_proton_refusal_is_recorded_as_generic_not_a_connection_error() {
        val prefs = InMemoryUserPreferences()
        val adapter = adapter(prefs) { _, _, _ -> throw ProtonApiException(2011, null) }
        val syncResult = SyncResult()
        adapter.onPerformSync(account, extras, authority, provider, syncResult)
        assertEquals(1L, syncResult.stats.numIoExceptions)
        // An IOException by type (for OkHttp), but Proton answered: not "network".
        assertEquals("generic", prefs.lastSyncErrorCode)
    }

    @Test
    fun ioException_is_recorded_as_network() {
        val prefs = InMemoryUserPreferences()
        val adapter = adapter(prefs) { _, _, _ -> throw java.io.IOException("offline") }
        val syncResult = SyncResult()
        adapter.onPerformSync(account, extras, authority, provider, syncResult)
        assertEquals(1L, syncResult.stats.numIoExceptions)
        assertEquals("network", prefs.lastSyncErrorCode)
    }

    @Test
    fun decryptUnavailable_is_caught_as_auth_exception() {
        val prefs = InMemoryUserPreferences()
        val adapter = adapter(prefs) { _, _, _ -> throw DecryptUnavailableException("no key") }
        val syncResult = SyncResult()
        adapter.onPerformSync(account, extras, authority, provider, syncResult)
        assertEquals(1L, syncResult.stats.numAuthExceptions)
        assertEquals(0L, syncResult.stats.numIoExceptions)
        assertEquals("reauth", prefs.lastSyncErrorCode)
    }

    @Test
    fun decryptUnavailable_after_the_storage_upgrade_explains_the_upgrade_in_the_notification() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val prefs = InMemoryUserPreferences().apply { secretsStorageUpgraded = true }
        val adapter = adapter(prefs) { _, _, _ -> throw DecryptUnavailableException("no key") }

        adapter.onPerformSync(account, extras, authority, provider, SyncResult())

        val posted = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications.single()
        assertEquals(
            app.getString(R.string.notification_reauth_storage_upgrade_text),
            posted.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        )
        assertEquals("reauth", prefs.lastSyncErrorCode)
        assertTrue("the flag stays until the user has signed in again", prefs.secretsStorageUpgraded)
    }

    @Test
    fun humanVerificationRequired_is_caught_as_auth_exception() {
        val adapter = adapter { _, _, _ -> throw HumanVerificationRequiredException() }
        val syncResult = SyncResult()
        adapter.onPerformSync(account, extras, authority, provider, syncResult)
        assertEquals(1L, syncResult.stats.numAuthExceptions)
        assertEquals(0L, syncResult.stats.numIoExceptions)
    }

    @Test
    fun a_revoked_session_asks_to_sign_in_again_instead_of_retrying() {
        // Seen live 2026-10-06: two-password mode turned on on the web revoked the session; the
        // 401 went to the generic branch, which Android retried every 30 s with the card stuck.
        val prefs = InMemoryUserPreferences()
        val adapter = adapter(prefs) { _, _, _ -> throw SessionRevokedException(httpStatus = 422) }
        val syncResult = SyncResult()
        adapter.onPerformSync(account, extras, authority, provider, syncResult)
        assertEquals(1L, syncResult.stats.numAuthExceptions)
        assertEquals("an auth exception, not an I/O one Android would retry", 0L, syncResult.stats.numIoExceptions)
        assertEquals(SyncErrorCodes.REAUTH, prefs.lastSyncErrorCode)
    }

    @Test
    fun appVersionRejected_is_caught_as_auth_exception() {
        val prefs = InMemoryUserPreferences()
        val adapter = adapter(prefs) { _, _, _ -> throw AppVersionRejectedException(5003) }
        val syncResult = SyncResult()
        adapter.onPerformSync(account, extras, authority, provider, syncResult)
        assertEquals(1L, syncResult.stats.numAuthExceptions)
        assertEquals(0L, syncResult.stats.numIoExceptions)
        assertEquals("app_version", prefs.lastSyncErrorCode)
    }

    @Test
    fun successful_sync_records_stats() {
        val wr = WriteReport(
            pushed = 1,
            created = 0,
            updated = 1,
            deleted = 0,
            failed = 0,
            quarantined = 0,
            skippedGrace = 0,
            conflicted = 0
        )
        val rr = SyncReport(
            totalServer = 5,
            inserted = 2,
            updated = 1,
            deleted = 1,
            unchanged = 1
        )
        val prefs = InMemoryUserPreferences().apply { lastSyncErrorCode = "io" }
        val adapter = adapter(prefs) { _, _, _ -> wr to rr }
        val syncResult = SyncResult()
        adapter.onPerformSync(account, extras, authority, provider, syncResult)
        assertEquals(2L, syncResult.stats.numInserts)
        assertEquals(2L, syncResult.stats.numUpdates)
        assertEquals(1L, syncResult.stats.numDeletes)
        assertEquals(0L, syncResult.stats.numIoExceptions)
        assertEquals(0L, syncResult.stats.numAuthExceptions)
        // A converged sync stamps both the run and the success time and clears any prior error.
        assertTrue(prefs.lastSyncSuccessAtMillis > 0L)
        assertTrue(prefs.lastSyncRunAtMillis > 0L)
        assertNull(prefs.lastSyncErrorCode)
    }

    @Test fun a_run_that_left_contacts_behind_stamps_the_run_but_not_the_success() {
        val wr = WriteReport.EMPTY.copy(failed = 1)
        val rr = SyncReport(totalServer = 5, inserted = 0, updated = 0, deleted = 0, unchanged = 4, failed = 1)
        val prefs = InMemoryUserPreferences()
        val adapter = adapter(prefs) { _, _, _ -> wr to rr }

        adapter.onPerformSync(account, extras, authority, provider, SyncResult())

        assertTrue(prefs.lastSyncRunAtMillis > 0L)
        assertEquals(0L, prefs.lastSyncSuccessAtMillis)
        assertEquals(1, prefs.lastSyncFailedContacts)
        assertNull(prefs.lastSyncErrorCode)
    }
}

class StubProvider : ContentProvider() {
    override fun onCreate() = true
    override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? = null
    override fun getType(u: Uri): String? = null
    override fun insert(u: Uri, v: ContentValues?): Uri? = null
    override fun delete(u: Uri, s: String?, a: Array<String>?) = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
}
