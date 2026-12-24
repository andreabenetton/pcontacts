// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.app

import android.app.Application
import io.pcontacts.app.advisories.AdvisoryScheduler
import io.pcontacts.app.auth.ProtonAccountRegistrar
import io.pcontacts.app.logging.AndroidLogcatSink
import io.pcontacts.app.notifications.NotificationChannels
import io.pcontacts.app.sync.SyncScheduler
import io.pcontacts.core.logging.ProcessLogSink
import io.pcontacts.core.storage.SharedPreferencesUserPreferences

class PcontactsApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Before anything builds an HTTP client or opens the secret store: their warnings go here.
        ProcessLogSink.install(AndroidLogcatSink())
        NotificationChannels.createAll(this)
        ProtonAccountRegistrar.dropLegacyUserData(this)
        val prefs = SharedPreferencesUserPreferences(this)
        SyncScheduler.schedulePeriodic(this, prefs.syncIntervalHours)
        if (prefs.advisoryCheckEnabled) AdvisoryScheduler.schedule(this)
    }
}
