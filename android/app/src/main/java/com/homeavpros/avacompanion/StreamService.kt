package com.homeavpros.avacompanion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioManager
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.ToneGenerator
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Captures the remote's main screen, encodes it as H.264 and streams it to a
 * paired computer over the local network. Also announces itself with a UDP
 * broadcast so the computer can find it without an IP address.
 *
 * Frames on the TCP connection, both directions: [type u8][length u32][payload]
 *   type 1 = JSON message, type 2 = video packet ([flags u8][pts u64][H.264 data])
 */
class StreamService : Service() {

    companion object {
        private const val TAG = "AvaCompanion"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "com.homeavpros.avacompanion.STOP"
        private const val CHANNEL = "sharing"
        private const val MAX_SIZE = 1280
        private const val LAN_BITRATE = 4_000_000
        private const val RELAY_BITRATE = 2_000_000
        private const val MIN_BITRATE = 400_000
    }

    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var encoder: MediaCodec? = null
    private var serverSocket: ServerSocket? = null
    private var beaconSocket: DatagramSocket? = null
    @Volatile private var client: Socket? = null
    @Volatile private var clientOut: DataOutputStream? = null
    @Volatile private var running = false
    @Volatile private var configPacket: ByteArray? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var videoWidth = 0
    private var videoHeight = 0
    private var screenWidth = 0
    private var screenHeight = 0
    @Volatile private var lastRejectNotice = 0L
    @Volatile private var pinFailures = 0
    @Volatile private var pinLockedUntil = 0L
    // Incoming file transfer (dealer -> remote), one at a time per connection
    private var xferStream: java.io.OutputStream? = null
    private var xferPart: File? = null
    private var xferName = ""
    private var xferMime = ""
    private var xferSize = 0L
    private var xferRecv = 0L

    // Low lag: video waits in a short queue. When the connection can't keep up, old frames
    // are dropped (never piled up), a fresh key frame is requested and the bitrate is lowered;
    // it climbs back up while the connection keeps up.
    private val videoQueue = java.util.concurrent.LinkedBlockingDeque<ByteArray>()
    private val queuedBytes = java.util.concurrent.atomic.AtomicLong(0)
    @Volatile private var waitForKey = true
    @Volatile private var bitrate = LAN_BITRATE
    @Volatile private var maxBitrate = LAN_BITRATE
    @Volatile private var lastDropAt = 0L
    @Volatile private var lastRaiseAt = 0L
    @Volatile private var lastKeyRequest = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY

