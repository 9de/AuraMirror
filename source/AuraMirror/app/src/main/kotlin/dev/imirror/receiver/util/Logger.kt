package dev.imirror.receiver.util

import timber.log.Timber

/**
 * Logger - A thin wrapper around Timber for iMirror-specific logging, plus the
 * AURA Mirror (iQ 5 build) in-app diagnostics ring buffer (see [DiagLog]).
 *
 * Timber must be initialized in MirrorApp.onCreate() before Logger is used.
 */
object Logger {

    /** Verbose message (debug builds only via Timber, always kept in the diagnostics ring). */
    fun v(message: String) {
        DiagLog.add("V", message)
        Timber.v(message)
    }

    /** Debug message. */
    fun d(message: String) {
        DiagLog.add("D", message)
        Timber.d(message)
    }

    /** Informational message (key lifecycle events, state changes). */
    fun i(message: String) {
        DiagLog.add("I", message)
        Timber.i(message)
    }

    /** Warning (something unexpected happened but we can recover). */
    fun w(message: String) {
        DiagLog.add("W", message)
        Timber.w(message)
    }

    /**
     * Error with an optional exception. Every exception should be logged through here.
     */
    fun e(message: String, throwable: Throwable? = null) {
        DiagLog.add("E", message, throwable)
        if (throwable != null) {
            Timber.e(throwable, message)
        } else {
            Timber.e(message)
        }
    }
}
