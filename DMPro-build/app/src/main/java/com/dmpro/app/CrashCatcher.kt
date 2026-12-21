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

    /** SpeedPass3: write a startup-stage failure as the crash report. */
    fun report(app: Context, stage: String, e: Throwable) {
        runCatching {
            File(app.filesDir, "crash.txt").writeText(
                buildString {
                    appendLine("${java.util.Date()} — startup stage: $stage")
                    appendLine("${e.javaClass.name}: ${e.message}")
                    appendLine(e.stackTraceToString())
                }
            )
        }
    }

    /** SpeedPass3: read WITHOUT deleting — the old consume() deleted the
     *  report at the END of onCreate, so a crash loop during startup
     *  hid the error forever. Peek early, clear only after showing. */
    fun peek(app: Context): String? {
        val f = File(app.filesDir, "crash.txt")
        if (!f.exists()) return null
        return runCatching { f.readText() }.getOrNull()
    }

    fun clear(app: Context) {
        runCatching { File(app.filesDir, "crash.txt").delete() }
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




