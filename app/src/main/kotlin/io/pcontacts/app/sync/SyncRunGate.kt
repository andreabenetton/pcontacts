// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.app.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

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

    /** Runs [block] as a sync run: in progress until [block] has unwound, stopped or not. */
    suspend fun <T> track(block: suspend () -> T): T {
        running.update { it + 1 }
        try {
            return block()
        } finally {
            running.update { it - 1 }
        }
    }

    /** Waits until no sync run is in progress; false when one still is after [timeoutMillis]. */
    suspend fun awaitIdle(timeoutMillis: Long): Boolean =
        running.value == 0 || withTimeoutOrNull(timeoutMillis) { running.first { it == 0 } } != null
}
