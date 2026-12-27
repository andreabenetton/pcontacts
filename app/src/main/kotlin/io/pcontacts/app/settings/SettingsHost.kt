// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

// detekt RedundantSuspendModifier requires type resolution to be accurate. We
// don't run detekt with TR, so the rule misfires on every private suspend fun
// in this file — they all either call suspend Room DAO methods or are bound as
// `suspend () -> T` seams to SettingsViewModel and so cannot drop `suspend`.
@file:Suppress("RedundantSuspendModifier")

package io.pcontacts.app.settings

import android.accounts.Account
import android.accounts.AccountManager
import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.RemoteException
import android.provider.ContactsContract
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.core.net.toUri
import io.pcontacts.app.account.LogoutHelper
import io.pcontacts.app.account.PROTON_ACCOUNT_TYPE
import io.pcontacts.app.advisories.AdvisoryBootstrap
import io.pcontacts.app.logging.AndroidLogcatSink
import io.pcontacts.app.sync.SyncErrorCodes
import io.pcontacts.app.sync.SyncRequests
import io.pcontacts.app.sync.SyncRunningMonitor
import io.pcontacts.app.sync.SyncScheduler
import io.pcontacts.app.sync.hasNetwork
import io.pcontacts.core.logging.Logger
import io.pcontacts.core.logging.RedactingLogger
import io.pcontacts.core.protoncontacts.ProtonAdjustment
import io.pcontacts.core.storage.SharedPreferencesUserPreferences
import io.pcontacts.core.storage.db.DatabaseFactory
import io.pcontacts.core.sync.auth.LogoutOrchestrator
import io.pcontacts.core.sync.contacts.BulkDeleteGuard
import io.pcontacts.core.sync.contacts.ChangeOp
import io.pcontacts.core.sync.contacts.LOCAL_REMOVED_CONFLICT
import io.pcontacts.core.sync.contacts.SERVER_DELETED_CONFLICT
import io.pcontacts.core.sync.contacts.SERVER_EDITED_CONFLICT
import io.pcontacts.core.sync.contacts.SyncBootstrap
import io.pcontacts.core.sync.contacts.UNCHECKED_DELETE_CONFLICT
import io.pcontacts.core.sync.contacts.UNVERIFIED_CONFLICT
import io.pcontacts.core.sync.contacts.UnverifiedContactRef
import io.pcontacts.feature.settings.AdjustedContact
import io.pcontacts.feature.settings.ConflictInfo
import io.pcontacts.feature.settings.ConflictResolution
import io.pcontacts.feature.settings.ContactsAccessKind
import io.pcontacts.feature.settings.LastSyncSummary
import io.pcontacts.feature.settings.OutboxStats
import io.pcontacts.feature.settings.PendingDelete
import io.pcontacts.feature.settings.ProtonAdjustmentKind
import io.pcontacts.feature.settings.QuarantinedChange
import io.pcontacts.feature.settings.QuarantinedOperation
import io.pcontacts.feature.settings.SettingsActionResult
import io.pcontacts.feature.settings.SettingsActions
import io.pcontacts.feature.settings.SettingsViewModel
import io.pcontacts.feature.settings.SyncProgress
import io.pcontacts.feature.settings.SyncSwitchState
import io.pcontacts.feature.settings.UnverifiedContactSummary
import io.pcontacts.feature.settings.VerificationStats

/**
 * Wires the Settings screen to the Android side (AccountManager,
 * ContentResolver, Room, LogoutHelper) for whichever activity hosts
 * it. Every function here is a tiny seam bound to [SettingsViewModel];
 * the host calls [onResume] / [onPause] / [dispose] with its lifecycle.
 */
// Manual-DI wiring hub: the function count is the seam surface.
@Suppress("TooManyFunctions")
/** The source repository; opened through the platform, never an embedded WebView. */
const val REPOSITORY_URL = "https://github.com/andreabenetton/pcontacts"

