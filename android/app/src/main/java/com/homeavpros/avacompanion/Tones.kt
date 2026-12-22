package com.homeavpros.avacompanion

import android.media.AudioManager
import android.media.ToneGenerator
import kotlin.concurrent.thread

/** A loud, short series of beeps on the alarm stream, so the remote can be located. */
object Tones {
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
}
