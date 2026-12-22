package com.homeavpros.avacompanion

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.net.Uri
import android.provider.Settings
import kotlin.concurrent.thread

object Tones {
    private val alarmAttrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    /** "Lost Remote Tone": the device's alarm sound, loud, for several seconds, so it can be found. */
    fun locate(ctx: Context) {
        val app = ctx.applicationContext
        thread(name = "locate-tone") {
            val restore = raiseAlarmVolume(app)
            try {
                val uri = firstUri(RingtoneManager.TYPE_ALARM, RingtoneManager.TYPE_RINGTONE, RingtoneManager.TYPE_NOTIFICATION)
                if (!playRingtone(app, uri, 6000, loop = true)) beepFallback(highPitched = true)
            } finally { restore() }
        }
    }

    /** "10% Battery tone": three short notification chirps — clearly different from the locate alarm. */
    fun lowBattery(ctx: Context) {
        val app = ctx.applicationContext
        thread(name = "battery-tone") {
            val restore = raiseAlarmVolume(app)
            try {
                val uri = firstUri(RingtoneManager.TYPE_NOTIFICATION, RingtoneManager.TYPE_RINGTONE, RingtoneManager.TYPE_ALARM)
                if (uri == null) { beepFallback(highPitched = false); return@thread }
                var played = false
                repeat(3) {
                    if (playRingtone(app, uri, 1100, loop = false)) played = true
                    Thread.sleep(450)
                }
                if (!played) beepFallback(highPitched = false)
            } finally { restore() }
        }
    }

    private fun firstUri(vararg types: Int): Uri? {
        for (t in types) RingtoneManager.getDefaultUri(t)?.let { return it }
        return Settings.System.DEFAULT_ALARM_ALERT_URI
    }

    /** Plays a ringtone URI on the alarm stream for [durationMs]. Returns false if it couldn't play. */
    private fun playRingtone(ctx: Context, uri: Uri?, durationMs: Long, loop: Boolean): Boolean {
        if (uri == null) return false
        return try {
            val r = RingtoneManager.getRingtone(ctx, uri) ?: return false
            r.audioAttributes = alarmAttrs
            try { r.isLooping = loop } catch (_: Throwable) {}
            r.play()
            Thread.sleep(durationMs)
            try { r.stop() } catch (_: Exception) {}
            true
        } catch (_: Exception) { false }
    }

    /** Last-resort beeps if no ringtone is available. */
    private fun beepFallback(highPitched: Boolean) {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_ALARM, 100)
            try {
                val tone = if (highPitched) ToneGenerator.TONE_CDMA_HIGH_L else ToneGenerator.TONE_CDMA_LOW_L
                repeat(if (highPitched) 6 else 3) { tg.startTone(tone, 300); Thread.sleep(450) }
                Thread.sleep(300)
            } catch (_: Exception) {}
            try { tg.release() } catch (_: Exception) {}
        } catch (_: Exception) {}
    }

    /** Turns the alarm volume up so the tone is actually heard; returns a function that restores it. */
    private fun raiseAlarmVolume(ctx: Context): () -> Unit {
        val am = ctx.getSystemService(AudioManager::class.java) ?: return {}
        val old = try { am.getStreamVolume(AudioManager.STREAM_ALARM) } catch (_: Exception) { -1 }
        try {
            val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            am.setStreamVolume(AudioManager.STREAM_ALARM, max, 0)
        } catch (_: Exception) {}
        return {
            if (old >= 0) try { am.setStreamVolume(AudioManager.STREAM_ALARM, old, 0) } catch (_: Exception) {}
        }
    }
}
