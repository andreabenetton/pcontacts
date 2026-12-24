// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.app.account

import android.Manifest
import android.accounts.Account
import android.accounts.AccountManager
import android.app.Application
import android.content.ContentResolver
import android.provider.ContactsContract
import androidx.test.core.app.ApplicationProvider
import io.pcontacts.app.contacts.RecordingProvider
import io.pcontacts.app.sync.SyncRunGate
import io.pcontacts.core.sync.auth.LogoutOrchestrator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class LogoutHelperTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    /**
     * Review 2026-12-24: without Contacts access the sign-out was refused, so someone who had
     * revoked the permission could not end the session or wipe the secrets. It runs now, and
     * never asks the provider: on a device that acquire throws a SecurityException.
     */
    @Test fun sign_out_without_contacts_access_still_runs_and_leaves_the_contacts_to_android() = runBlocking {
        val provider = Robolectric.buildContentProvider(RecordingProvider::class.java)
            .create(ContactsContract.AUTHORITY)
            .get()
        shadowOf(app).denyPermissions(Manifest.permission.WRITE_CONTACTS)
        val account = Account("user@proton.me", PROTON_ACCOUNT_TYPE)
        AccountManager.get(app).addAccountExplicitly(account, null, null)
        val helper = LogoutHelper(app, ioDispatcher = Dispatchers.Unconfined)

        val result = helper.signOut(account)

        assertEquals(0, result.contactsDeleted)
        assertFalse(LogoutOrchestrator.LOGOUT_ERR_CONTACTS in result.errors)
        assertEquals("the provider is not touched", 0, provider.deletes)
    }

    /** What a sign-out did, and what failed in it, went to a logger that wrote nowhere (documentation check 2026-12-24). */
    @Test fun a_sign_out_is_written_to_the_log() = runBlocking {
        ShadowLog.clear()
        val account = Account("user@proton.me", PROTON_ACCOUNT_TYPE)
        AccountManager.get(app).addAccountExplicitly(account, null, null)

        LogoutHelper(app, ioDispatcher = Dispatchers.Unconfined).signOut(account)

        val lines = ShadowLog.getLogs().filter { it.tag.contains("Logout") }.map { it.msg }
        assertTrue("the sign-out's own lines reach the log", lines.isNotEmpty())
        assertTrue(lines.none { it.contains("user@proton.me") })
    }

    /**
     * "Sign out" is available while a sync runs (issue #121). A run that has not ended must not
     * be wiped under: the sign-out is given up, the account kept and left able to sync.
     */
    @Test fun sign_out_under_a_sync_that_does_not_stop_wipes_nothing_and_can_be_retried() = runBlocking {
        val provider = Robolectric.buildContentProvider(RecordingProvider::class.java)
            .create(ContactsContract.AUTHORITY)
            .get()
        shadowOf(app).grantPermissions(Manifest.permission.WRITE_CONTACTS)
        val helper = LogoutHelper(app, ioDispatcher = Dispatchers.Unconfined, syncStopTimeoutMillis = 50)
        val account = signedInAccount()
        val runEnds = CompletableDeferred<Unit>()
        val run = launch(start = CoroutineStart.UNDISPATCHED) { SyncRunGate.track { runEnds.await() } }

        val result = helper.signOut(account)

        runEnds.complete(Unit)
        run.join()
        assertEquals(listOf(LogoutHelper.LOGOUT_ERR_SYNC_RUNNING), result.errors)
        assertEquals(false, result.androidAccountRemoved)
        assertEquals(0, provider.deletes)
        assertEquals(1, ContentResolver.getIsSyncable(account, ContactsContract.AUTHORITY))
    }

    /**
     * Review 2026-12-24: the Settings screen cancels its work when the activity is recreated. A
     * sign-out cancelled while it waited for a sync to stop left the account switched off for
     * sync for good. A sign-out that has begun now runs to its end; here that end is giving up
     * under a sync that does not stop, with the account able to sync again.
     */
    @Test fun a_sign_out_whose_screen_goes_away_still_ends_and_leaves_the_account_able_to_sync() = runBlocking {
        Robolectric.buildContentProvider(RecordingProvider::class.java).create(ContactsContract.AUTHORITY)
        shadowOf(app).grantPermissions(Manifest.permission.WRITE_CONTACTS)
        val helper = LogoutHelper(app, ioDispatcher = Dispatchers.Unconfined, syncStopTimeoutMillis = 200)
        val account = signedInAccount()
        val runEnds = CompletableDeferred<Unit>()
        val run = launch(start = CoroutineStart.UNDISPATCHED) { SyncRunGate.track { runEnds.await() } }
        val signOut = launch(start = CoroutineStart.UNDISPATCHED) { helper.signOut(account) }
        val whileWaiting = ContentResolver.getIsSyncable(account, ContactsContract.AUTHORITY)

        signOut.cancelAndJoin()

        assertEquals("off while the sign-out waits", 0, whileWaiting)
        runEnds.complete(Unit)
        run.join()
        assertEquals(1, ContentResolver.getIsSyncable(account, ContactsContract.AUTHORITY))
    }

    @Test fun a_second_sign_out_after_the_account_is_gone_reports_success() = runBlocking {
        shadowOf(app).grantPermissions(Manifest.permission.WRITE_CONTACTS)
        val helper = LogoutHelper(app, ioDispatcher = Dispatchers.Unconfined)

        val result = helper.signOut(Account("user@proton.me", PROTON_ACCOUNT_TYPE))

        assertEquals(true, result.successful)
        assertEquals(true, result.androidAccountRemoved)
    }

    private fun signedInAccount() = Account("user@proton.me", PROTON_ACCOUNT_TYPE).also {
        AccountManager.get(app).addAccountExplicitly(it, null, null)
    }
}
