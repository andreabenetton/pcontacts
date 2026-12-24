// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.sync.contacts

import android.os.RemoteException
import io.pcontacts.core.proton.api.http.AppVersionRejectedException
import io.pcontacts.core.proton.api.http.HumanVerificationRequiredException
import io.pcontacts.core.proton.api.http.SessionRevokedException
import kotlinx.coroutines.CancellationException

/**
 * A failure of the whole run, not of the contact in hand (ADR-0029, rule 5): the session was
 * revoked, Proton refuses this client version, a verification is asked for, the Contacts
 * provider gave no answer ([RemoteException]: it died, or returned no cursor), or the run was
 * cancelled. Every later request would end the same way, so an engine passes it up to the sync
 * adapter, which asks for the sign-in, the update or the verification once, or lets Android
 * retry. Counted as one contact's failure, a revoked session used to cost a backoff per queued
 * change and a skipped fetch per contact, and the run ended as if it had completed; a provider
 * that gave no answer put the change among the failed ones (review 2026-12-24).
 */
internal fun Throwable.endsTheRun(): Boolean = when (this) {
    is SessionRevokedException,
    is AppVersionRejectedException,
    is HumanVerificationRequiredException,
    is RemoteException,
    is CancellationException -> true
    else -> false
}
