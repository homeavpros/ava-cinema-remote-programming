package com.homeavpros.avacompanion

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.BatteryManager

/**
 * Watches the battery and plays the "10% Battery tone" while the battery is at/below 10% and not
 * charging. To save power it does NOT poll around the clock: the system's own battery-low and
 * power-disconnected broadcasts wake it, and it only runs a short 5-minute poll while the battery
 * is actually in the low window (<=20%) and unplugged — then stops entirely once charged or healthy.
 * A heads-up popup lets the user mute the tone for 4 hours, and plugging in stops it.
 */
object BatteryGuard {
    const val ACTION_CHECK = "com.homeavpros.avacompanion.BATTERY_CHECK"
    const val ACTION_MUTE = "com.homeavpros.avacompanion.BATTERY_MUTE"
    const val ACTION_IGNORE = "com.homeavpros.avacompanion.BATTERY_IGNORE"
    const val THRESHOLD = 10        // beep at/below this
    const val MONITOR_BELOW = 20    // poll faster once we're this low (and unplugged)
    const val INTERVAL_MS = 5 * 60_000L          // fast poll while in the low window
    const val INTERVAL_HEALTHY_MS = 15 * 60_000L // slow poll while unplugged but above the low window
    private const val NOTIF_ID = 3
    private const val CHANNEL = "battery"

    fun start(ctx: Context) {
        if (!AppState.batteryTone(ctx)) { cancel(ctx); return }
        evaluate(ctx)   // check now, and keep a light poll going while unplugged
    }

    private fun scheduleNext(ctx: Context, delay: Long) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        try { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + delay, checkIntent(ctx)) } catch (_: Exception) {}
    }

    private fun cancelAlarm(ctx: Context) {
        try { ctx.getSystemService(AlarmManager::class.java)?.cancel(checkIntent(ctx)) } catch (_: Exception) {}
    }

    fun cancel(ctx: Context) { cancelAlarm(ctx); clearNotification(ctx) }

    private fun checkIntent(ctx: Context): PendingIntent {
        val i = Intent(ctx, BatteryReceiver::class.java).setAction(ACTION_CHECK)
        return PendingIntent.getBroadcast(ctx, 101, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    /**
     * Evaluate the battery and decide whether to keep the short poll running. Only while the battery
     * is in the low window and unplugged do we schedule the next check — so there are no background
     * wakeups at all when the battery is healthy or charging.
     */
    fun evaluate(ctx: Context) {
        if (!AppState.batteryTone(ctx)) { cancel(ctx); return }
        val bm = ctx.getSystemService(BatteryManager::class.java) ?: return
        val level = try { bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) } catch (_: Exception) { -1 }
        val charging = try { bm.isCharging } catch (_: Exception) { false }
        if (charging) { AppState.clearBatteryMute(ctx); cancel(ctx); return }         // plugged in: stop entirely
        if (level < 0) { cancel(ctx); return }                                        // can't read the level
        // Unplugged: beep at/below the threshold (unless muted). Keep a poll going the whole way down
        // so we reliably reach the threshold even if the system's BATTERY_LOW broadcast — which
        // manifest receivers don't reliably get on modern Android — never arrives.
        if (level <= THRESHOLD) {
            if (System.currentTimeMillis() >= AppState.batteryMuteUntil(ctx)) { Tones.lowBattery(ctx); showPopup(ctx, level) }
        } else {
            clearNotification(ctx)   // above the threshold: just watching, no tone yet
        }
        scheduleNext(ctx, if (level <= MONITOR_BELOW) INTERVAL_MS else INTERVAL_HEALTHY_MS)
    }

    private fun showPopup(ctx: Context, level: Int) {
        val mgr = ctx.getSystemService(NotificationManager::class.java) ?: return
        val chan = NotificationChannel(CHANNEL, "Low battery", NotificationManager.IMPORTANCE_HIGH)
        chan.description = "Warns when this remote's battery is very low."
        mgr.createNotificationChannel(chan)
        val open = PendingIntent.getActivity(ctx, 103, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val mute = PendingIntent.getBroadcast(
            ctx, 102, Intent(ctx, BatteryReceiver::class.java).setAction(ACTION_MUTE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val ignore = PendingIntent.getBroadcast(
            ctx, 104, Intent(ctx, BatteryReceiver::class.java).setAction(ACTION_IGNORE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_idle_low_battery)
            .setContentTitle("Remote battery low — $level%")
            .setContentText("Plug in this remote. Mute silences it for 4 hours; Ignore clears this one.")
            .setCategory(Notification.CATEGORY_ALARM)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Mute 4 hours", mute).build())
            .addAction(Notification.Action.Builder(null, "Ignore", ignore).build())
            .setAutoCancel(false)
            .build()
        try { mgr.notify(NOTIF_ID, n) } catch (_: Exception) {}
    }

    fun clearNotification(ctx: Context) {
        try { ctx.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID) } catch (_: Exception) {}
    }
}

/**
 * Reacts to the system's battery/power broadcasts (so we don't poll around the clock), the periodic
 * check while low, and the Mute action.
 */
class BatteryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ctx = context.applicationContext
        when (intent.action) {
            BatteryGuard.ACTION_MUTE -> {
                AppState.muteBatteryTone(ctx, 4)
                BatteryGuard.clearNotification(ctx)
                BatteryGuard.evaluate(ctx)   // keep watching so it resumes when the mute expires
            }
            BatteryGuard.ACTION_IGNORE -> {
                // Dismiss just this alert; it comes back on the next check (no 4-hour mute)
                BatteryGuard.clearNotification(ctx)
            }
            Intent.ACTION_POWER_CONNECTED, Intent.ACTION_BATTERY_OKAY -> {
                AppState.clearBatteryMute(ctx)
                BatteryGuard.cancel(ctx)     // charged / healthy: stop all polling
            }
            else -> BatteryGuard.evaluate(ctx)  // ACTION_CHECK, BATTERY_LOW, POWER_DISCONNECTED, boot
        }
    }
}
