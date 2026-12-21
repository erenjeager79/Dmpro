package com.dmpro.app

import android.content.Context
import java.io.File

/**
 * SpeedPass3: startup breadcrumbs in filesDir/startup.log.
 *
 * A hard kill (LMK / OEM killer on iQOO OriginOS) leaves no exception —
 * the last breadcrumb tells us exactly which startup stage the process
 * died in. Shown inside the crash dialog on the next successful launch
 * (CrashCatcher.peek is read at the very start of onCreate).
 */
object StartupLog {

    private fun file(ctx: Context): File =
        File(ctx.applicationContext.filesDir, "startup.log")

    @Synchronized
    fun mark(ctx: Context, stage: String) {
        runCatching {
            val f = file(ctx)
            if (f.exists() && f.length() > 64 * 1024) f.writeText("")
            f.appendText("${System.currentTimeMillis()} $stage\n")
        }
    }

    fun tail(ctx: Context, maxLines: Int = 25): String =
        runCatching {
            file(ctx).readLines().takeLast(maxLines).joinToString("\n")
        }.getOrDefault("")

    fun clear(ctx: Context) {
        runCatching { file(ctx).delete() }
    }
}
