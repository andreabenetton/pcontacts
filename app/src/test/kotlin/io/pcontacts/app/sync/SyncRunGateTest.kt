// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.app.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class SyncRunGateTest {

    @Test fun no_run_in_progress_is_idle_at_once() = runBlocking {
        assertTrue(SyncRunGate.awaitIdle(timeoutMillis = 0))
    }

    /**
     * What the framework does to a run it stops: it interrupts the adapter's thread. The work
     * the run had handed to another thread goes on, and the run is over only when that has ended.
     */
    @Test fun an_interrupted_run_is_in_progress_until_its_work_on_other_threads_has_ended() {
        val workStarted = CountDownLatch(1)
        val workMayEnd = CountDownLatch(1)
        val adapterThread = thread {
            try {
                runBlocking {
                    SyncRunGate.track {
                        withContext(Dispatchers.IO) {
                            workStarted.countDown()
                            workMayEnd.await()
                        }
                    }
                }
            } catch (_: InterruptedException) {
                // The stop, as onPerformSync sees it.
            }
        }
        assertTrue(workStarted.await(WAIT_SECONDS, TimeUnit.SECONDS))

        adapterThread.interrupt()

        assertFalse(runBlocking { SyncRunGate.awaitIdle(timeoutMillis = 200) })
        workMayEnd.countDown()
        assertTrue(runBlocking { SyncRunGate.awaitIdle(timeoutMillis = WAIT_SECONDS * 1000) })
        adapterThread.join()
    }

    private companion object {
        const val WAIT_SECONDS = 10L
    }
}
