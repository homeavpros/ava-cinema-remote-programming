package com.homeavpros.avacompanion

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * "Away from home": while sharing, keep a connection open to the user's own relay
 * (a Cloudflare Worker). When the desktop app connects through the relay, open a
 * matching connection and bridge it to our own local server, so everything (PIN,
 * video, taps) works exactly like on the home network.
 */
object RelayClient {
    private const val PREFS = "companion"
    private val http = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        // Keep the relay legs alive while idle (e.g. an incoming file transfer while not sharing, so
        // no video is flowing) so they aren't dropped mid-transfer.
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    @Volatile private var running = false
    @Volatile private var generation = 0 // each start() gets a new number; older loops stop
    @Volatile private var control: WebSocket? = null
    @Volatile var state = "Off"
        private set

    // For the "Away from home" box: what happened with requests from the relay
    @Volatile var requests = 0
        private set
    @Volatile var lastRequestAt = 0L
        private set
    @Volatile var lastResult = ""
        private set
    private var appCtx: Context? = null

    /** The homeavpros relay is built in; a different one can be saved in the app. */
    const val DEFAULT_RELAY = "https://ava-remote-relay.holy-dawn-5738.workers.dev"

    fun relayUrl(ctx: Context): String? =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("relayUrl", null) ?: DEFAULT_RELAY

    /** Random id for this remote on the relay (made once). */
    fun room(ctx: Context): String {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var r = prefs.getString("relayRoom", null)
        if (r == null) {
            val b = ByteArray(16).also { SecureRandom().nextBytes(it) }
            r = b.joinToString("") { "%02x".format(it) }
            prefs.edit().putString("relayRoom", r).apply()
        }
        return r
    }

    /** Called by a paired computer on the home network. */
    fun setRelayUrl(ctx: Context, url: String) {
        if (!url.startsWith("https://") && !url.startsWith("http://127.0.0.1")) return
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if ((prefs.getString("relayUrl", null) ?: DEFAULT_RELAY) == url) {
            if (!running && AppState.sharing) start(ctx)
            return
        }
        prefs.edit().putString("relayUrl", url).apply()
        // Start using it right away if we're sharing (not only on the next Start)
        if (running) stop()
        if (AppState.sharing) start(ctx)
    }

    /** Go back to the built-in relay. */
    fun clear(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("relayUrl").apply()
        stop()
        if (AppState.sharing) start(ctx)
    }

    private fun base(ctx: Context): String? = relayUrl(ctx)?.trimEnd('/')?.replaceFirst(Regex("^http"), "ws")

    fun start(ctx: Context) {
        if (running) return
        val app = ctx.applicationContext
        appCtx = app
        if (base(app) == null) { state = "Off"; return }
        running = true
        val gen = ++generation
        thread(name = "relay") {
            var delay = 2000L
            while (running && gen == generation) {
                val opened = connectControl(app)
                if (opened) delay = 2000L
                // Wait while connected; reconnect with a growing delay if it drops
                while (running && gen == generation && control != null) {
                    try { control?.send("ping") } catch (_: Exception) {}
                    try { Thread.sleep(30_000) } catch (_: InterruptedException) { break }
                }
                if (!running || gen != generation) break
                try { Thread.sleep(delay) } catch (_: InterruptedException) { break }
                delay = minOf(delay * 2, 60_000L)
            }
        }
    }

    fun stop() {
        running = false
        generation++
        try { control?.close(1000, "stop") } catch (_: Exception) {}
        control = null
        state = "Off"
    }

