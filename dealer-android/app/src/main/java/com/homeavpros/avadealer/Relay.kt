package com.homeavpros.avadealer

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The dealer app's only path to a remote: the Cloudflare relay (away-from-home path),
 * byte-for-byte the same framed "companion protocol" the browser app speaks.
 *
 * Frames both directions: [type u8][len u32 BE][payload]
 *   type 1 = JSON control, type 2 = video ([flags u8][pts u64 BE][H.264 or JPEG]).
 */
object Relay {
    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        // Keep the relay WebSocket alive while it's idle — e.g. while the file picker is open, or
        // during backpressure on a large send — so it isn't dropped ("connection closed").
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val RAND = Random()
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"

    private fun rand(n: Int): String {
        val sb = StringBuilder(n)
        for (i in 0 until n) sb.append(ALPHABET[RAND.nextInt(ALPHABET.length)])
        return sb.toString()
    }

    private fun wsBase(relayBase: String) = relayBase.replaceFirst(Regex("^http"), "ws")

    fun frame(type: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(5 + payload.size)
        out[0] = type.toByte()
        out[1] = (payload.size ushr 24).toByte()
        out[2] = (payload.size ushr 16).toByte()
        out[3] = (payload.size ushr 8).toByte()
        out[4] = payload.size.toByte()
        System.arraycopy(payload, 0, out, 5, payload.size)
        return out
    }

