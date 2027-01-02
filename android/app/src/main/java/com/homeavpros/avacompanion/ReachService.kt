package com.homeavpros.avacompanion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Keeps the remote reachable for support when nobody has started sharing: it holds the relay
 * connection open and answers a minimal version of the companion protocol — enough to show the
 * remote as online, play a locate tone, and accept settings. It does NOT serve the screen
 * (that needs the user to tap Start, because Android requires consent for screen capture).
 */
class ReachService : Service() {

    companion object {
        @Volatile var instance: ReachService? = null
        // Held off while the user is starting a share, so we don't grab the port back mid-handoff
        @Volatile var suspended = false

        /** Start reachability if the setting is on and we're not already sharing. */
        fun ensure(ctx: Context) {
            if (suspended || !AppState.alwaysReachable(ctx) || AppState.sharing) return
            if (instance != null) return
            try {
                val i = Intent(ctx, ReachService::class.java)
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
            } catch (_: Exception) {}
        }

        /** Stop reachability now (synchronously releasing the port), e.g. before sharing starts. */
        fun stopNow() { suspended = true; try { instance?.shutdown() } catch (_: Exception) {} }

        /** Allow reachability to come back (e.g. after sharing stops or Start was cancelled). */
        fun resume(ctx: Context) { suspended = false; ensure(ctx) }
    }

    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (suspended || AppState.sharing || !AppState.alwaysReachable(this)) { safeStop(); return START_NOT_STICKY }
        if (running) return START_STICKY
        instance = this
        running = true
        // A foreground service MUST post its notification promptly or the OS kills the process.
        // If posting the typed notification fails on this OS, stop cleanly instead of crashing.
        try { startForegroundNotice() }
        catch (_: Exception) { running = false; if (instance === this) instance = null; safeStop(); return START_NOT_STICKY }
        startServer()
        try { RelayClient.start(this) } catch (_: Exception) {}
        try { BatteryGuard.start(this) } catch (_: Exception) {} // keep the low-battery poll armed while reachable
        return START_STICKY
    }

    private fun safeStop() {
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        try { stopSelf() } catch (_: Exception) {}
    }

    private fun startForegroundNotice() {
        val mgr = getSystemService(NotificationManager::class.java)
        val chan = NotificationChannel("reach", "Reachable for support", NotificationManager.IMPORTANCE_MIN)
        chan.setShowBadge(false)
        mgr.createNotificationChannel(chan)
        val n: Notification = Notification.Builder(this, "reach")
            .setContentTitle("AVA Remote Companion")
            .setContentText("Reachable for support")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
        when {
            Build.VERSION.SDK_INT >= 34 -> startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            Build.VERSION.SDK_INT >= 29 -> startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else -> startForeground(2, n)
        }
    }

    private fun startServer() {
        val ss = try {
            ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(AppState.TCP_PORT)) }
        } catch (_: Exception) { return }
        serverSocket = ss
        thread(name = "reach-server") {
            while (running) {
                val socket = try { ss.accept() } catch (_: Exception) { break }
                thread(name = "reach-client") { handle(socket) }
            }
        }
    }

    private fun deviceName(): String {
        AppState.remoteName(this)?.let { return it }
        val name = Settings.Global.getString(contentResolver, "device_name")
        return if (!name.isNullOrBlank()) name else "${Build.MANUFACTURER} ${Build.MODEL}".trim()
    }

    private fun send(out: DataOutputStream, obj: JSONObject) {
        val b = obj.toString().toByteArray()
        synchronized(out) { out.writeByte(1); out.writeInt(b.size); out.write(b); out.flush() }
    }

    private fun handle(socket: Socket) {
        var authed = false
        var fileRx: FileReceiver? = null
        try {
            socket.tcpNoDelay = true
            val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
            val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 64 * 1024))
            send(out, JSONObject().put("type", "hello").put("name", deviceName()).put("needAuth", true))
            while (running && !socket.isClosed) {
                val type = input.readUnsignedByte()
                val len = input.readInt()
                if (len < 0 || len > 1_000_000) break
                val payload = ByteArray(len); input.readFully(payload)
                if (type == 3) { if (authed) fileRx?.chunk(payload); continue }
                if (type != 1) continue
                val msg = JSONObject(String(payload))
                when (msg.optString("type")) {
                    "file-begin" -> { if (authed) { fileRx = FileReceiver(this).also { it.begin(msg) } }; continue }
                    "file-end" -> { if (authed) { fileRx?.end { reply -> send(out, reply) }; fileRx = null }; continue }
                    "file-cancel" -> { if (authed) { fileRx?.cancel(); fileRx = null }; continue }
                }
                when (msg.optString("type")) {
                    "info" -> {
                        val id = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown"
                        send(out, JSONObject().put("type", "info").put("id", id).put("name", deviceName())
                            .put("displays", org.json.JSONArray().put(JSONObject().put("id", 0)))
                            .put("room", RelayClient.room(this))
                            .put("reachable", AppState.alwaysReachable(this))
                            .put("batteryTone", AppState.batteryTone(this))
                            .put("sharing", AppState.sharing)
                            .put("appOpen", AppState.appOpen))
                    }
                    "auth" -> {
                        val token = msg.optString("token")
                        val pin = msg.optString("pin")
                        val ok = AppState.isTrusted(this, token) || (pin.isNotEmpty() && pin == AppState.pin(this))
                        if (!ok) { send(out, JSONObject().put("type", "authfail").put("reason", if (pin.isEmpty()) "pin" else "wrong-pin")); continue }
                        authed = true
                        var newToken: String? = null
                        if (pin.isNotEmpty() && pin == AppState.pin(this) && !AppState.isTrusted(this, token)) newToken = AppState.trustNewComputer(this)
                        val relay = msg.optString("relay")
                        if (relay.isNotEmpty()) RelayClient.setRelayUrl(this, relay)
                        // Turn the "10% Battery tone" on/off from the computer
                        if (msg.has("batteryTone")) {
                            AppState.setBatteryTone(this, msg.optBoolean("batteryTone", true))
                            if (AppState.batteryTone(this)) BatteryGuard.start(this) else BatteryGuard.cancel(this)
                        }
                        // Save the dealer's contact info to show on the main page
                        msg.optJSONObject("dealer")?.let {
                            AppState.setDealer(this, it.optString("name"), it.optString("phone"), it.optString("email"), it.optString("website"), it.optString("logo"))
                        }
                        // Turn reachability on/off from the computer
                        if (msg.has("reachable")) {
                            val on = msg.optBoolean("reachable", true)
                            AppState.setAlwaysReachable(this, on)
                            if (!on) { if (newToken != null) send(out, JSONObject().put("type", "token").put("token", newToken)); send(out, JSONObject().put("type", "configured")); shutdown(); return }
                        }
                        if (msg.optBoolean("tone")) {
                            Tones.locate(this)
                            if (newToken != null) send(out, JSONObject().put("type", "token").put("token", newToken))
                            send(out, JSONObject().put("type", "toned"))
                            break
                        }
                        if (msg.optInt("display", 0) == -1) {
                            if (newToken != null) send(out, JSONObject().put("type", "token").put("token", newToken))
                            send(out, JSONObject().put("type", "configured"))
                            break
                        }
                        // Can't serve the screen without sharing (Android requires on-device consent),
                        // but the dealer can still push a file. Tell the viewer it's file-only and keep
                        // the connection open so file-begin / chunks / file-end can arrive.
                        if (newToken != null) send(out, JSONObject().put("type", "token").put("token", newToken))
                        send(out, JSONObject().put("type", "ready").put("name", deviceName()).put("width", 0).put("height", 0).put("fileOnly", true))
                        send(out, JSONObject().put("type", "notice").put("text", "Screen sharing is off on this remote — you can still send it a file. To view the screen, open the AVA Remote Companion app on the remote and tap Start."))
                        // no break: stay connected for file transfer
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            fileRx?.cancel()
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun shutdown() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        try { RelayClient.stop() } catch (_: Exception) {}
        if (instance === this) instance = null
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        try { stopSelf() } catch (_: Exception) {}
    }

    override fun onDestroy() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        if (instance === this) instance = null
        super.onDestroy()
    }
}
