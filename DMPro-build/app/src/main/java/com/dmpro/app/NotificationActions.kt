package com.dmpro.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.launch

/** Notification quick-actions (item 14): Pause all / Resume all. */
class NotificationActions : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            "com.dmpro.app.PAUSE_ALL" -> EngineRepo.scope.launch { EngineRepo.pauseAll() }
            "com.dmpro.app.RESUME_ALL" -> EngineRepo.scope.launch { EngineRepo.resumeAll() }
        }
    }
}