    private fun u32(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xff) shl 24) or ((b[off + 1].toInt() and 0xff) shl 16) or
        ((b[off + 2].toInt() and 0xff) shl 8) or (b[off + 3].toInt() and 0xff)

    abstract class Handlers {
        open fun onJson(m: JSONObject) {}
        open fun onVideo(payload: ByteArray) {}
        open fun onClose(code: Int) {}
        open fun onError() {}
    }

    class Conn(private val closed: AtomicBoolean) {
        @Volatile var ws: WebSocket? = null
        fun sendJson(o: JSONObject) {
            if (closed.get()) return
            try { ws?.send(frame(1, o.toString().toByteArray(Charsets.UTF_8)).toByteString()) } catch (_: Exception) {}
        }
        /** Send a raw framed message (e.g. type 3 = a file chunk). Returns the socket's queued byte count, or -1 on failure. */
        fun sendBytes(type: Int, payload: ByteArray): Long {
            if (closed.get()) return -1
            return try { val w = ws ?: return -1; if (w.send(frame(type, payload).toByteString())) w.queueSize() else -1 } catch (_: Exception) { -1 }
        }
        /** Bytes currently queued in the socket (for backpressure while sending a file). */
        fun queued(): Long = try { ws?.queueSize() ?: 0L } catch (_: Exception) { 0L }
        fun close() {
            closed.set(true)
            try { ws?.cancel() } catch (_: Exception) {}
        }
    }

    /** Open a viewer connection to [room] and deliver framed messages to [h]. */
    fun open(relayBase: String, room: String, h: Handlers): Conn {
        val closed = AtomicBoolean(false)
        val conn = Conn(closed)
        val url = "${wsBase(relayBase)}/ws?room=$room&role=viewer&conn=${rand(20)}"
        val listener = object : WebSocketListener() {
            private var buf = ByteArray(0)
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (closed.get()) return
                val chunk = bytes.toByteArray()
                buf = if (buf.isEmpty()) chunk else buf + chunk
                while (buf.size >= 5) {
                    val len = u32(buf, 1)
                    if (len < 0 || buf.size < 5 + len) break
                    val type = buf[0].toInt() and 0xff
                    val payload = buf.copyOfRange(5, 5 + len)
                    buf = if (buf.size == 5 + len) ByteArray(0) else buf.copyOfRange(5 + len, buf.size)
                    if (closed.get()) return
                    if (type == 1) {
                        try { h.onJson(JSONObject(String(payload, Charsets.UTF_8))) } catch (_: Exception) {}
                    } else if (type == 2) {
                        try { h.onVideo(payload) } catch (_: Exception) {}
                    }
                }
            }
            override fun onMessage(webSocket: WebSocket, text: String) { /* ignore */ }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (!closed.getAndSet(true)) h.onClose(code)
                try { webSocket.close(1000, null) } catch (_: Exception) {}
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {}
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!closed.getAndSet(true)) h.onError()
            }
        }
        conn.ws = client.newWebSocket(Request.Builder().url(url).build(), listener)
        return conn
    }

    // ---------- pairing: resolve an 8-char control code to a room ----------

    class PairException(msg: String) : RuntimeException(msg)

    fun resolveCode(relayBase: String, rawCode: String): String {
        val code = rawCode.uppercase().replace(Regex("[^A-Z0-9]"), "")
        if (!Regex("^[A-HJ-NP-Z2-9]{8}$").matches(code))
            throw PairException("Enter the 8-character code shown on the remote, like K7QM-2XPA.")
        val req = Request.Builder().url("$relayBase/pair?code=$code").build()
        val r = try { client.newCall(req).execute() } catch (e: Exception) { throw PairException("Couldn't reach the relay.") }
        r.use {
            if (it.code == 404) throw PairException("That code wasn't found or has expired. Make a new one on the remote.")
            if (it.code == 429) throw PairException("Too many tries. Wait a few minutes and try again.")
            val j = try { JSONObject(it.body?.string() ?: "{}") } catch (_: Exception) { JSONObject() }
            val room = j.optString("room")
            if (!it.isSuccessful || room.isEmpty())
                throw PairException("Your relay doesn't support codes yet, or couldn't be reached.")
            return room
        }
    }

    // ---------- probes ----------

    data class Status(val live: Boolean, val sharing: Boolean = false, val appOpen: Boolean = false,
                      val reachable: Boolean = true, val batteryTone: Boolean = true)

    fun online(s: Status?) = s != null && s.live && (s.sharing || s.appOpen)
    fun reachableOnly(s: Status?) = s != null && s.live && !online(s) && s.reachable

    fun probeStatus(relayBase: String, room: String, timeoutMs: Long = 7000): Status {
        val latch = CountDownLatch(1)
        val res = arrayOfNulls<Status>(1)
        val conn = arrayOfNulls<Conn>(1)
        conn[0] = open(relayBase, room, object : Handlers() {
            override fun onJson(m: JSONObject) {
                when (m.optString("type")) {
                    "hello" -> conn[0]?.sendJson(JSONObject().put("type", "info"))
                    "info" -> {
                        res[0] = Status(true, m.optBoolean("sharing", false), m.optBoolean("appOpen", false),
                            m.optBoolean("reachable", true), m.optBoolean("batteryTone", true))
                        latch.countDown()
                    }
                }
            }
            override fun onClose(code: Int) { if (res[0] == null) { res[0] = Status(false); latch.countDown() } }
            override fun onError() { if (res[0] == null) { res[0] = Status(false); latch.countDown() } }
        })
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        conn[0]?.close()
        return res[0] ?: Status(false)
    }

    data class Info(val id: String, val name: String, val displays: JSONArray,
                    val reachable: Boolean, val batteryTone: Boolean)

    fun probeInfo(relayBase: String, room: String, timeoutMs: Long = 12000): Info? {
        val latch = CountDownLatch(1)
        val res = arrayOfNulls<Info>(1)
        val conn = arrayOfNulls<Conn>(1)
        conn[0] = open(relayBase, room, object : Handlers() {
            override fun onJson(m: JSONObject) {
                when (m.optString("type")) {
                    "hello" -> conn[0]?.sendJson(JSONObject().put("type", "info"))
                    "info" -> {
                        res[0] = Info(m.optString("id"), m.optString("name", "AVA Remote"),
                            m.optJSONArray("displays") ?: JSONArray(),
                            m.optBoolean("reachable", true), m.optBoolean("batteryTone", true))
                        latch.countDown()
                    }
                }
            }
            override fun onClose(code: Int) { latch.countDown() }
            override fun onError() { latch.countDown() }
        })
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        conn[0]?.close()
        return res[0]
    }

    // ---------- configure-only actions (display -1) ----------

    /** Send an auth with display -1 carrying [field] (tone/reachable/batteryTone/dealer); throws on failure. */
    private fun sendConfig(ctx: Context, relayBase: String, room: String, field: JSONObject, timeoutMs: Long = 12000) {
        val latch = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        val err = arrayOfNulls<String>(1)
        val conn = arrayOfNulls<Conn>(1)
        val token = Store.getToken(ctx, room)
        conn[0] = open(relayBase, room, object : Handlers() {
            override fun onJson(m: JSONObject) {
                when (m.optString("type")) {
                    "hello" -> {
                        val a = JSONObject().put("type", "auth").put("token", token).put("display", -1)
                        val keys = field.keys()
                        while (keys.hasNext()) { val k = keys.next(); a.put(k, field.get(k)) }
                        conn[0]?.sendJson(a)
                    }
                    "token" -> Store.setToken(ctx, room, m.optString("token"))
                    "configured", "toned" -> { ok.set(true); latch.countDown() }
                    "authfail" -> { err[0] = "Not paired yet. Open this remote once and enter its PIN, then try again."; latch.countDown() }
                }
            }
            override fun onClose(code: Int) { if (!ok.get() && err[0] == null) { err[0] = "The remote isn't online."; latch.countDown() } }
            override fun onError() { if (!ok.get() && err[0] == null) { err[0] = "Couldn't reach the relay."; latch.countDown() } }
        })
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        conn[0]?.close()
        if (!ok.get()) throw RuntimeException(err[0] ?: "The remote didn't respond.")
    }

    fun sendTone(ctx: Context, relayBase: String, room: String) =
        sendConfig(ctx, relayBase, room, JSONObject().put("tone", true))

    fun sendReachable(ctx: Context, relayBase: String, room: String, on: Boolean) {
        sendConfig(ctx, relayBase, room, JSONObject().put("reachable", on))
        Store.setFlag(ctx, room, "reachable", on)
    }

    fun sendBatteryTone(ctx: Context, relayBase: String, room: String, on: Boolean) {
        sendConfig(ctx, relayBase, room, JSONObject().put("batteryTone", on))
        Store.setFlag(ctx, room, "batteryTone", on)
    }

    fun sendDealer(ctx: Context, relayBase: String, room: String) =
        sendConfig(ctx, relayBase, room, JSONObject().put("dealer", Store.dealerJson(ctx)))

    // ---------- dealer sync (share the remote list + dealer info across the dealer's apps) ----------

    private fun buildSyncPush(ctx: Context): JSONObject {
        val all = Store.loadRemotes(ctx)
        val out = JSONObject()
        for (room in all.keys()) {
            val r = all.optJSONObject(room) ?: continue
            out.put(room, JSONObject()
                .put("room", room)
                .put("id", r.optString("id"))
                .put("name", r.optString("name"))
                .put("displays", r.optJSONArray("displays") ?: JSONArray())
                .put("token", r.optString("token"))
                .put("reachable", r.optBoolean("reachable", true))
                .put("batteryTone", r.optBoolean("batteryTone", true))
                .put("updatedAt", r.optLong("updatedAt", System.currentTimeMillis()))
                .put("deleted", r.optBoolean("deleted", false)))
        }
        return out
    }

    private fun applyMerged(ctx: Context, resp: JSONObject) {
        val remotes = resp.optJSONObject("remotes") ?: return
        val local = Store.loadRemotes(ctx)
        val keys = remotes.keys()
        while (keys.hasNext()) {
            val room = keys.next()
            val e = remotes.optJSONObject(room) ?: continue
            if (e.optBoolean("deleted", false)) {
                local.remove(room)
            } else {
                local.put(room, JSONObject()
                    .put("room", room)
                    .put("id", e.optString("id"))
                    .put("name", e.optString("name", "AVA Remote"))
                    .put("displays", Store.normDisplays(e.optJSONArray("displays")))
                    .put("token", e.optString("token"))
                    .put("reachable", e.optBoolean("reachable", true))
                    .put("batteryTone", e.optBoolean("batteryTone", true))
                    .put("updatedAt", e.optLong("updatedAt", System.currentTimeMillis())))
            }
        }
        Store.putRemotesMap(ctx, local)
        val dealer = resp.optJSONObject("dealer")
        if (dealer != null && dealer.optLong("updatedAt", 0) > Store.dealerUpdatedAt(ctx)) {
            Store.setDealerFromSync(ctx, dealer.optString("name"), dealer.optString("phone"), dealer.optString("email"),
                dealer.optString("website"), dealer.optString("logo"), dealer.optLong("updatedAt", System.currentTimeMillis()))
        }
    }

    /** Push local state (or just pull when [remotes] is empty). Returns true on success. */
    private fun syncCall(ctx: Context, relayBase: String, remotes: JSONObject): Boolean {
        val code = Store.syncCode(ctx)
        if (code.isEmpty()) return false
        val body = JSONObject().put("code", code).put("remotes", remotes)
        if (Store.hasDealer(ctx)) body.put("dealer", Store.dealerJson(ctx))
        val req = Request.Builder().url("$relayBase/sync")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        return try {
            client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return false
                val resp = JSONObject(r.body?.string() ?: "{}")
                applyMerged(ctx, resp)
                true
            }
        } catch (_: Exception) { false }
    }

    fun syncPush(ctx: Context, relayBase: String): Boolean = syncCall(ctx, relayBase, buildSyncPush(ctx))
    fun syncPull(ctx: Context, relayBase: String): Boolean = syncCall(ctx, relayBase, JSONObject())

    /** Push in the background, ignoring the result (used after local changes). */
    fun syncPushAsync(ctx: Context, relayBase: String) {
        if (!Store.isLinked(ctx)) return
        Thread { try { syncPush(ctx, relayBase) } catch (_: Exception) {} }.start()
    }
}
