package com.toothless.collar

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Lets a computer connected over adb poke the collar, for testing:
 *   adb shell am broadcast -a com.toothless.collar.SYNC_NOW -n com.toothless.collar/.CommandReceiver
 * Guarded by the DUMP permission in the manifest, so only adb/system can send it — not other apps.
 */
class CommandReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != CollarService.ACTION_SYNC_NOW) return
        val enabled = context.getSharedPreferences(CollarService.PREFS, Context.MODE_PRIVATE)
            .getBoolean("enabled", false)
        if (!enabled) {
            Log.w("CommandReceiver", "tracking is off; ignoring sync request")
            return
        }
        try {
            // The tracking service is already running in the foreground, so a plain start is allowed.
            context.startService(Intent(context, CollarService::class.java).setAction(CollarService.ACTION_SYNC_NOW))
        } catch (e: Exception) {
            Log.w("CommandReceiver", "couldn't reach the tracking service", e)
        }
    }
}