class SettingsHost(
    private val activity: ComponentActivity,
    private val onSignedOut: () -> Unit
) {
    private val context get() = activity.applicationContext
    private val logoutHelper by lazy { LogoutHelper(context) }
    private val userPrefs by lazy { SharedPreferencesUserPreferences(context) }
    private val db by lazy { DatabaseFactory.create(context) }
    private val logger by lazy { RedactingLogger(tag = "Settings", sink = AndroidLogcatSink()) }

    val viewModel: SettingsViewModel by lazy {
        SettingsViewModel(
            syncNow = ::performSyncNow,
            signOut = ::performSignOut,
            queryVerificationStats = ::queryVerificationStats,
            queryUnverifiedContacts = { summaries(SyncBootstrap.listUnverifiedContacts(context)) },
            // Contacts Proton holds without a signature: listed apart, not as a failure (review 2026-11-17, F7).
            queryUnsignedContacts = { summaries(SyncBootstrap.listUnsignedContacts(context)) },
            queryLastSync = ::queryLastSync,
            openContactInSystem = ::openContactInSystem,
            queryOutboxStats = ::queryOutboxStats,
            queryPendingDeletes = ::queryPendingDeletes,
            queryConflicts = ::queryConflicts,
            queryQuarantinedChanges = ::queryQuarantinedChanges,
            retryQuarantinedChange = { SyncBootstrap.retryQuarantinedChange(context, it) },
            discardQuarantinedChange = { id ->
                unlessContactsAreUnreachable(logger, "discard") {
                    SyncBootstrap.discardQuarantinedChange(context, id, currentAccount())
                }
            },
            queryAdjustedContacts = ::queryAdjustedContacts,
            dismissAdjustment = { item ->
                val adjustment = ProtonAdjustment.valueOf(item.kind.name)
                SyncBootstrap.dismissProtonAdjustment(context, item.protonContactId, adjustment)
            },
            cancelDelete = ::cancelPendingDelete,
            // The held deletions shown are approved, by outbox row; the sync the view model asks for sends them.
            confirmHeldDeletes = { ids -> BulkDeleteGuard.approve(db.outboxDao(), ids, System.currentTimeMillis()) },
            resolveConflict = ::resolveConflict,
            queryContactsAccessApps = { ContactsAccessApps.list(activity, ContactsAccessKind.USER) },
            querySystemContactsAccessApps = { ContactsAccessApps.list(activity, ContactsAccessKind.SYSTEM) },
            onSyncIntervalChanged = ::handleSyncIntervalChanged,
            querySyncSwitch = ::querySyncSwitch,
            setSyncEnabled = ::setSyncEnabled,
            querySyncProgress = ::querySyncProgress,
            querySystemNoticeDismissed = { userPrefs.systemContactsNoticeDismissed },
            dismissSystemNotice = { userPrefs.systemContactsNoticeDismissed = true },
            queryAdvisoryState = { AdvisoryBootstrap.state(context, userPrefs) },
            setAdvisoryCheckEnabled = { AdvisoryBootstrap.setEnabled(context, it, userPrefs) },
            runAdvisoryCheck = { AdvisoryBootstrap.runCheck(context, userPrefs) },
            initialSyncIntervalHours = userPrefs.syncIntervalHours
        )
    }

    private val syncRunningMonitor = SyncRunningMonitor(
        account = ::currentAccount,
        onChange = { running, waiting -> viewModel.updateSyncRunning(running, waiting) },
        isOnline = { hasNetwork(activity) },
        requestedAt = { userPrefs.syncRequestedAtMillis }
    )

    fun actions() = SettingsActions(
        onSignedOut = onSignedOut,
        onOpenLinkedImport = { activity.startActivity(Intent(activity, LinkedImportActivity::class.java)) },
        onOpenContactsAccess = { kind -> activity.startActivity(ContactsAccessActivity.intent(activity, kind)) },
        onOpenContactsStorage = contactsStorageAction(),
        onOpenDeGoogledRoms = { activity.startActivity(Intent(activity, DeGoogledRomsActivity::class.java)) },
        onOpenDependencies = { activity.startActivity(Intent(activity, DependenciesActivity::class.java)) },
        onOpenRepository = { activity.startActivityIfAvailable(Intent(Intent.ACTION_VIEW, REPOSITORY_URL.toUri())) },
        onOpenSyncSettings = { activity.startActivityIfAvailable(Intent(Settings.ACTION_SYNC_SETTINGS)) }
    )

    fun onResume() {
        syncRunningMonitor.start()
        viewModel.refreshAdvisoryState()
        viewModel.refreshSyncSwitch()
    }

    fun onPause() = syncRunningMonitor.stop()

    fun dispose() = viewModel.dispose()

    fun currentAccount(): Account? =
        AccountManager.get(activity).getAccountsByType(PROTON_ACCOUNT_TYPE).firstOrNull()

    private suspend fun performSyncNow(): SettingsActionResult {
        val account = currentAccount()
            ?: return SettingsActionResult.Failure(reason = "no_account")
        SyncRequests.requestNow(context, account)
        return SettingsActionResult.Success()
    }

    private suspend fun queryLastSync(): LastSyncSummary {
        val status = SyncBootstrap.loadLauncherStatus(context)
        val failureMessage = if (status.lastSyncFailed) {
            activity.getString(SyncErrorCodes.messageRes(status.lastSyncErrorCode))
        } else {
            null
        }
        return LastSyncSummary(
            syncedAtMillis = status.lastSyncedAtMillis,
            lastRunAtMillis = status.lastRunAtMillis,
            failureMessage = failureMessage,
            failedContacts = status.failedContacts
        )
    }

    private suspend fun performSignOut(): SettingsActionResult {
        val account = currentAccount()
            ?: return SettingsActionResult.Failure(reason = "no_account")
        val result = logoutHelper.signOut(account)
        val criticalErrors = result.errors.filter { it != LogoutOrchestrator.LOGOUT_ERR_REVOKE }
        return if (criticalErrors.isEmpty()) {
            SettingsActionResult.Success()
        } else {
            SettingsActionResult.Failure(reason = criticalErrors.joinToString())
        }
    }

    private suspend fun queryVerificationStats(): VerificationStats {
        val (total, unverified) = SyncBootstrap.countVerificationStats(context)
        return VerificationStats(totalContacts = total, unverifiedContacts = unverified)
    }

    /** The unverified or unsigned contacts, with the names the Contacts apps show. */
    private suspend fun summaries(refs: List<UnverifiedContactRef>): List<UnverifiedContactSummary> {
        if (refs.isEmpty()) return emptyList()
        val names = resolveDisplayNames(refs.map { it.androidRawContactId })
        return refs.map { ref ->
            UnverifiedContactSummary(
                rawContactId = ref.androidRawContactId,
                protonContactId = ref.protonContactId,
                displayName = names[ref.androidRawContactId],
                lastError = ref.lastError
            )
        }
    }

    /**
     * Resolves the aggregated display name (the name Contacts apps
     * show — may come from a merged WhatsApp / Telegram row, not
     * just our Proton row) for each of the supplied
     * RawContacts._ID values. Returns a map keyed by rawContactId.
     */
    private fun resolveDisplayNames(rawIds: List<Long>): Map<Long, String?> =
        activity.contentResolver.displayNamesOfRawContacts(rawIds)

    /**
     * Opens the aggregated Contact (not just our RawContact) in
     * whichever Contacts app handles ACTION_VIEW. The user sees the
     * full merged view — Proton + WhatsApp + Telegram rows together
     * — which matches how they'd inspect the contact normally.
     */
    private fun openContactInSystem(rawContactId: Long) {
        val rawUri = Uri.withAppendedPath(
            ContactsContract.RawContacts.CONTENT_URI,
            rawContactId.toString()
        )
        val lookupUri = ContactsContract.RawContacts.getContactLookupUri(activity.contentResolver, rawUri)
            ?: return
        val view = Intent(Intent.ACTION_VIEW, lookupUri)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            activity.startActivity(view)
        } catch (_: ActivityNotFoundException) {
            // No Contacts app available — silently no-op rather than crash.
        }
    }

    /** The engines' phase and its "N of total" for the run in flight; null once the adapter has cleared it. */
    private fun querySyncProgress(): SyncProgress? = SyncProgressMapper.progress(
        userPrefs.syncProgressPhase,
        userPrefs.syncProgressDone,
        userPrefs.syncProgressTotal
    )

    /** Android's two switches (ADR-0004); with no account the slider shows Off. */
    private fun querySyncSwitch(): SyncSwitchState {
        val account = currentAccount() ?: return SyncSwitchState(accountOn = false, masterOn = true)
        return SyncSwitchState(
            accountOn = ContentResolver.getSyncAutomatically(account, ContactsContract.AUTHORITY),
            masterOn = ContentResolver.getMasterSyncAutomatically()
        )
    }

    /** The slider's Off position drives the per-account switch; the periodic worker checks it before requesting. */
    private fun setSyncEnabled(enabled: Boolean) {
        val account = currentAccount() ?: return
        ContentResolver.setSyncAutomatically(account, ContactsContract.AUTHORITY, enabled)
    }

    private fun handleSyncIntervalChanged(hours: Long) {
        userPrefs.syncIntervalHours = hours
        SyncScheduler.reschedule(context, hours)
    }

    private suspend fun queryOutboxStats(): OutboxStats {
        val outboxDao = db.outboxDao()
        return OutboxStats(
            pending = outboxDao.countPending(),
            quarantined = outboxDao.countQuarantined()
        )
    }

    /** Names come from the deleted rows the provider still keeps (ADR-0007: never from Room). */
    private suspend fun queryPendingDeletes(): List<PendingDelete> {
        val entries = db.outboxDao().listPendingDeletes()
        val held = BulkDeleteGuard.held(entries, System.currentTimeMillis()).mapTo(HashSet()) { it.id }
        val rawIds = entries.associate { entry ->
            entry.protonContactId to db.contactMapDao().findByProtonId(entry.protonContactId)?.androidRawContactId
        }
        val names = resolveDisplayNames(rawIds.values.filterNotNull())
        return entries.map { entry ->
            PendingDelete(
                protonContactId = entry.protonContactId,
                createdAt = entry.createdAt,
                displayName = rawIds[entry.protonContactId]?.let { names[it] },
                held = entry.id in held,
                outboxId = entry.id
            )
        }
    }

    /**
     * Names come from ContactsContract, not from our Room mapping
     * (ADR-0007), so the resolution happens here rather than in
     * `:core:sync`. A null name means the local row is gone — expected
     * for a failed deletion.
     */
    private suspend fun queryQuarantinedChanges(): List<QuarantinedChange> {
        val refs = SyncBootstrap.listQuarantinedChanges(context)
        if (refs.isEmpty()) return emptyList()
        val names = resolveDisplayNames(refs.mapNotNull { it.androidRawContactId })
        return refs.map { ref ->
            QuarantinedChange(
                outboxId = ref.outboxId,
                displayName = ref.androidRawContactId?.let { names[it] },
                operation = ref.op.toUiOperation(),
                reason = ref.lastError,
                rawContactId = ref.androidRawContactId
            )
        }
    }

    /** Values fitted to Proton's editor rules before sending; names from the provider (ADR-0007). */
    private suspend fun queryAdjustedContacts(): List<AdjustedContact> {
        val refs = SyncBootstrap.listProtonAdjustments(context)
        if (refs.isEmpty()) return emptyList()
        val names = resolveDisplayNames(refs.mapNotNull { it.androidRawContactId })
        return refs.map { ref ->
            AdjustedContact(
                protonContactId = ref.protonContactId,
                displayName = ref.androidRawContactId?.let { names[it] },
                kind = ProtonAdjustmentKind.valueOf(ref.adjustment.name),
                rawContactId = ref.androidRawContactId
            )
        }
    }

    /** Names come from the provider rows, deleted ones included (ADR-0007: never from Room). */
    private suspend fun queryConflicts(): List<ConflictInfo> {
        val conflicts = db.contactMapDao().listConflicts()
        val names = resolveDisplayNames(conflicts.map { it.androidRawContactId })
        return conflicts.map { entity ->
            ConflictInfo(
                protonContactId = entity.protonContactId,
                displayName = names[entity.androidRawContactId],
                // A failed signature is the whole reason: no fields conflict, and the stored text is not for display.
                conflictFields = entity.lastError?.takeIf { it != UNVERIFIED_CONFLICT }?.removePrefix("conflict: "),
                serverDeleted = entity.lastError == SERVER_DELETED_CONFLICT,
                localRemoved = entity.lastError == LOCAL_REMOVED_CONFLICT,
                serverEdited = entity.lastError == SERVER_EDITED_CONFLICT,
                deleteUnchecked = entity.lastError == UNCHECKED_DELETE_CONFLICT,
                signatureFailed = entity.isSigned && !entity.isVerified
            )
        }
    }

    /** Undoes a local deletion (ADR-0022): the row comes back, and a sync settles the rest. */
    private suspend fun cancelPendingDelete(protonContactId: String) {
        val account = currentAccount() ?: return
        unlessContactsAreUnreachable(logger, "keep") {
            SyncBootstrap.cancelPendingDelete(activity, account, protonContactId)
        }
        performSyncNow()
    }

    private suspend fun resolveConflict(protonContactId: String, resolution: ConflictResolution) {
        unlessContactsAreUnreachable(logger, "conflict answer") {
            SyncBootstrap.resolveConflict(
                activity,
                protonContactId,
                useLocal = resolution == ConflictResolution.USE_LOCAL,
                account = currentAccount()
            )
        }
    }

    /**
     * Android 15+ "Contacts storage" (default account for new
     * contacts). Null when the screen is missing so the button hides.
     */
    private fun contactsStorageAction(): (() -> Unit)? {
        val intent = Intent(ACTION_SET_DEFAULT_ACCOUNT)
        if (activity.packageManager.resolveActivity(intent, 0) == null) return null
        return { activity.startActivityIfAvailable(intent) }
    }

    private companion object {
        // ContactsContract.Settings.ACTION_SET_DEFAULT_ACCOUNT (API 35); spelled out for minSdk 26.
        const val ACTION_SET_DEFAULT_ACCOUNT = "android.provider.action.SET_DEFAULT_ACCOUNT"
    }
}