        // Android 14+ requires the foreground service to be running before the projection starts
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, notification)
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION") intent?.getParcelableExtra(EXTRA_DATA)
        }
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val proj = mpm.getMediaProjection(resultCode, data) ?: throw IllegalStateException("Screen sharing was not allowed")
            projection = proj
            proj.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { main.post { stopSelf() } }
            }, main)
            running = true
            AppState.sharing = true
            AppState.lastError = null
            keepAwake()
            RelayClient.start(this) // "away from home", if a relay is set
            startEncoder(proj)
            startServer()
            startBeacon()
        } catch (e: Exception) {
            Log.e(TAG, "Couldn't start sharing", e)
            AppState.lastError = e.message ?: e.toString()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    // ---------- screen capture + encoding ----------

    private fun startEncoder(proj: MediaProjection) {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION") display.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels

        val scale = minOf(1.0, MAX_SIZE.toDouble() / max(screenWidth, screenHeight))
        videoWidth = ((screenWidth * scale) / 8).roundToInt() * 8
        videoHeight = ((screenHeight * scale) / 8).roundToInt() * 8

        fun baseFormat() = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, videoWidth, videoHeight).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, 60)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10)
            // Keep sending frames when the screen isn't changing, so a new viewer gets a picture
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
        }
        val lowLatency = baseFormat().apply {
            setInteger(MediaFormat.KEY_PRIORITY, 0) // real time
            if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LATENCY, 1)
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel41)
        }
        var codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            codec.configure(lowLatency, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            Log.w(TAG, "Encoder refused low-latency settings, using basic ones", e)
            try { codec.release() } catch (_: Exception) {}
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.configure(baseFormat(), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        val surface = codec.createInputSurface()
        codec.start()
        encoder = codec

        virtualDisplay = proj.createVirtualDisplay(
            "ava-companion", videoWidth, videoHeight, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null
        )

        startSender()
        thread(name = "encoder") {
            val info = MediaCodec.BufferInfo()
            while (running) {
                val index = try { codec.dequeueOutputBuffer(info, 100_000) } catch (e: Exception) { break }
                if (index < 0) continue
                val buffer = codec.getOutputBuffer(index)
                if (buffer != null && info.size > 0) {
                    val bytes = ByteArray(info.size)
                    buffer.position(info.offset)
                    buffer.get(bytes, 0, info.size)
                    val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    val isKey = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                    if (isConfig) configPacket = bytes
                    sendVideo(isConfig, isKey, if (isConfig) 0 else info.presentationTimeUs, bytes)
                }
                try { codec.releaseOutputBuffer(index, false) } catch (e: Exception) { break }
            }
        }
    }

    private fun requestKeyFrame() {
        try {
            encoder?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (_: Exception) {}
    }

    // ---------- network ----------

    private fun startServer() {
        // The reachable background service may be releasing this port as we start; retry briefly.
        var ss: ServerSocket? = null
        for (attempt in 0 until 15) {
            try {
                val s = ServerSocket()
                s.reuseAddress = true
                s.bind(InetSocketAddress(AppState.TCP_PORT))
                ss = s
                break
            } catch (e: Exception) {
                if (attempt == 14) throw e
                try { Thread.sleep(100) } catch (_: InterruptedException) {}
            }
        }
        val server = ss!!
        serverSocket = server
        thread(name = "server") {
            while (running) {
                val socket = try { server.accept() } catch (e: Exception) { break }
                thread(name = "client") { handleClient(socket) }
            }
        }
    }

    private fun writeFrame(out: DataOutputStream, type: Int, payload: ByteArray) {
        synchronized(out) {
            out.writeByte(type)
            out.writeInt(payload.size)
            out.write(payload)
            out.flush()
        }
    }

    private fun sendJson(out: DataOutputStream, obj: JSONObject) = writeFrame(out, 1, obj.toString().toByteArray())

    private fun handleClient(socket: Socket) {
        socket.tcpNoDelay = true
        // A small send buffer keeps old video from hiding in the network stack
        try { socket.sendBufferSize = 64 * 1024 } catch (_: Exception) {}
        val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
        val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 64 * 1024))
        var authed = false
        try {
            socket.soTimeout = 30_000
            sendJson(out, JSONObject().put("type", "hello").put("name", deviceName()).put("needAuth", true))
            while (running) {
                val type = input.readUnsignedByte()
                val len = input.readInt()
                if (len < 0 || len > 1_000_000) break
                val payload = ByteArray(len)
                input.readFully(payload)
                if (type == 3) {
                    // A chunk of an incoming file (only once authed and a transfer is open)
                    if (authed) { try { xferStream?.write(payload); xferRecv += payload.size } catch (_: Exception) {} }
                    continue
                }
                if (type != 1) continue
                val msg = JSONObject(String(payload))
                if (!authed && msg.optString("type") == "info") {
                    // Lets a computer that connects by address see who we are
                    val id = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown"
                    sendJson(out, JSONObject().put("type", "info").put("id", id).put("name", deviceName())
                        .put("displays", try { displaysJson() } catch (_: Exception) { org.json.JSONArray() })
                        .put("room", RelayClient.room(this))
                        .put("reachable", AppState.alwaysReachable(this))
                        .put("batteryTone", AppState.batteryTone(this))
                        .put("sharing", AppState.sharing)
                        .put("appOpen", AppState.appOpen))
                    continue
                }
                if (!authed) {
                    if (msg.optString("type") != "auth") continue
                    val token = msg.optString("token")
                    val pin = msg.optString("pin")
                    var newToken: String? = null
                    val lockedOut = System.currentTimeMillis() < pinLockedUntil
                    authed = when {
                        AppState.isTrusted(this, token) -> true
                        lockedOut -> false
                        pin.isNotEmpty() && pin == AppState.pin(this) -> { pinFailures = 0; newToken = AppState.trustNewComputer(this); true }
                        else -> false
                    }
                    if (!authed && pin.isNotEmpty() && !lockedOut) {
                        // 5 wrong PINs locks pairing for 5 minutes
                        pinFailures++
                        if (pinFailures >= 5) { pinFailures = 0; pinLockedUntil = System.currentTimeMillis() + 5 * 60_000 }
                    }
                    if (!authed) {
                        sendJson(out, JSONObject().put("type", "authfail")
                            .put("reason", if (pin.isEmpty()) "pin" else "wrong-pin"))
                        continue
                    }
                    // A paired computer can pass along its relay address with any connection
                    val relay = msg.optString("relay")
                    if (relay.isNotEmpty()) RelayClient.setRelayUrl(this, relay)
                    // A paired computer can turn "always reachable" on or off from afar
                    if (msg.has("reachable")) AppState.setAlwaysReachable(this, msg.optBoolean("reachable", true))
                    // ...and the "10% Battery tone" on or off
                    if (msg.has("batteryTone")) {
                        AppState.setBatteryTone(this, msg.optBoolean("batteryTone", true))
                        if (AppState.batteryTone(this)) BatteryGuard.start(this) else BatteryGuard.cancel(this)
                    }
                    // ...and the dealer's contact info to show on the main page
                    msg.optJSONObject("dealer")?.let {
                        AppState.setDealer(this, it.optString("name"), it.optString("phone"), it.optString("email"), it.optString("website"), it.optString("logo"))
                    }
                    val display = msg.optInt("display", 0)
                    if (msg.optBoolean("tone")) {
                        // Play a short locate beep so the dealer can find this remote
                        playLocateTone()
                        if (newToken != null) sendJson(out, JSONObject().put("type", "token").put("token", newToken))
                        sendJson(out, JSONObject().put("type", "toned"))
                        return
                    }
                    if (display == -1) {
                        // Background setup only (no screen), e.g. giving us the relay address
                        if (newToken != null) sendJson(out, JSONObject().put("type", "token").put("token", newToken))
                        sendJson(out, JSONObject().put("type", "configured"))
                        return
                    }
                    if (display != 0) {
                        if (newToken != null) sendJson(out, JSONObject().put("type", "token").put("token", newToken))
                        socket.soTimeout = 0
                        serveOtherDisplay(socket, input, out, display)
                        return
                    }
                    // Only one computer at a time: the newest one takes over
                    try { client?.close() } catch (_: Exception) {}
                    resetVideoFor(socket.inetAddress.isLoopbackAddress)
                    client = socket
                    clientOut = out
                    socket.soTimeout = 0
                    AppState.connectedComputer = socket.inetAddress.hostAddress
                    AppState.updateKeyboard(this)
                    val ok = JSONObject().put("type", "ready").put("name", deviceName())
                        .put("width", videoWidth).put("height", videoHeight)
                    if (newToken != null) ok.put("token", newToken)
                    sendJson(out, ok)
                    configPacket?.let { sendVideoTo(out, true, false, 0, it) }
                    requestKeyFrame()
                    continue
                }
                // Commands from the computer
                when (msg.optString("type")) {
                    "setRelay" -> { RelayClient.setRelayUrl(this, msg.optString("url")); continue }
                    "file-begin" -> { beginFileReceive(msg); continue }
                    "file-end" -> { endFileReceive(out); continue }
                    "file-cancel" -> { cancelFileReceive(); continue }
                    "pull-ls" -> { sendPullList(out, msg.optString("path")); continue }
                    "pull-get" -> { sendPullFile(out, msg.optString("path")); continue }
                    "reset" -> requestKeyFrame()
                    else -> main.post { ControlService.instance?.handle(msg, videoWidth, videoHeight, screenWidth, screenHeight) ?: Unit }
                }
                if (msg.optString("type") == "key" && msg.optInt("keycode") == 224) refreshWake()
            }
        } catch (_: Exception) {
        } finally {
            cancelFileReceive()
            if (client === socket) {
                client = null
                clientOut = null
                AppState.connectedComputer = null
                AppState.updateKeyboard(this)
            }
            try { socket.close() } catch (_: Exception) {}
        }
    }

    // ---------- File transfer ----------

    /** The app-owned folder that holds transferred files (no storage permission needed). */
    private fun transfersDir(): File = File(getExternalFilesDir(null), "Transfers").apply { mkdirs() }

    private fun safeName(raw: String): String {
        val n = raw.substringAfterLast('/').substringAfterLast('\\').trim()
        val cleaned = n.replace(Regex("[^A-Za-z0-9 ._()\\-]"), "_").take(120)
        return if (cleaned.isEmpty()) "file" else cleaned
    }

    private fun beginFileReceive(msg: JSONObject) {
        cancelFileReceive()
        try {
            xferName = safeName(msg.optString("name", "file"))
            xferMime = msg.optString("mime", "application/octet-stream")
            xferSize = msg.optLong("size", 0)
            xferRecv = 0
            xferPart = File(transfersDir(), "$xferName.part")
            xferStream = BufferedOutputStream(FileOutputStream(xferPart))
        } catch (_: Exception) { cancelFileReceive() }
    }

    private fun cancelFileReceive() {
        try { xferStream?.close() } catch (_: Exception) {}
        try { xferPart?.takeIf { it.name.endsWith(".part") }?.delete() } catch (_: Exception) {}
        xferStream = null; xferPart = null; xferName = ""; xferMime = ""; xferSize = 0; xferRecv = 0
    }

    private fun endFileReceive(out: DataOutputStream) {
        val part = xferPart
        val name = xferName
        val mime = xferMime
        try { xferStream?.flush(); xferStream?.close() } catch (_: Exception) {}
        xferStream = null
        if (part == null || !part.exists()) { cancelFileReceive(); try { sendJson(out, JSONObject().put("type", "file-err").put("name", name)) } catch (_: Exception) {}; return }
        var dest = File(transfersDir(), name)
        if (dest.exists()) {
            val dot = name.lastIndexOf('.')
            val base = if (dot > 0) name.substring(0, dot) else name
            val ext = if (dot > 0) name.substring(dot) else ""
            var i = 1
            while (dest.exists() && i < 1000) { dest = File(transfersDir(), "$base ($i)$ext"); i++ }
        }
        val ok = part.renameTo(dest)
        xferPart = null; xferName = ""; xferMime = ""; xferSize = 0; xferRecv = 0
        if (ok) {
            try { notifyFileReceived(dest, mime) } catch (_: Exception) {}
            try { sendJson(out, JSONObject().put("type", "file-ok").put("name", dest.name).put("size", dest.length())) } catch (_: Exception) {}
        } else {
            try { part.delete() } catch (_: Exception) {}
            try { sendJson(out, JSONObject().put("type", "file-err").put("name", name)) } catch (_: Exception) {}
        }
    }

    private fun notifyFileReceived(file: File, mime: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel("files", "File transfers", NotificationManager.IMPORTANCE_DEFAULT))
        }
        val rel = file.relativeTo(getExternalFilesDir(null)!!).path.replace('\\', '/')
        val uri = Uri.parse("content://$packageName.files/$rel")
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, if (mime.isBlank()) "application/octet-stream" else mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        val pi = PendingIntent.getActivity(this, file.hashCode(), view, flags)
        val n = Notification.Builder(this, "files")
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("File received")
            .setContentText(file.name)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        nm.notify(("file" + file.name).hashCode(), n)
    }

    /** List files under the app's Transfers/files area for the dealer to pull. */
    private fun sendPullList(out: DataOutputStream, path: String) {
        try {
            val root = getExternalFilesDir(null) ?: return
            val target = resolveUnderRoot(root, path) ?: root
            val entries = org.json.JSONArray()
            target.listFiles()?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))?.forEach { f ->
                entries.put(JSONObject().put("name", f.name).put("dir", f.isDirectory).put("size", if (f.isFile) f.length() else 0))
            }
            val rel = target.relativeTo(root).path.replace('\\', '/')
            sendJson(out, JSONObject().put("type", "pull-ls-res").put("path", rel).put("entries", entries))
        } catch (_: Exception) {
            try { sendJson(out, JSONObject().put("type", "pull-ls-res").put("path", "").put("entries", org.json.JSONArray())) } catch (_: Exception) {}
        }
    }

    /** Stream a file from the app's storage back to the dealer (pull). */
    private fun sendPullFile(out: DataOutputStream, path: String) {
        val root = getExternalFilesDir(null) ?: return
        val f = resolveUnderRoot(root, path)
        if (f == null || !f.isFile) { try { sendJson(out, JSONObject().put("type", "file-err").put("name", path.substringAfterLast('/'))) } catch (_: Exception) {}; return }
        try {
            sendJson(out, JSONObject().put("type", "file-begin").put("name", f.name).put("size", f.length()).put("mime", "application/octet-stream"))
            f.inputStream().use { ins ->
                val buf = ByteArray(128 * 1024)
                while (true) {
                    val r = ins.read(buf); if (r <= 0) break
                    writeFrame(out, 3, if (r == buf.size) buf else buf.copyOf(r))
                }
            }
            sendJson(out, JSONObject().put("type", "file-end").put("name", f.name))
        } catch (_: Exception) {
            try { sendJson(out, JSONObject().put("type", "file-err").put("name", f.name)) } catch (_: Exception) {}
        }
    }

    /** Resolve a relative path under [root], refusing anything that escapes it. */
    private fun resolveUnderRoot(root: File, rel: String): File? {
        val clean = rel.trim().trim('/')
        val f = if (clean.isEmpty()) root else File(root, clean)
        return try {
            val rc = root.canonicalFile
            val fc = f.canonicalFile
            if (fc == rc || fc.path.startsWith(rc.path + File.separator)) fc else null
        } catch (_: Exception) { null }
    }

    /**
     * Another screen (e.g. the keypad): send a JPEG screenshot whenever it changes
     * (checked about 3 times a second), and pass taps through to that display.
     */
    private fun serveOtherDisplay(socket: Socket, input: DataInputStream, out: DataOutputStream, display: Int) {
        val control = ControlService.instance
        val size = control?.displaySize(display)
        val problem = when {
            control == null -> "Turn on control (Accessibility) in the companion app to show this screen."
            Build.VERSION.SDK_INT < 30 -> "Showing this screen needs Android 11 or newer (this remote has Android ${Build.VERSION.RELEASE})."
            size == null -> "Android doesn't let apps use this screen."
            else -> null
        }
        if (problem != null) {
            sendJson(out, JSONObject().put("type", "notice").put("text", problem))
            return
        }
        val (realW, realH) = size ?: return
        sendJson(out, JSONObject().put("type", "ready").put("name", deviceName()).put("width", realW).put("height", realH))

        val isOpen = java.util.concurrent.atomic.AtomicBoolean(true)
        thread(name = "display-$display") {
            var lastHash = 0
            var lastSent = 0L
            while (isOpen.get() && running && !socket.isClosed) {
                val done = java.util.concurrent.CountDownLatch(1)
                ControlService.instance?.capture(display, 960) { jpeg, error ->
                    try {
                        if (jpeg != null) {
                            val hash = jpeg.contentHashCode()
                            val now = System.currentTimeMillis()
                            if (hash != lastHash || now - lastSent > 3000) {
                                lastHash = hash
                                lastSent = now
                                // flags 16 = still image (JPEG) instead of H.264
                                val payload = ByteArray(9 + jpeg.size)
                                payload[0] = 16
                                System.arraycopy(jpeg, 0, payload, 9, jpeg.size)
                                writeFrame(out, 2, payload)
                            }
                        } else if (error != null && error != "wait") {
                            sendJson(out, JSONObject().put("type", "notice").put("text", error))
                        }
                    } catch (_: Exception) {
                        isOpen.set(false)
                    }
                    done.countDown()
                } ?: run { isOpen.set(false); done.countDown() }
                done.await(3, java.util.concurrent.TimeUnit.SECONDS)
                try { Thread.sleep(350) } catch (_: InterruptedException) { break }
            }
        }
        try {
            while (running && isOpen.get()) {
                val type = input.readUnsignedByte()
                val len = input.readInt()
                if (len < 0 || len > 1_000_000) break
                val payload = ByteArray(len)
                input.readFully(payload)
                if (type != 1) continue
                val msg = JSONObject(String(payload))
                val t = msg.optString("type")
                if (t == "touch" || t == "scroll") {
                    main.post {
                        ControlService.instance?.handle(msg, realW, realH, realW, realH, display, {
                            val now = System.currentTimeMillis()
                            if (now - lastRejectNotice > 5000) {
                                lastRejectNotice = now
                                thread {
                                    try {
                                        sendJson(out, JSONObject().put("type", "notice").put("text",
                                            "Android didn't accept the tap on this screen. The keypad may only respond to its physical buttons."))
                                    } catch (_: Exception) {}
                                }
                            }
                        }, { report ->
                            if (report.isNotEmpty()) {
                                val now = System.currentTimeMillis()
                                if (now - lastRejectNotice > 3000) {
                                    lastRejectNotice = now
                                    thread { try { sendJson(out, JSONObject().put("type", "notice").put("text", "Keypad: $report")) } catch (_: Exception) {} }
                                }
                            }
                        })
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            isOpen.set(false)
            try { socket.close() } catch (_: Exception) {}
        }
    }

    /** All screens on the remote, for the computer's screen list (problems show on the computer). */
    private fun displaysJson(): org.json.JSONArray {
        val arr = org.json.JSONArray()
        for (d in Screens.list(this)) {
            arr.put(JSONObject().put("id", d.id).put("width", d.width).put("height", d.height).put("name", d.name))
        }
        return arr
    }

    private fun packet(isConfig: Boolean, isKey: Boolean, pts: Long, data: ByteArray): ByteArray {
        val payload = ByteArray(9 + data.size)
        payload[0] = ((if (isConfig) 1 else 0) or (if (isKey) 2 else 0)).toByte()
        for (i in 0 until 8) payload[1 + i] = (pts ushr (56 - 8 * i)).toByte()
        System.arraycopy(data, 0, payload, 9, data.size)
        return payload
    }

    /** Most bytes allowed to wait: about a quarter second of video. */
    private fun maxBacklog() = maxOf(96_000L, bitrate / 8L / 4L)

    private fun sendVideo(isConfig: Boolean, isKey: Boolean, pts: Long, data: ByteArray) {
        if (clientOut == null) return
        if (!isConfig) {
            if (isKey) waitForKey = false
            else if (waitForKey) return
            if (queuedBytes.get() > maxBacklog() || videoQueue.size > 8) {
                // Falling behind: throw away what's waiting and start again from a key frame
                val keep = ArrayList<ByteArray>()
                while (true) {
                    val p = videoQueue.poll() ?: break
                    queuedBytes.addAndGet(-p.size.toLong())
                    if (p[0].toInt() and 1 != 0) keep.add(p) // never drop stream settings
                }
                for (p in keep) { videoQueue.add(p); queuedBytes.addAndGet(p.size.toLong()) }
                lowerBitrate()
                if (!isKey) {
                    waitForKey = true
                    requestKeyFrameSoon()
                    return
                }
            }
        }
        val p = packet(isConfig, isKey, pts, data)
        queuedBytes.addAndGet(p.size.toLong())
        videoQueue.add(p)
    }

    private fun requestKeyFrameSoon() {
        val now = System.currentTimeMillis()
        if (now - lastKeyRequest < 250) return
        lastKeyRequest = now
        requestKeyFrame()
    }

    private fun setBitrate(b: Int) {
        bitrate = b
        try { encoder?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, b) }) } catch (_: Exception) {}
    }

    private fun lowerBitrate() {
        val now = System.currentTimeMillis()
        if (now - lastDropAt < 500) return
        lastDropAt = now
        setBitrate(maxOf(MIN_BITRATE, (bitrate * 0.65).toInt()))
    }

    /** Writes queued video to the computer, and raises the bitrate again while it keeps up. */
    private fun startSender() {
        thread(name = "sender") {
            while (running) {
                val p = try { videoQueue.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { break }
                val now = System.currentTimeMillis()
                if (bitrate < maxBitrate && now - lastDropAt > 3000 && now - lastRaiseAt > 2000 && queuedBytes.get() < maxBacklog() / 4) {
                    lastRaiseAt = now
                    setBitrate(minOf(maxBitrate, (bitrate * 1.2).toInt()))
                }
                if (p == null) continue
                queuedBytes.addAndGet(-p.size.toLong())
                val out = clientOut ?: continue
                try {
                    writeFrame(out, 2, p)
                } catch (_: Exception) {
                    try { client?.close() } catch (_: Exception) {}
                }
            }
        }
    }

    /** A new computer: start clean from a key frame, at a bitrate that suits the way it connected. */
    private fun resetVideoFor(viaRelay: Boolean) {
        videoQueue.clear()
        queuedBytes.set(0)
        waitForKey = true
        maxBitrate = if (viaRelay) RELAY_BITRATE else LAN_BITRATE
        lastDropAt = 0
        setBitrate(maxBitrate)
    }

    private fun sendVideoTo(out: DataOutputStream, isConfig: Boolean, isKey: Boolean, pts: Long, data: ByteArray) {
        val payload = ByteArray(9 + data.size)
        payload[0] = ((if (isConfig) 1 else 0) or (if (isKey) 2 else 0)).toByte()
        for (i in 0 until 8) payload[1 + i] = (pts ushr (56 - 8 * i)).toByte()
        System.arraycopy(data, 0, payload, 9, data.size)
        writeFrame(out, 2, payload)
    }

    /** Broadcast "I'm here" every 2 seconds so the computer finds us without an IP address. */
    private fun startBeacon() {
        val socket = DatagramSocket()
        socket.broadcast = true
        beaconSocket = socket
        val id = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown"
        thread(name = "beacon") {
            while (running) {
                val msg = JSONObject()
                    .put("app", "ava-companion").put("v", 1)
                    .put("id", id).put("name", deviceName()).put("port", AppState.TCP_PORT)
                    .put("displays", try { displaysJson() } catch (_: Exception) { org.json.JSONArray() })
                    .put("room", RelayClient.room(this))
                    .put("reachable", AppState.alwaysReachable(this))
                    .put("batteryTone", AppState.batteryTone(this))
                    .put("sharing", AppState.sharing)
                    .put("appOpen", AppState.appOpen)
                    .toString().toByteArray()
                for (addr in broadcastAddresses()) {
                    try { socket.send(DatagramPacket(msg, msg.size, addr, AppState.BEACON_PORT)) } catch (_: Exception) {}
                }
                try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
            }
        }
    }

    private fun broadcastAddresses(): List<InetAddress> {
        val list = mutableListOf<InetAddress>(InetAddress.getByName("255.255.255.255"))
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) ia.broadcast?.let { list.add(it) }
            }
        } catch (_: Exception) {}
        return list.distinct()
    }

    /** A loud, short series of beeps on the alarm stream, so the remote can be located. */
    private fun playLocateTone() = Tones.locate(this)

    private fun deviceName(): String {
        AppState.remoteName(this)?.let { return it }
        val name = Settings.Global.getString(contentResolver, "device_name")
        return if (!name.isNullOrBlank()) name else "${Build.MANUFACTURER} ${Build.MODEL}".trim()
    }

    // ---------- keep the remote awake while sharing ----------

    @Suppress("DEPRECATION")
    private fun keepAwake() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "AvaCompanion:screen"
        ).apply { setReferenceCounted(false); acquire() }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = wm.createWifiLock(mode, "AvaCompanion:wifi").apply { setReferenceCounted(false); acquire() }
    }

    private fun refreshWake() {
        try { wakeLock?.acquire() } catch (_: Exception) {}
    }

    // ---------- notification ----------

    private fun buildNotification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Screen sharing", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, StreamService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("Sharing this remote's screen")
            .setContentText("Your computer can see and control this remote.")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        RelayClient.stop()
        running = false
        AppState.sharing = false
        AppState.connectedComputer = null
        AppState.updateKeyboard(this)
        try { client?.close() } catch (_: Exception) {}
        try { serverSocket?.close() } catch (_: Exception) {}
        try { beaconSocket?.close() } catch (_: Exception) {}
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { encoder?.stop() } catch (_: Exception) {}
        try { encoder?.release() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        try { wakeLock?.release() } catch (_: Exception) {}
        try { wifiLock?.release() } catch (_: Exception) {}
        // Hand the port back to the always-reachable background service, if enabled
        ReachService.resume(applicationContext)
        super.onDestroy()
    }
}
