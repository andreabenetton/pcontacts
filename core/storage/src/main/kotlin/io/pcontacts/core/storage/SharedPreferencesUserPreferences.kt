// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.storage

import android.content.Context

/**
 * [UserPreferences] backed by plain (non-encrypted) SharedPreferences.
 * These values are not secret — sync interval, UI preferences, etc.
 */
class SharedPreferencesUserPreferences(context: Context) : UserPreferences {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override var syncIntervalHours: Long
        get() = prefs.getLong(KEY_SYNC_INTERVAL, UserPreferences.DEFAULT_SYNC_INTERVAL_HOURS)
        set(value) {
            require(value in UserPreferences.ALLOWED_INTERVALS_HOURS) {
                "syncIntervalHours must be one of ${UserPreferences.ALLOWED_INTERVALS_HOURS}"
            }
            prefs.edit().putLong(KEY_SYNC_INTERVAL, value).apply()
        }

    override var notificationPermissionRequested: Boolean
        get() = prefs.getBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, false)
        set(value) { prefs.edit().putBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, value).apply() }

    override var contactsPermissionRequested: Boolean
        get() = prefs.getBoolean(KEY_CONTACTS_PERMISSION_REQUESTED, false)
        set(value) { prefs.edit().putBoolean(KEY_CONTACTS_PERMISSION_REQUESTED, value).apply() }

    override var lastSyncSuccessAtMillis: Long
        get() = prefs.getLong(KEY_LAST_SYNC_SUCCESS_AT, 0L)
        set(value) { prefs.edit().putLong(KEY_LAST_SYNC_SUCCESS_AT, value).apply() }

    override var lastSyncRunAtMillis: Long
        get() = prefs.getLong(KEY_LAST_SYNC_RUN_AT, 0L)
        set(value) { prefs.edit().putLong(KEY_LAST_SYNC_RUN_AT, value).apply() }

    override var syncRequestedAtMillis: Long
        get() = prefs.getLong(KEY_SYNC_REQUESTED_AT, 0L)
        set(value) { prefs.edit().putLong(KEY_SYNC_REQUESTED_AT, value).apply() }

    override var lastSyncErrorCode: String?
        get() = prefs.getString(KEY_LAST_SYNC_ERROR_CODE, null)
        set(value) {
            prefs.edit().apply {
                if (value == null) remove(KEY_LAST_SYNC_ERROR_CODE) else putString(KEY_LAST_SYNC_ERROR_CODE, value)
            }.apply()
        }

    override var verificationNonce: String?
        get() = prefs.getString(KEY_VERIFICATION_NONCE, null)
        set(value) {
            prefs.edit().apply {
                if (value == null) remove(KEY_VERIFICATION_NONCE) else putString(KEY_VERIFICATION_NONCE, value)
            }.apply()
        }

    override var lastSyncFailedContacts: Int
        get() = prefs.getInt(KEY_LAST_SYNC_FAILED_CONTACTS, 0)
        set(value) { prefs.edit().putInt(KEY_LAST_SYNC_FAILED_CONTACTS, value).apply() }

    override var syncProgressPhase: String?
        get() = prefs.getString(KEY_SYNC_PROGRESS_PHASE, null)
        set(value) {
            prefs.edit().apply {
                if (value == null) remove(KEY_SYNC_PROGRESS_PHASE) else putString(KEY_SYNC_PROGRESS_PHASE, value)
            }.apply()
        }

    override var syncProgressDone: Int
        get() = prefs.getInt(KEY_SYNC_PROGRESS_DONE, 0)
        set(value) { prefs.edit().putInt(KEY_SYNC_PROGRESS_DONE, value).apply() }

    override var syncProgressTotal: Int
        get() = prefs.getInt(KEY_SYNC_PROGRESS_TOTAL, 0)
        set(value) { prefs.edit().putInt(KEY_SYNC_PROGRESS_TOTAL, value).apply() }

    override var syncProblemsNotified: Int
        get() = prefs.getInt(KEY_SYNC_PROBLEMS_NOTIFIED, 0)
        set(value) { prefs.edit().putInt(KEY_SYNC_PROBLEMS_NOTIFIED, value).apply() }

    override var systemContactsNoticeDismissed: Boolean
        get() = prefs.getBoolean(KEY_SYSTEM_CONTACTS_NOTICE_DISMISSED, false)
        set(value) { prefs.edit().putBoolean(KEY_SYSTEM_CONTACTS_NOTICE_DISMISSED, value).apply() }

    override var signInScreenshotsAllowed: Boolean
        get() = prefs.getBoolean(KEY_SIGN_IN_SCREENSHOTS_ALLOWED, false)
        set(value) { prefs.edit().putBoolean(KEY_SIGN_IN_SCREENSHOTS_ALLOWED, value).apply() }

    override var secretsStorageUpgraded: Boolean
        get() = prefs.getBoolean(KEY_SECRETS_STORAGE_UPGRADED, false)
        set(value) { prefs.edit().putBoolean(KEY_SECRETS_STORAGE_UPGRADED, value).commit() }

    override var vulnerabilityNoticeVersionCode: Int
        get() = prefs.getInt(KEY_VULNERABILITY_NOTICE_VERSION_CODE, 0)
        set(value) { prefs.edit().putInt(KEY_VULNERABILITY_NOTICE_VERSION_CODE, value).apply() }

    override var advisoryCheckEnabled: Boolean
        get() = prefs.getBoolean(KEY_ADVISORY_CHECK_ENABLED, false)
        set(value) { prefs.edit().putBoolean(KEY_ADVISORY_CHECK_ENABLED, value).apply() }

    override var lastAdvisoryCheckAtMillis: Long
        get() = prefs.getLong(KEY_LAST_ADVISORY_CHECK_AT, 0L)
        set(value) { prefs.edit().putLong(KEY_LAST_ADVISORY_CHECK_AT, value).apply() }

    override var bulkDeleteApprovedAtMillis: Long
        get() = prefs.getLong(KEY_BULK_DELETE_APPROVED_AT, 0L)
        set(value) { prefs.edit().putLong(KEY_BULK_DELETE_APPROVED_AT, value).apply() }

    override var advisoryResultJson: String?
        get() = prefs.getString(KEY_ADVISORY_RESULT, null)
        set(value) {
            prefs.edit().apply {
                if (value == null) remove(KEY_ADVISORY_RESULT) else putString(KEY_ADVISORY_RESULT, value)
            }.apply()
        }

    override var advisoryNotifiedIds: String
        get() = prefs.getString(KEY_ADVISORY_NOTIFIED_IDS, "").orEmpty()
        set(value) { prefs.edit().putString(KEY_ADVISORY_NOTIFIED_IDS, value).apply() }

    override var advisoryMutedKeys: String
        get() = prefs.getString(KEY_ADVISORY_MUTED_KEYS, "").orEmpty()
        set(value) { prefs.edit().putString(KEY_ADVISORY_MUTED_KEYS, value).apply() }

    override fun clearSyncState() {
        prefs.edit()
            .remove(KEY_LAST_SYNC_SUCCESS_AT)
            .remove(KEY_LAST_SYNC_RUN_AT)
            .remove(KEY_SYNC_REQUESTED_AT)
            .remove(KEY_LAST_SYNC_ERROR_CODE)
            .remove(KEY_VERIFICATION_NONCE)
            .remove(KEY_LAST_SYNC_FAILED_CONTACTS)
            .remove(KEY_SYNC_PROGRESS_PHASE)
            .remove(KEY_SYNC_PROGRESS_DONE)
            .remove(KEY_SYNC_PROGRESS_TOTAL)
            .remove(KEY_SYNC_PROBLEMS_NOTIFIED)
            .remove(KEY_BULK_DELETE_APPROVED_AT)
            .commit()
    }

    private companion object {
        const val PREFS_NAME = "pcontacts_user_prefs"
        const val KEY_SYNC_INTERVAL = "sync_interval_hours"
        const val KEY_NOTIFICATION_PERMISSION_REQUESTED = "notification_permission_requested"
        const val KEY_CONTACTS_PERMISSION_REQUESTED = "contacts_permission_requested"
        const val KEY_LAST_SYNC_SUCCESS_AT = "last_sync_success_at"
        const val KEY_LAST_SYNC_RUN_AT = "last_sync_run_at"
        const val KEY_SYNC_REQUESTED_AT = "sync_requested_at"
        const val KEY_LAST_SYNC_ERROR_CODE = "last_sync_error_code"
        const val KEY_VERIFICATION_NONCE = "verification_nonce"
        const val KEY_LAST_SYNC_FAILED_CONTACTS = "last_sync_failed_contacts"
        const val KEY_SYNC_PROGRESS_PHASE = "sync_progress_phase"
        const val KEY_SYNC_PROGRESS_DONE = "sync_progress_done"
        const val KEY_SYNC_PROGRESS_TOTAL = "sync_progress_total"
        const val KEY_SYSTEM_CONTACTS_NOTICE_DISMISSED = "system_contacts_notice_dismissed"
        const val KEY_SYNC_PROBLEMS_NOTIFIED = "sync_problems_notified"
        const val KEY_SIGN_IN_SCREENSHOTS_ALLOWED = "sign_in_screenshots_allowed"
        const val KEY_BULK_DELETE_APPROVED_AT = "bulk_delete_approved_at"
        const val KEY_SECRETS_STORAGE_UPGRADED = "secrets_storage_upgraded"
        const val KEY_VULNERABILITY_NOTICE_VERSION_CODE = "vulnerability_notice_version_code"
        const val KEY_ADVISORY_CHECK_ENABLED = "advisory_check_enabled"
        const val KEY_LAST_ADVISORY_CHECK_AT = "last_advisory_check_at"
        const val KEY_ADVISORY_RESULT = "advisory_result_json"
        const val KEY_ADVISORY_NOTIFIED_IDS = "advisory_notified_ids"
        const val KEY_ADVISORY_MUTED_KEYS = "advisory_muted_keys"
    }
}
