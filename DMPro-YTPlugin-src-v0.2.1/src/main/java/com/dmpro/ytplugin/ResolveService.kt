/*
 * DMPro YT Plugin — GPL-3.0 (see LICENSE in this module).
 * Copyright (C) 2026 DMPro contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 */
package com.dmpro.ytplugin

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import org.json.JSONObject

/**
 * Bound-service IPC endpoint. Contract (Messenger messages):
 *   request : what=1, data={"url": "..."}, replyTo=<caller Messenger>
 *   response: what=2 (ok) data={"json": "{...ok:true...}"}
 *             what=3 (err) data={"json": "{...ok:false, error:cause...}"}
 * Guarded by the custom signature permission declared in the manifest.
 */
class ResolveService : Service() {

    companion object {
        const val WHAT_RESOLVE = 1
        const val WHAT_OK = 2
        const val WHAT_ERR = 3
    }

    private lateinit var messenger: Messenger

    override fun onCreate() {
        super.onCreate()
        messenger = Messenger(object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(msg: Message) {
                if (msg.what != WHAT_RESOLVE) return
                val url = msg.data?.getString("url") ?: return
                val reply = msg.replyTo ?: return
                Thread {
                    val json = try {
                        YtResolver.resolve(url)
                    } catch (t: Throwable) {
                        JSONObject()
                            .put("ok", false)
                            .put("error", t.javaClass.simpleName + ": " + (t.message ?: "unknown"))
                            .toString()
                    }
                    val ok = try {
                        JSONObject(json).optBoolean("ok", false)
                    } catch (t: Throwable) {
                        false
                    }
                    val out = Message.obtain(null, if (ok) WHAT_OK else WHAT_ERR)
                    out.data = Bundle().apply { putString("json", json) }
                    try {
                        reply.send(out)
                    } catch (t: Throwable) {
                        // caller went away — nothing to do
                    }
                }.start()
            }
        })
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder
}
