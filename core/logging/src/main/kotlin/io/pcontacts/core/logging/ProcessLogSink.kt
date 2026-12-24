// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.logging

/**
 * The sink of loggers that are built deep in a layer and handed none: the HTTP interceptors
 * and the secret store. It swallows every record, like [NoOpSink], until the app installs its
 * sink once at start. Review 2026-12-24: those loggers defaulted to [NoOpSink] and no caller
 * passed another, so their warnings (a revoked session, a secret that no longer opens, a Proton
 * error code) were written nowhere.
 *
 * Records still pass [RedactingLogger] first; this only decides where a redacted record goes.
 */
object ProcessLogSink : LogSink {

    @Volatile private var target: LogSink = NoOpSink

    fun install(sink: LogSink) {
        target = sink
    }

    override fun emit(level: LogLevel, tag: String, msg: String, throwableInfo: String?) =
        target.emit(level, tag, msg, throwableInfo)
}
