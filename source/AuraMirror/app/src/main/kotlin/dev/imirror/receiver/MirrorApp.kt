package dev.imirror.receiver

import android.app.Application
import android.os.Process
import dev.imirror.receiver.util.DiagLog
import dev.imirror.receiver.util.Logger
import timber.log.Timber

/**
 * MirrorApp - The Application class for iMirror.
 *
 * AURA Mirror (iQ 5 build): also sets up the persistent diagnostics log
 * ([DiagLog.initPersistence]) and a Java uncaught-exception logger so a crash tail from
 * the previous run can be shown on the built-in diagnostics page after a restart.
 */
class MirrorApp : Application() {

    override fun onCreate() {
        super.onCreate()
        DiagLog.initPersistence(filesDir)
        installCrashLogger()
        initLogging()
        DiagLog.add("I", "AURA Mirror ${BuildConfig.VERSION_NAME} (versionCode ${BuildConfig.VERSION_CODE}) process started, pid=${Process.myPid()}")
    }

    /**
     * Logs Java/Kotlin uncaught exceptions (synchronously flushed by DiagLog) before handing
     * the exception to the platform's default handler. Native crashes (SIGSEGV) cannot be
     * caught here - for those the persistent log simply ends at the last native call logged.
     */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { Logger.e("UNCAUGHT EXCEPTION in thread '${thread.name}'", throwable) }
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                runCatching { throwable.printStackTrace() }
                Process.killProcess(Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
    }

    /**
     * Sets up Timber logging.
     * In debug builds: logs to Android logcat with full file/line info.
     */
    private fun initLogging() {
        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
        }
    }
}
