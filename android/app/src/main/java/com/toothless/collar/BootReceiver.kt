package com.toothless.collar

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

/** Restarts tracking after the watch reboots or the app is updated, if it was on before. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return
        val prefs = context.getSharedPreferences(CollarService.PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean("enabled", false)) {
            ContextCompat.startForegroundService(context, Intent(context, CollarService::class.java))
        }
    }
}
