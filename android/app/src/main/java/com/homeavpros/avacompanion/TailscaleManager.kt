package com.homeavpros.avacompanion

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.Color
import android.os.IBinder
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONObject

/**
 * "Away from home": built-in Tailscale. The Tailscale code runs in TailscaleService's
 * own process; this side only starts/stops it and reads its status file, so the
 * screen never waits on Tailscale and can't be closed by it.
 */
object TailscaleManager {
    private const val PREFS = "companion"
    private var bound = false
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {}
        override fun onServiceDisconnected(name: ComponentName?) {
            // The Tailscale process stopped unexpectedly; Android restarts it while we stay bound
        }
    }

    fun isEnabled(ctx: Context) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("tailscale", false)

    fun setEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("tailscale", on).apply()
        if (on) start(ctx) else stop(ctx)
    }

    /** Keep the Tailscale process running (binding keeps it alive with our app). */
    fun start(ctx: Context) {
        if (bound || !isEnabled(ctx)) return
        val app = ctx.applicationContext
        bound = app.bindService(Intent(app, TailscaleService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    fun stop(ctx: Context) {
        val app = ctx.applicationContext
        if (bound) {
            try { app.unbindService(connection) } catch (_: Exception) {}
            bound = false
        }
        app.stopService(Intent(app, TailscaleService::class.java))
        app.filesDir.resolve(TailscaleService.STATUS_FILE).delete()
    }

    /** Latest status from the Tailscale process (cheap file read). */
    fun status(ctx: Context): JSONObject {
        if (!isEnabled(ctx)) return JSONObject().put("state", "Off")
        val f = ctx.filesDir.resolve(TailscaleService.STATUS_FILE)
        return try {
            val js = JSONObject(f.readText())
            if (System.currentTimeMillis() - f.lastModified() > 10_000) {
                JSONObject().put("state", "NotRunning")
            } else js
        } catch (_: Exception) {
            JSONObject().put("state", "Starting")
        }
    }

    /** The last crash report from the Tailscale part, if any. */
    fun crashReport(ctx: Context): String? {
        for (name in listOf(TailscaleService.CRASH_FILE, TailscaleService.CRASH_FILE + ".last")) {
            val f = ctx.filesDir.resolve(name)
            if (f.exists() && f.length() > 0) return f.readText().take(1500)
        }
        return null
    }

    fun clearCrash(ctx: Context) {
        ctx.filesDir.resolve(TailscaleService.CRASH_FILE + ".last").delete()
    }

    fun login(ctx: Context) {
        ctx.startService(Intent(ctx, TailscaleService::class.java).setAction(TailscaleService.ACTION_LOGIN))
    }

    fun logout(ctx: Context) {
        ctx.startService(Intent(ctx, TailscaleService::class.java).setAction(TailscaleService.ACTION_LOGOUT))
    }

    fun qr(text: String, size: Int): Bitmap {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        for (x in 0 until size) for (y in 0 until size) bmp.setPixel(x, y, if (m[x, y]) Color.BLACK else Color.WHITE)
        return bmp
    }
}