/**
 * A null [ChangeOp] means the stored op_type is not one this build
 * understands; the UI still lists the row so it can be discarded.
 */
private fun ChangeOp?.toUiOperation(): QuarantinedOperation = when (this) {
    ChangeOp.CREATE -> QuarantinedOperation.CREATE
    ChangeOp.UPDATE -> QuarantinedOperation.UPDATE
    ChangeOp.DELETE -> QuarantinedOperation.DELETE
    null -> QuarantinedOperation.UNKNOWN
}

/**
 * `DISPLAY_NAME_PRIMARY` of each of [rawIds], asked for in queries of at most
 * [RAW_IDS_PER_QUERY] ids: the provider's SQLite takes at most 999 bound values in one statement
 * before 3.32 (Android 11 and older), and a longer list of unverified or unsigned contacts threw
 * (review 2026-12-24).
 */
internal fun ContentResolver.displayNamesOfRawContacts(rawIds: List<Long>): Map<Long, String?> {
    val projection = arrayOf(ContactsContract.RawContacts._ID, ContactsContract.RawContacts.DISPLAY_NAME_PRIMARY)
    val out = HashMap<Long, String?>(rawIds.size)
    for (chunk in rawIds.chunked(RAW_IDS_PER_QUERY)) {
        val selection = "${ContactsContract.RawContacts._ID} IN (${chunk.joinToString(",") { "?" }})"
        val args = chunk.map { it.toString() }.toTypedArray()
        query(ContactsContract.RawContacts.CONTENT_URI, projection, selection, args, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                out[cursor.getLong(0)] = cursor.getString(1)
            }
        }
    }
    return out
}

private const val RAW_IDS_PER_QUERY = 900

/**
 * Runs a "keep", a "discard" or a conflict answer that brings a deleted row back before it is
 * recorded (ADR-0029, amended 2026-12-27). When the contacts cannot be reached (no provider, no
 * account, no permission) nothing was recorded: the entry stays in its list, to be answered
 * again, and the reason goes to the log. Recorded all the same, the answer left a tombstone
 * that the next sync queued as a deletion of the contact the user had kept.
 */
internal suspend fun unlessContactsAreUnreachable(logger: Logger, what: String, action: suspend () -> Unit) {
    try {
        action()
    } catch (e: RemoteException) {
        logger.warn(e) { "$what: the contacts could not be reached; nothing was changed" }
    } catch (e: SecurityException) {
        logger.warn(e) { "$what: no access to the contacts; nothing was changed" }
    }
}
