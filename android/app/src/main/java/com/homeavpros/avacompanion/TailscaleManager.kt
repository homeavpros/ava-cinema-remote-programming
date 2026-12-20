package com.homeavpros.avacompanion

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.provider.Settings
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.homeavpros.ts.tsmobile.Tsmobile
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.concurrent.thread

/**
 * Built-in Tailscale ("Away from home"): lets the desktop app reach this remote
 * from anywhere, without installing the Tailscale app.
 */
object TailscaleManager {
    private const val PREFS = "companion"

    @Volatile var started = false
        private set
    @Volatile var lastStatus: JSONObject = JSONObject().put("state", "Stopped")
        private set
    @Volatile var error: String? = null

    fun isEnabled(ctx: Context) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("tailscale", false)

    fun setEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("tailscale", on).apply()
        if (on) start(ctx) else stop()
    }

    /** Start if switched on (safe to call often). */
    fun start(ctx: Context) {
        if (started || !isEnabled(ctx)) return
        started = true
        error = null
        val app = ctx.applicationContext
        thread(name = "tailscale-start") {
            try {
                Tsmobile.setInterfaces(interfacesJson())
                val id = (Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID) ?: "remote").take(6)
                Tsmobile.start(app.filesDir.resolve("tailscale").absolutePath, "ava-companion-$id", AppState.TCP_PORT.toLong())
            } catch (e: Throwable) {
                error = e.message ?: e.toString()
                started = false
            }
        }
        // Keep the network list fresh (Android doesn't let Tailscale read it itself)
        thread(name = "tailscale-ifaces") {
            while (started) {
                try { Tsmobile.setInterfaces(interfacesJson()) } catch (_: Throwable) {}
                try { Thread.sleep(10_000) } catch (_: InterruptedException) { break }
            }
        }
    }

    fun stop() {
        if (!started) return
        started = false
        thread { try { Tsmobile.stop() } catch (_: Throwable) {} }
        lastStatus = JSONObject().put("state", "Stopped")
    }

    fun refresh(): JSONObject {
        if (started) {
            try { lastStatus = JSONObject(Tsmobile.status()) } catch (_: Throwable) {}
        }
        return lastStatus
    }

    fun login() = thread { try { Tsmobile.login() } catch (_: Throwable) {} }
    fun logout() = thread { try { Tsmobile.logout() } catch (_: Throwable) {} }

    fun qr(text: String, size: Int): Bitmap {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        for (x in 0 until size) for (y in 0 until size) bmp.setPixel(x, y, if (m[x, y]) Color.BLACK else Color.WHITE)
        return bmp
    }

    private fun interfacesJson(): String {
        val arr = JSONArray()
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                val addrs = JSONArray()
                for (ia in ni.interfaceAddresses) {
                    val a = ia.address ?: continue
                    val host = a.hostAddress?.substringBefore('%') ?: continue
                    addrs.put("$host/${ia.networkPrefixLength}")
                }
                arr.put(JSONObject()
                    .put("name", ni.name).put("index", ni.index).put("mtu", try { ni.mtu } catch (_: Exception) { 1500 })
                    .put("up", ni.isUp).put("loopback", ni.isLoopback).put("p2p", ni.isPointToPoint)
                    .put("multicast", ni.supportsMulticast())
                    .put("broadcast", ni.interfaceAddresses.any { it.address is Inet4Address && it.broadcast != null })
                    .put("addrs", addrs))
            }
        } catch (_: Exception) {}
        return arr.toString()
    }
}
