package com.intercom.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class RestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val prefs = context.getSharedPreferences(IntercomService.PREFS_NAME, Context.MODE_PRIVATE)
        val killedByUser = prefs.getBoolean(IntercomService.KEY_EXPLICITLY_KILLED, true)
        if (!killedByUser) {
            val isHost = prefs.getBoolean(IntercomService.KEY_IS_HOST, true)
            val peerIp = prefs.getString(IntercomService.KEY_MANUAL_IP, "")
            val serviceIntent = Intent(context, IntercomService::class.java).apply {
                action = IntercomService.ACTION_START
                putExtra(IntercomService.EXTRA_IS_HOST, isHost)
                putExtra(IntercomService.EXTRA_PEER_IP, peerIp)
            }
            try {
                ContextCompat.startForegroundService(context, serviceIntent)
            } catch (_: Exception) {
            }
        }
    }
}
