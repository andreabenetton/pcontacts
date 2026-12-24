// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.app.account

import android.accounts.Account
import android.accounts.AccountManager
import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import io.pcontacts.app.sync.SyncRunGate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/** An account removed in Android's account settings leaves nothing behind (ADR-0004, 2026-12-24). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class RemovedAccountCleanupTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val wiped = ArrayList<String?>()
    private val wipe: suspend (android.content.Context, String?) -> List<String> = { _, name ->
        wiped += name
        emptyList()
    }

    private fun removed(type: String = PROTON_ACCOUNT_TYPE) = Intent(AccountManager.ACTION_ACCOUNT_REMOVED)
        .putExtra(AccountManager.KEY_ACCOUNT_NAME, "user@proton.me")
        .putExtra(AccountManager.KEY_ACCOUNT_TYPE, type)

    private fun onBroadcast(intent: Intent, leftBehind: Boolean = true) = runBlocking {
        val job = RemovedAccountCleanup.onBroadcast(app, intent, leftBehind = { leftBehind }, wipe = wipe)
        withTimeout(5_000) { job?.join() }
        job
    }

    @Test fun the_removal_of_our_account_wipes_what_it_left_behind() {
        // Review 2026-12-24: nothing listened, so the session stayed valid and the secrets and
        // mappings stayed on the device, ready for whoever signed in next.
        onBroadcast(removed())

        assertEquals(listOf<String?>("user@proton.me"), wiped)
    }

    @Test fun another_apps_account_and_other_broadcasts_are_not_ours() {
        assertNull(onBroadcast(removed(type = "com.example")))
        assertNull(onBroadcast(Intent(Intent.ACTION_BOOT_COMPLETED)))

        assertTrue(wiped.isEmpty())
    }

    @Test fun nothing_is_wiped_under_an_account_that_is_signed_in() {
        AccountManager.get(app).addAccountExplicitly(Account("other@proton.me", PROTON_ACCOUNT_TYPE), null, null)

        onBroadcast(removed())

        assertTrue(wiped.isEmpty())
    }

    @Test fun the_apps_own_sign_out_and_a_sign_in_under_way_are_left_alone() {
        onBroadcast(removed(), leftBehind = false)

        assertTrue(wiped.isEmpty())
    }

    @Test fun a_sync_that_outlives_the_wait_is_retired_and_the_wipe_runs_again_when_it_ends() = runBlocking {
        // Review 2026-12-24 (H3): the wait's result was dropped, so what the run wrote after
        // the wipe stayed for whoever signed in next.
        val runStarted = CompletableDeferred<Unit>()
        val runMayEnd = CompletableDeferred<Unit>()
        var ticket: () -> Boolean = { true }
        val run = launch(Dispatchers.IO) {
            SyncRunGate.track {
                ticket = SyncRunGate.ticket()
                runStarted.complete(Unit)
                // Work handed to another thread: it ends in its own time, cancelled or not.
                withContext(NonCancellable) { runMayEnd.await() }
            }
        }
        runStarted.await()

        val job = RemovedAccountCleanup.start(app, "user@proton.me", wipe = wipe, syncStopTimeoutMillis = 50)
        withTimeout(5_000) { while (wiped.isEmpty()) delay(10) }

        assertFalse("the run's records are refused from the removal on", ticket())
        assertEquals("the secrets go at once, under the run", 1, wiped.size)
        assertFalse("and a sign-in still waits", job.isCompleted)

        runMayEnd.complete(Unit)
        withTimeout(5_000) { RemovedAccountCleanup.await() }
        run.join()

        assertEquals("what the run wrote meanwhile goes too", 2, wiped.size)
    }

    @Test fun a_sign_in_waits_for_the_wipe_and_a_failed_wipe_does_not_stop_it() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val job = RemovedAccountCleanup.start(app, accountName = null, wipe = { _, _ ->
            release.await()
            throw IOException("database gone")
        })

        assertFalse("still wiping", job.isCompleted)
        release.complete(Unit)
        withTimeout(5_000) { RemovedAccountCleanup.await() }

        assertTrue(job.isCompleted)
        assertFalse("logged, not thrown", job.isCancelled)
    }
}
