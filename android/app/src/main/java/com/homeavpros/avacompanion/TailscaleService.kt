package com.homeavpros.avacompanion

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.provider.Settings
import com.homeavpros.ts.tsmobile.Tsmobile
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.concurrent.thread

/**
 * Runs the built-in Tailscale in its own process (":ts" in the manifest), so a
 * problem inside Tailscale can never close the companion app. The app talks to
 * it with intents and reads its status from a file.
 */
class TailscaleService : Service() {

    companion object {
        const val ACTION_LOGIN = "com.homeavpros.avacompanion.TS_LOGIN"
        const val ACTION_LOGOUT = "com.homeavpros.avacompanion.TS_LOGOUT"
        const val STATUS_FILE = "tailscale-status.json"
        const val CRASH_FILE = "tailscale-crash.txt"
    }

    @Volatile private var started = false

    override fun onBind(intent: Intent?): IBinder = Binder()

    override fun onCreate() {
        super.onCreate()
        startTailscale()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startTailscale()
        when (intent?.action) {
            ACTION_LOGIN -> thread { try { Tsmobile.login() } catch (_: Throwable) {} }
            ACTION_LOGOUT -> thread { try { Tsmobile.logout() } catch (_: Throwable) {} }
        }
        return START_NOT_STICKY
    }

    private fun startTailscale() {
        if (started) return
        started = true
        val id = (Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: "remote").take(6)
        // Keep a copy of the last crash report (if any) before it's overwritten
        val crash = filesDir.resolve(CRASH_FILE)
        if (crash.exists() && crash.length() > 0) crash.copyTo(filesDir.resolve("$CRASH_FILE.last"), overwrite = true)
        thread(name = "tailscale") {
            try {
                Tsmobile.setInterfaces(interfacesJson())
                Tsmobile.startInBackground(
                    filesDir.resolve("tailscale").absolutePath, "ava-companion-$id", AppState.TCP_PORT.toLong(),
                    filesDir.resolve(STATUS_FILE).absolutePath, crash.absolutePath
                )
            } catch (e: Throwable) {
                filesDir.resolve(STATUS_FILE).writeText(JSONObject().put("state", "Error").put("error", e.toString()).toString())
            }
            // Android doesn't let Tailscale read the network list itself; refresh it
            while (true) {
                try { Thread.sleep(10_000) } catch (_: InterruptedException) { break }
                try { Tsmobile.setInterfaces(interfacesJson()) } catch (_: Throwable) {}
            }
        }
    }

    override fun onDestroy() {
        try { Tsmobile.stop() } catch (_: Throwable) {}
        super.onDestroy()
        // Nothing else runs in this process
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    private fun interfacesJson(): String {
        val arr = JSONArray()
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                val addrs = JSONArray()
                for (ia in ni.interfaceAddresses) {
                    val host = ia.address?.hostAddress?.substringBefore('%') ?: continue
                    addrs.put("$host/${ia.networkPrefixLength}")
                }
                arr.put(JSONObject()
                    .put("name", ni.name).put("index", ni.index)
                    .put("mtu", try { ni.mtu } catch (_: Exception) { 1500 })
                    .put("up", ni.isUp).put("loopback", ni.isLoopback).put("p2p", ni.isPointToPoint)
                    .put("multicast", ni.supportsMulticast())
                    .put("broadcast", ni.interfaceAddresses.any { it.address is Inet4Address && it.broadcast != null })
                    .put("addrs", addrs))
            }
        } catch (_: Exception) {}
        return arr.toString()
    }
}
