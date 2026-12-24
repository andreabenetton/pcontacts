// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.app.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Tells sign-out when a sync run's work has really ended (issue #121).
 *
 * Android's "sync active" flag is not that signal. When the framework stops a run it interrupts
 * the adapter's thread and `runBlocking` returns at once, while whatever the run had handed to
 * another thread — a provider batch, the acknowledgement of a create — still finishes. A
 * sign-out that wiped the account in that window could be written to by the run it just stopped.
 */
internal object SyncRunGate {
    private val running = MutableStateFlow(0)
    private val jobs = ConcurrentHashMap.newKeySet<Job>()
    private val generation = AtomicInteger()

    /** Runs [block] as a sync run: in progress until [block] has unwound, stopped or not. */
    suspend fun <T> track(block: suspend () -> T): T {
        val job = currentCoroutineContext()[Job]
        running.update { it + 1 }
        job?.let(jobs::add)
        try {
            return block()
        } finally {
            job?.let(jobs::remove)
            running.update { it - 1 }
        }
    }

    /**
     * A check that holds until the next [retire]. A run takes one when it starts and asks it
     * before it records anything, so a run never writes for an account removed under it
     * (ADR-0029, rule 4). The count lives in memory: the app is one process, and a run does not
     * outlive it.
     */
    fun ticket(): () -> Boolean {
        val mine = generation.get()
        return { generation.get() == mine }
    }

    /**
     * The account was removed: the tickets taken so far no longer hold, and the runs in progress
     * are cancelled. Their work on other threads still ends in its own time; [awaitIdle] tells when.
     */
    fun retire() {
        generation.incrementAndGet()
        jobs.forEach { it.cancel(CancellationException("the account was removed")) }
    }

    /** Waits until no sync run is in progress; false when one still is after [timeoutMillis]. */
    suspend fun awaitIdle(timeoutMillis: Long): Boolean =
        running.value == 0 || withTimeoutOrNull(timeoutMillis) { running.first { it == 0 } } != null
}
