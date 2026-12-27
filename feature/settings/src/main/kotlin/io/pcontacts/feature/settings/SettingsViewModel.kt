// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.feature.settings

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Plain ViewModel (not androidx.lifecycle.ViewModel) so the whole
 * class is pure-JVM testable. Mirrors the LoginViewModel pattern:
 * actions are caller-supplied function-type seams, scope is
 * injectable, workDispatcher is injectable.
 *
 * `syncNow` triggers ContentResolver.requestSync; expected to return
 * immediately and let the SyncAdapter run async. Whether that run is
 * actually in progress is fed in by the activity's ContentResolver
 * sync-status observer via [updateSyncRunning]; its persisted outcome
 * is read through `queryLastSync` and exposed as [lastSync].
 *
 * `signOut` runs the full LogoutOrchestrator chain; returns true on
 * success (every step finished without error), false otherwise.
 */
// Many injectable seams and one public method per screen action by design; see class kdoc.
@Suppress("LongParameterList", "TooManyFunctions")
class SettingsViewModel(
    private val syncNow: suspend () -> SettingsActionResult,
    private val signOut: suspend () -> SettingsActionResult,
    private val queryVerificationStats: suspend () -> VerificationStats? = { null },
    private val queryUnverifiedContacts: suspend () -> List<UnverifiedContactSummary> = { emptyList() },
    /** Contacts whose Proton copy carries no signature: not a failure, listed apart (review 2026-11-17, F7). */
    private val queryUnsignedContacts: suspend () -> List<UnverifiedContactSummary> = { emptyList() },
    private val queryLastSync: suspend () -> LastSyncSummary? = { null },
    private val openContactInSystem: (Long) -> Unit = {},
    private val queryOutboxStats: suspend () -> OutboxStats = { OutboxStats(0, 0) },
    private val queryPendingDeletes: suspend () -> List<PendingDelete> = { emptyList() },
    private val queryConflicts: suspend () -> List<ConflictInfo> = { emptyList() },
    private val queryQuarantinedChanges: suspend () -> List<QuarantinedChange> = { emptyList() },
    private val retryQuarantinedChange: suspend (Long) -> Unit = {},
    private val discardQuarantinedChange: suspend (Long) -> Unit = {},
    private val queryAdjustedContacts: suspend () -> List<AdjustedContact> = { emptyList() },
    private val dismissAdjustment: suspend (AdjustedContact) -> Unit = {},
    private val cancelDelete: suspend (String) -> Unit = {},
    /**
     * The user confirmed the held deletions shown, named by outbox row: they go on the next sync.
     * A deletion queued or come due since the list was read is not among them (review 2026-12-27).
     */
    private val confirmHeldDeletes: suspend (outboxIds: List<Long>) -> Unit = {},
    private val resolveConflict: suspend (String, ConflictResolution) -> Unit = { _, _ -> },
    private val queryContactsAccessApps: suspend () -> List<ContactsAccessApp> = { emptyList() },
    private val querySystemContactsAccessApps: suspend () -> List<ContactsAccessApp> = { emptyList() },
    private val onSyncIntervalChanged: (Long) -> Unit = {},
    /** Android's sync switches for the account (ADR-0004): read on refresh, the per-account one set by the slider. */
    private val querySyncSwitch: suspend () -> SyncSwitchState = { SyncSwitchState.ON },
    private val setSyncEnabled: (Boolean) -> Unit = {},
    /** Where the in-flight "N of total" comes from; null (the default) means there is nothing to poll. */
    private val querySyncProgress: (suspend () -> SyncProgress?)? = null,
    private val querySystemNoticeDismissed: suspend () -> Boolean = { false },
    private val dismissSystemNotice: suspend () -> Unit = {},
    /** ADR-0025: the opt-in runtime advisory check — its state, the switch, and a check on demand. */
    private val queryAdvisoryState: suspend () -> AdvisoryCheckState = { AdvisoryCheckState.OFF },
    private val setAdvisoryCheckEnabled: suspend (Boolean) -> Unit = {},
    private val runAdvisoryCheck: suspend () -> AdvisoryCheckState = { AdvisoryCheckState.OFF },
    initialSyncIntervalHours: Long = SyncInterval.TWELVE_HOURS.hours,
    private val scope: CoroutineScope = MainScope(),
    private val workDispatcher: CoroutineDispatcher = Dispatchers.Default
) {
    private val _uiState = MutableStateFlow<SettingsUiState>(SettingsUiState.Idle)
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    private val _lastSync = MutableStateFlow<LastSyncSummary?>(null)
    val lastSync: StateFlow<LastSyncSummary?> = _lastSync.asStateFlow()

    private val _syncRunning = MutableStateFlow(false)
    val syncRunning: StateFlow<Boolean> = _syncRunning.asStateFlow()

    private val _waitingForNetwork = MutableStateFlow(false)

    /** The requested sync has not started because there is no connection; the card says so. */
    val waitingForNetwork: StateFlow<Boolean> = _waitingForNetwork.asStateFlow()

    private val _verificationStats = MutableStateFlow<VerificationStats?>(null)
    val verificationStats: StateFlow<VerificationStats?> = _verificationStats.asStateFlow()

    private val _unverifiedContacts = MutableStateFlow<List<UnverifiedContactSummary>>(emptyList())
    val unverifiedContacts: StateFlow<List<UnverifiedContactSummary>> = _unverifiedContacts.asStateFlow()

    private val _unverifiedDialogOpen = MutableStateFlow(false)
    val unverifiedDialogOpen: StateFlow<Boolean> = _unverifiedDialogOpen.asStateFlow()

    private val _unsignedContacts = MutableStateFlow<List<UnverifiedContactSummary>>(emptyList())
    val unsignedContacts: StateFlow<List<UnverifiedContactSummary>> = _unsignedContacts.asStateFlow()

    private val _unsignedDialogOpen = MutableStateFlow(false)
    val unsignedDialogOpen: StateFlow<Boolean> = _unsignedDialogOpen.asStateFlow()

    private val _outboxStats = MutableStateFlow(OutboxStats(0, 0))
    val outboxStats: StateFlow<OutboxStats> = _outboxStats.asStateFlow()

    private val _pendingDeletes = MutableStateFlow<List<PendingDelete>>(emptyList())
    val pendingDeletes: StateFlow<List<PendingDelete>> = _pendingDeletes.asStateFlow()

    private val _conflicts = MutableStateFlow<List<ConflictInfo>>(emptyList())
    val conflicts: StateFlow<List<ConflictInfo>> = _conflicts.asStateFlow()

    private val _quarantinedChanges = MutableStateFlow<List<QuarantinedChange>>(emptyList())
    val quarantinedChanges: StateFlow<List<QuarantinedChange>> = _quarantinedChanges.asStateFlow()

    private val _pendingDeletesDialogOpen = MutableStateFlow(false)
    val pendingDeletesDialogOpen: StateFlow<Boolean> = _pendingDeletesDialogOpen.asStateFlow()

    private val _quarantinedDialogOpen = MutableStateFlow(false)
    val quarantinedDialogOpen: StateFlow<Boolean> = _quarantinedDialogOpen.asStateFlow()

    private val _adjustedContacts = MutableStateFlow<List<AdjustedContact>>(emptyList())
    val adjustedContacts: StateFlow<List<AdjustedContact>> = _adjustedContacts.asStateFlow()

    private val _adjustedDialogOpen = MutableStateFlow(false)
    val adjustedDialogOpen: StateFlow<Boolean> = _adjustedDialogOpen.asStateFlow()

    private val _contactsAccessApps = MutableStateFlow<List<ContactsAccessApp>>(emptyList())
    val contactsAccessApps: StateFlow<List<ContactsAccessApp>> = _contactsAccessApps.asStateFlow()

    private val _systemContactsAccessApps = MutableStateFlow<List<ContactsAccessApp>>(emptyList())
    val systemContactsAccessApps: StateFlow<List<ContactsAccessApp>> = _systemContactsAccessApps.asStateFlow()

    private val _syncInterval = MutableStateFlow(SyncInterval.fromHours(initialSyncIntervalHours))
    val syncInterval: StateFlow<SyncInterval> = _syncInterval.asStateFlow()

    private val _syncSwitch = MutableStateFlow(SyncSwitchState.ON)
    val syncSwitch: StateFlow<SyncSwitchState> = _syncSwitch.asStateFlow()

    /** Polled every [PROGRESS_POLL_MILLIS] while a sync runs; null when idle or unknown. */
    private val _syncProgress = MutableStateFlow<SyncProgress?>(null)
    val syncProgress: StateFlow<SyncProgress?> = _syncProgress.asStateFlow()

    private val _systemNoticeDismissed = MutableStateFlow(false)
    val systemNoticeDismissed: StateFlow<Boolean> = _systemNoticeDismissed.asStateFlow()

    private val _advisoryState = MutableStateFlow(AdvisoryCheckState.OFF)
    val advisoryState: StateFlow<AdvisoryCheckState> = _advisoryState.asStateFlow()

    private val _advisoryChecking = MutableStateFlow(false)
    val advisoryChecking: StateFlow<Boolean> = _advisoryChecking.asStateFlow()

    private var pendingJob: Job? = null
    private var progressJob: Job? = null

    init {
        scope.launch { refreshSyncStatus() }
    }

    /**
     * The slider: Off switches the account's Android sync off and keeps the stored cadence for
     * later; any cadence switches it back on and becomes the stored one.
     */
    fun setSyncInterval(interval: SyncInterval) {
        if (interval == SyncInterval.OFF) {
            _syncSwitch.value = _syncSwitch.value.copy(accountOn = false)
            setSyncEnabled(false)
            return
        }
        _syncInterval.value = interval
        _syncSwitch.value = _syncSwitch.value.copy(accountOn = true)
        setSyncEnabled(true)
        onSyncIntervalChanged(interval.hours)
    }

    /** The switches can be flipped in Android Settings; re-read them whenever the screen comes back. */
    fun refreshSyncSwitch() {
        scope.launch {
            _syncSwitch.value = withContext(workDispatcher) { orDefault(_syncSwitch.value) { querySyncSwitch() } }
        }
    }

    private suspend fun refreshSyncStatus() {
        withContext(workDispatcher) {
            _lastSync.value = orDefault(null) { queryLastSync() }
            _verificationStats.value = orDefault(null) { queryVerificationStats() }
            _unverifiedContacts.value = orDefault(emptyList()) { queryUnverifiedContacts() }
            _unsignedContacts.value = orDefault(emptyList()) { queryUnsignedContacts() }
            _outboxStats.value = orDefault(OutboxStats(0, 0)) { queryOutboxStats() }
            _pendingDeletes.value = orDefault(emptyList()) { queryPendingDeletes() }
            _conflicts.value = orDefault(emptyList()) { queryConflicts() }
            _quarantinedChanges.value = orDefault(emptyList()) { queryQuarantinedChanges() }
            _adjustedContacts.value = orDefault(emptyList()) { queryAdjustedContacts() }
            _contactsAccessApps.value = orDefault(emptyList()) { queryContactsAccessApps() }
            _systemContactsAccessApps.value = orDefault(emptyList()) { querySystemContactsAccessApps() }
            _systemNoticeDismissed.value = orDefault(false) { querySystemNoticeDismissed() }
            _advisoryState.value = orDefault(AdvisoryCheckState.OFF) { queryAdvisoryState() }
            _syncSwitch.value = orDefault(SyncSwitchState.ON) { querySyncSwitch() }
        }
    }

    /** The Privacy switch: turning it on runs a first check at once, turning it off drops the result. */
    fun setAdvisoryCheck(enabled: Boolean) {
        _advisoryState.value = if (enabled) _advisoryState.value.copy(enabled = true) else AdvisoryCheckState.OFF
        scope.launch {
            withContext(workDispatcher) { orDefault(Unit) { setAdvisoryCheckEnabled(enabled) } }
            if (enabled) checkAdvisoriesNow()
        }
    }

    /** Mutes and checks happen on the Dependencies screen too; the chip re-reads the state on resume. */
    fun refreshAdvisoryState() {
        scope.launch {
            _advisoryState.value = withContext(workDispatcher) { orDefault(_advisoryState.value) { queryAdvisoryState() } }
        }
    }

    fun checkAdvisoriesNow() {
        if (_advisoryChecking.value) return
        _advisoryChecking.value = true
        scope.launch {
            val result = withContext(workDispatcher) { orDefault(null) { runAdvisoryCheck() } }
            if (result != null) _advisoryState.value = result
            _advisoryChecking.value = false
        }
    }

    /** A failing query shows its default; a cancelled one stops the refresh, as it should. */
    private suspend fun <T> orDefault(default: T, query: suspend () -> T): T = try {
        query()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        default
    }

    /** "Got it" on the OS-apps notice: remembered, so the banner shrinks to a link from now on. */
    fun acknowledgeSystemNotice() {
        _systemNoticeDismissed.value = true
        scope.launch { withContext(workDispatcher) { dismissSystemNotice() } }
    }

    private fun setRunning(running: Boolean) {
        _syncRunning.value = running
        val source = querySyncProgress
        if (running && source != null && progressJob == null) {
            progressJob = scope.launch {
                while (isActive) {
                    _syncProgress.value = orDefault(null) { withContext(workDispatcher) { source() } }
                    delay(PROGRESS_POLL_MILLIS)
                }
            }
        } else if (!running) {
            progressJob?.cancel()
            progressJob = null
            _syncProgress.value = null
        }
    }

    fun showUnverifiedContactsDialog() {
        _unverifiedDialogOpen.value = true
    }

    fun dismissUnverifiedContactsDialog() {
        _unverifiedDialogOpen.value = false
    }

    fun showUnsignedContactsDialog() {
        _unsignedDialogOpen.value = true
    }

    fun dismissUnsignedContactsDialog() {
        _unsignedDialogOpen.value = false
    }

    fun openUnverifiedContactInSystem(rawContactId: Long) {
        openContactInSystem(rawContactId)
    }

    fun openQuarantinedContactInSystem(rawContactId: Long) {
        openContactInSystem(rawContactId)
    }

    fun showPendingDeletesDialog() {
        _pendingDeletesDialogOpen.value = true
    }

    fun dismissPendingDeletesDialog() {
        _pendingDeletesDialogOpen.value = false
    }

    fun showQuarantinedChangesDialog() {
        _quarantinedDialogOpen.value = true
    }

    fun dismissQuarantinedChangesDialog() {
        _quarantinedDialogOpen.value = false
    }

    /**
     * Puts one failed change back in the queue and refreshes the
     * counts. The dialog closes itself once the last row is gone —
     * an empty failure list has nothing left to show.
     */
    fun retryQuarantined(outboxId: Long) {
        scope.launch {
            withContext(workDispatcher) { retryQuarantinedChange(outboxId) }
            refreshSyncStatus()
            closeQuarantinedDialogIfEmpty()
            // The retried change is queued; send it now, not at the next scheduled run.
            triggerSyncNow()
        }
    }

    fun discardQuarantined(outboxId: Long) {
        scope.launch {
            withContext(workDispatcher) { discardQuarantinedChange(outboxId) }
            refreshSyncStatus()
            closeQuarantinedDialogIfEmpty()
        }
    }

    fun showAdjustedContactsDialog() {
        _adjustedDialogOpen.value = true
    }

    fun dismissAdjustedContactsDialog() {
        _adjustedDialogOpen.value = false
    }

    /** The user has read one adjustment; the dialog closes with the last one. */
    fun dismissAdjusted(adjustment: AdjustedContact) {
        scope.launch {
            withContext(workDispatcher) { dismissAdjustment(adjustment) }
            refreshSyncStatus()
            if (_adjustedContacts.value.isEmpty()) _adjustedDialogOpen.value = false
        }
    }

    private fun closeQuarantinedDialogIfEmpty() {
        if (_quarantinedChanges.value.isEmpty()) {
            _quarantinedDialogOpen.value = false
        }
    }

    /**
     * Fed by the activity's ContentResolver sync-status observer. On
     * the running→idle transition the just-finished run's persisted
     * result replaces the previous one; until then [lastSync] keeps
     * showing the previous run's outcome.
     */
    fun updateSyncRunning(running: Boolean, waitingForNetwork: Boolean = false) {
        val wasRunning = _syncRunning.value
        _waitingForNetwork.value = running && waitingForNetwork
        setRunning(running)
        if (wasRunning && !running) {
            scope.launch { refreshSyncStatus() }
        }
    }

    fun triggerSyncNow() {
        if (_uiState.value is SettingsUiState.Syncing || _syncRunning.value) return
        _uiState.value = SettingsUiState.Syncing
        pendingJob = scope.launch {
            val result = withContext(workDispatcher) { syncNow() }
            _uiState.value = when (result) {
                is SettingsActionResult.Success -> {
                    // Optimistic: bridges the gap until the framework
                    // reports the sync pending/active; the observer
                    // confirms and later clears it.
                    setRunning(true)
                    SettingsUiState.Idle
                }
                is SettingsActionResult.Failure ->
                    SettingsUiState.SyncFailed(result.reason)
            }
            refreshSyncStatus()
        }
    }

    fun triggerSignOut() {
        if (_uiState.value is SettingsUiState.SigningOut) return
        _uiState.value = SettingsUiState.SigningOut
        pendingJob = scope.launch {
            val result = withContext(workDispatcher) { signOut() }
            _uiState.value = when (result) {
                is SettingsActionResult.Success -> SettingsUiState.SignedOut
                is SettingsActionResult.Failure -> SettingsUiState.SignOutFailed(result.reason)
            }
        }
    }

    /** "Delete on Proton" for a held batch of deletions (ADR-0017, 2026-12-24). */
    fun confirmHeldDeletes() {
        val shown = _pendingDeletes.value.filter { it.held }.map { it.outboxId }
        scope.launch {
            withContext(workDispatcher) { confirmHeldDeletes.invoke(shown) }
            refreshSyncStatus()
            triggerSyncNow()
        }
    }

    /** "Keep all": every held deletion is cancelled, and the next sync brings the contacts back. */
    fun keepHeldDeletes() {
        val held = _pendingDeletes.value.filter { it.held }
        scope.launch {
            withContext(workDispatcher) { held.forEach { cancelDelete(it.protonContactId) } }
            refreshSyncStatus()
            triggerSyncNow()
        }
    }

    fun cancelPendingDelete(protonContactId: String) {
        scope.launch {
            withContext(workDispatcher) { cancelDelete(protonContactId) }
            refreshSyncStatus()
        }
    }

    fun resolveContactConflict(protonContactId: String, resolution: ConflictResolution) {
        scope.launch {
            withContext(workDispatcher) { resolveConflict(protonContactId, resolution) }
            refreshSyncStatus()
            // The choice is queued (a push, a delete or a refetch); carry it out now.
            triggerSyncNow()
        }
    }

    fun reset() {
        pendingJob?.cancel()
        pendingJob = null
        _uiState.value = SettingsUiState.Idle
    }

    fun dispose() {
        pendingJob?.cancel()
        progressJob?.cancel()
        scope.cancel()
    }

    private companion object {
        const val PROGRESS_POLL_MILLIS = 2_000L
    }
}

sealed interface SettingsActionResult {
    data class Success(val message: String? = null) : SettingsActionResult
    data class Failure(val reason: String) : SettingsActionResult
}

data class VerificationStats(
    val totalContacts: Int,
    val unverifiedContacts: Int
)

/**
 * One row for the unverified-contacts dialog. `displayName` is
 * resolved upstream (in `:app`) via ContentResolver against
 * ContactsContract; null means the contact has no name in the
 * system DB (either the Proton contact had no FN/N and lost the
 * Issue 1 aggregation race, or the row was deleted under us).
 *
 * `lastError` is the persisted reason stored on
 * `ContactMapEntity.lastError` — typically the exception's class
 * name plus a short hint, never sensitive content (per
 * `:core:logging` redactor).
 */
data class UnverifiedContactSummary(
    val rawContactId: Long,
    val protonContactId: String,
    val displayName: String?,
    val lastError: String?
)
