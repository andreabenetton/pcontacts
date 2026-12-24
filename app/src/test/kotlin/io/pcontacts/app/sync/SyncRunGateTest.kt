// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.app.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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

    @Test fun retiring_stops_a_run_in_progress_and_its_ticket_no_longer_holds() {
        // Review 2026-12-24 (H3): the account can be removed under a run.
        val started = CountDownLatch(1)
        var ticket: () -> Boolean = { true }
        var cancelled = false
        val adapterThread = thread {
            try {
                runBlocking {
                    SyncRunGate.track {
                        ticket = SyncRunGate.ticket()
                        started.countDown()
                        delay(WAIT_SECONDS * 1000)
                    }
                }
            } catch (_: CancellationException) {
                cancelled = true
            }
        }
        assertTrue(started.await(WAIT_SECONDS, TimeUnit.SECONDS))
        assertTrue(ticket())

        SyncRunGate.retire()

        adapterThread.join(WAIT_SECONDS * 1000)
        assertTrue("the run is cancelled", cancelled)
        assertFalse("what it would still record is refused", ticket())
        assertTrue("a run that starts afterwards is current", SyncRunGate.ticket()())
        assertTrue(runBlocking { SyncRunGate.awaitIdle(timeoutMillis = 0) })
    }

    private companion object {
        const val WAIT_SECONDS = 10L
    }
}
