package com.dmpro.app

import android.content.Context
import java.io.File

/**
 * Captures uncaught exceptions to filesDir/crash.txt so the NEXT launch can
 * show the user the real error (honest UI) instead of a silent kill.
 */
object CrashCatcher {

    fun install(app: Context) {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                File(app.filesDir, "crash.txt").writeText(
                    buildString {
                        appendLine("${java.util.Date()} — ${Thread.currentThread().name}")
                        appendLine("${e.javaClass.name}: ${e.message}")
                        appendLine(e.stackTraceToString())
                        e.cause?.let { appendLine("Caused by: ${it.javaClass.name}: ${it.message}") }
                    }
                )
            }
            if (prev != null) prev.uncaughtException(t, e)
            else {
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }
    }

    /** Returns and clears the previous crash report, if any. */
    fun consume(app: Context): String? {
        val f = File(app.filesDir, "crash.txt")
        if (!f.exists()) return null
        val txt = runCatching { f.readText() }.getOrNull()
        runCatching { f.delete() }
        return txt
    }
}




