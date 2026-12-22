package com.homeavpros.avacompanion

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Bring back "always reachable" after the remote reboots. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            ReachService.ensure(context.applicationContext)
            BatteryGuard.start(context.applicationContext)
        }
    }
}
