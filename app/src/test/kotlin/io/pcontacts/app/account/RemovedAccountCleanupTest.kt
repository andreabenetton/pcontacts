// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.app.account

import android.accounts.Account
import android.accounts.AccountManager
import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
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
