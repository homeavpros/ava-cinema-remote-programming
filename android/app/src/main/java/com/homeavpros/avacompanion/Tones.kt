package com.homeavpros.avacompanion

import android.media.AudioManager
import android.media.ToneGenerator
import kotlin.concurrent.thread

object Tones {
    /** "Lost Remote Tone": a loud, bright, continuous series of beeps so the remote can be located. */
    fun locate() {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_ALARM, 100)
            thread(name = "locate-tone") {
                try {
                    repeat(6) { tg.startTone(ToneGenerator.TONE_CDMA_HIGH_L, 350); Thread.sleep(500) }
                    Thread.sleep(300)
                } catch (_: Exception) {}
                try { tg.release() } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    /** "10% Battery tone": a distinct low, descending double-beep chirp, clearly different from locate. */
    fun lowBattery() {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_ALARM, 90)
            thread(name = "battery-tone") {
                try {
                    repeat(3) {
                        tg.startTone(ToneGenerator.TONE_CDMA_LOW_L, 220); Thread.sleep(260)
                        tg.startTone(ToneGenerator.TONE_CDMA_MED_L, 220); Thread.sleep(260)
                        Thread.sleep(360)
                    }
                } catch (_: Exception) {}
                try { tg.release() } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }
}
