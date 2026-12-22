package com.homeavpros.avacompanion

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.net.Uri
import android.provider.Settings
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

object Tones {
    private val alarmAttrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    /** "Lost Remote Tone": a loud two-tone warble (bundled) so the remote can be found. */
    fun locate(ctx: Context) = play(ctx, R.raw.lost_remote_tone, highFallback = true)

    /** "10% Battery tone": short descending chirps (bundled) — clearly different from the locate tone. */
    fun lowBattery(ctx: Context) = play(ctx, R.raw.battery_tone, highFallback = false)

    private fun play(ctx: Context, resId: Int, highFallback: Boolean) {
        val app = ctx.applicationContext
        thread(name = "tone") {
            val restore = raiseAlarmVolume(app)
            try {
                // Play our own sound first — it doesn't depend on the device having a ringtone set.
                if (playRes(app, resId)) return@thread
                val type = if (highFallback) RingtoneManager.TYPE_ALARM else RingtoneManager.TYPE_NOTIFICATION
                if (playRingtone(app, firstUri(type, RingtoneManager.TYPE_RINGTONE), 4000)) return@thread
                beepFallback(highFallback)
            } finally { restore() }
        }
    }

    /** Plays a bundled raw sound on the alarm stream, blocking until it finishes. */
    private fun playRes(ctx: Context, resId: Int): Boolean {
        var mp: MediaPlayer? = null
        return try {
            val p = MediaPlayer(); mp = p
            p.setAudioAttributes(alarmAttrs)
            ctx.resources.openRawResourceFd(resId).use { afd ->
                p.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            }
            val done = CountDownLatch(1)
            p.setOnCompletionListener { done.countDown() }
            p.setOnErrorListener { _, _, _ -> done.countDown(); true }
            p.prepare()
            p.start()
            done.await(15, TimeUnit.SECONDS)
            true
        } catch (_: Exception) {
            false
        } finally {
            try { mp?.stop() } catch (_: Exception) {}
            try { mp?.release() } catch (_: Exception) {}
        }
    }

    private fun firstUri(vararg types: Int): Uri? {
        for (t in types) RingtoneManager.getDefaultUri(t)?.let { return it }
        return Settings.System.DEFAULT_ALARM_ALERT_URI
    }

    private fun playRingtone(ctx: Context, uri: Uri?, durationMs: Long): Boolean {
        if (uri == null) return false
        return try {
            val r = RingtoneManager.getRingtone(ctx, uri) ?: return false
            r.audioAttributes = alarmAttrs
            r.play()
            Thread.sleep(durationMs)
            try { r.stop() } catch (_: Exception) {}
            true
        } catch (_: Exception) { false }
    }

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
