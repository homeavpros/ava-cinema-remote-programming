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
 * Watches the battery in the background (via a repeating alarm, so it works even when the app
 * is closed) and plays the "10% Battery tone" every 5 minutes while the battery is at/below 10%
 * and not charging. A heads-up popup lets the user mute it for 4 hours, and charging stops it.
 */
object BatteryGuard {
    const val ACTION_CHECK = "com.homeavpros.avacompanion.BATTERY_CHECK"
    const val ACTION_MUTE = "com.homeavpros.avacompanion.BATTERY_MUTE"
    const val THRESHOLD = 10
    const val INTERVAL_MS = 5 * 60_000L
    private const val NOTIF_ID = 3
    private const val CHANNEL = "battery"

    fun start(ctx: Context) {
        if (!AppState.batteryTone(ctx)) { cancel(ctx); return }
        scheduleNext(ctx, 8_000L)       // first check shortly after start
    }

    fun scheduleNext(ctx: Context, delayMs: Long) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val at = System.currentTimeMillis() + delayMs
        try { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, checkIntent(ctx)) } catch (_: Exception) {}
    }

    fun cancel(ctx: Context) {
        try { ctx.getSystemService(AlarmManager::class.java)?.cancel(checkIntent(ctx)) } catch (_: Exception) {}
        clearNotification(ctx)
    }

    private fun checkIntent(ctx: Context): PendingIntent {
        val i = Intent(ctx, BatteryReceiver::class.java).setAction(ACTION_CHECK)
        return PendingIntent.getBroadcast(ctx, 101, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    /** The core evaluation, run on each alarm tick. */
    fun evaluate(ctx: Context) {
        if (!AppState.batteryTone(ctx)) { clearNotification(ctx); return }
        val bm = ctx.getSystemService(BatteryManager::class.java) ?: return
        val level = try { bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) } catch (_: Exception) { -1 }
        val charging = try { bm.isCharging } catch (_: Exception) { false }
        if (charging) { AppState.clearBatteryMute(ctx); clearNotification(ctx); return }   // plugged in: stop
        if (level < 0 || level > THRESHOLD) { clearNotification(ctx); return }
        if (System.currentTimeMillis() < AppState.batteryMuteUntil(ctx)) return             // muted for now
        Tones.lowBattery(ctx)
        showPopup(ctx, level)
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
        val n = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_idle_low_battery)
            .setContentTitle("Remote battery low — $level%")
            .setContentText("Plug in this remote. Tap Mute to silence the tone for 4 hours.")
            .setCategory(Notification.CATEGORY_ALARM)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Mute 4 hours", mute).build())
            .setAutoCancel(false)
            .build()
        try { mgr.notify(NOTIF_ID, n) } catch (_: Exception) {}
    }

    fun clearNotification(ctx: Context) {
        try { ctx.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID) } catch (_: Exception) {}
    }
}

/** Receives the periodic battery check, the Mute action, and charger-connected events. */
class BatteryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ctx = context.applicationContext
        when (intent.action) {
            BatteryGuard.ACTION_MUTE -> {
                AppState.muteBatteryTone(ctx, 4)
                BatteryGuard.clearNotification(ctx)
            }
            Intent.ACTION_POWER_CONNECTED -> {
                AppState.clearBatteryMute(ctx)
                BatteryGuard.clearNotification(ctx)
            }
            else -> {   // ACTION_CHECK (and any explicit wake)
                BatteryGuard.evaluate(ctx)
            }
        }
        // Keep the 5-minute cycle going while the feature is on.
        if (AppState.batteryTone(ctx)) BatteryGuard.scheduleNext(ctx, BatteryGuard.INTERVAL_MS)
        else BatteryGuard.cancel(ctx)
    }
}