    private fun connectControl(ctx: Context): Boolean {
        val b = base(ctx) ?: return false
        val room = room(ctx)
        val done = java.util.concurrent.CountDownLatch(1)
        var ok = false
        state = "Connecting"
        val ws = http.newWebSocket(Request.Builder().url("$b/ws?room=$room&role=remote").build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                ok = true
                control = webSocket
                state = "Connected"
                done.countDown()
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text == "pong") return
                try {
                    val msg = JSONObject(text)
                    if (msg.optString("type") == "open") openData(b, room, msg.optString("conn"))
                } catch (_: Exception) {}
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { lost(webSocket) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                state = "Can't reach relay (" + when {
                    response != null -> "the relay answered HTTP ${response.code}; check the address"
                    t is java.net.UnknownHostException -> "address not found; check for typos"
                    t is javax.net.ssl.SSLException -> "secure connection failed: ${t.message}"
                    t is java.net.SocketTimeoutException -> "timed out"
                    else -> t.message ?: t.javaClass.simpleName
                } + ")"
                lost(webSocket)
                done.countDown()
            }
        })
        done.await(20, TimeUnit.SECONDS)
        if (!ok) { try { ws.cancel() } catch (_: Exception) {} }
        return ok
    }

    private fun lost(ws: WebSocket) {
        if (control === ws) {
            control = null
            if (running) state = "Reconnecting"
        }
    }

    /** Bridge one relay connection to our own server on 127.0.0.1. */
    private fun openData(base: String, room: String, conn: String) {
        requests++
        lastRequestAt = System.currentTimeMillis()
        lastResult = "opening"
        if (!Regex("^[A-Za-z0-9]{8,40}$").matches(conn)) { lastResult = "bad request"; return }
        thread(name = "relay-data") {
            val local = try {
                Socket().apply {
                    tcpNoDelay = true
                    receiveBufferSize = 64 * 1024 // so a slow relay pushes back on the video instead of buffering it
                    connect(java.net.InetSocketAddress("127.0.0.1", AppState.TCP_PORT), 3000)
                }
            } catch (e: Exception) {
                lastResult = "couldn't reach own server (${e.message})"
                return@thread
            }
            http.newWebSocket(Request.Builder().url("$base/ws?room=$room&role=data&conn=$conn").build(), object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    lastResult = "OK"
                    thread(name = "relay-up") {
                        val buf = ByteArray(64 * 1024)
                        try {
                            val input = local.getInputStream()
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                if (!webSocket.send(buf.toByteString(0, n))) break
                                // Don't let video pile up waiting to go out: wait for the relay to catch up,
                                // so the remote drops old frames instead of sending them late
                                while (webSocket.queueSize() > 128 * 1024) Thread.sleep(4)
                            }
                        } catch (_: Exception) {}
                        webSocket.close(1000, "done")
                    }
                }
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    try { local.getOutputStream().write(bytes.toByteArray()) } catch (_: Exception) { webSocket.close(1000, "local closed") }
                }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { try { local.close() } catch (_: Exception) {} }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (lastResult != "OK") lastResult = "couldn't open the relay side (${response?.code ?: t.message})"
                    try { local.close() } catch (_: Exception) {}
                }
            })
        }
    }

    /**
     * Make a short code a new computer can type to find this remote on the relay
     * (valid 15 minutes). Runs network I/O: call from a background thread.
     * Returns the code like "K7QM-2XPA", or throws with a readable message.
     */
    fun makeAddCode(ctx: Context): String {
        val url = relayUrl(ctx)?.trimEnd('/') ?: throw IllegalStateException("Save your relay address first.")
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val rnd = SecureRandom()
        val code = (1..8).map { alphabet[rnd.nextInt(alphabet.length)] }.joinToString("")
        val body = JSONObject().put("code", code).put("room", room(ctx)).toString()
            .toRequestBody("application/json".toMediaType())
        http.newCall(Request.Builder().url("$url/pair").post(body).build()).execute().use { r ->
            if (r.code == 404) throw IllegalStateException("Your relay doesn't support codes yet. Update the relay.")
            if (!r.isSuccessful) throw IllegalStateException("The relay answered HTTP ${r.code}.")
        }
        return code.substring(0, 4) + "-" + code.substring(4)
    }

    fun summary(): String {
        if (requests == 0) return "no requests from your computer yet"
        val t = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(lastRequestAt))
        return "$requests request${if (requests == 1) "" else "s"} from your computer, last at $t ($lastResult)"
    }
}
