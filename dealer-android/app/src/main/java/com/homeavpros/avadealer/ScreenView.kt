package com.homeavpros.avadealer

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.ArrayDeque

/**
 * One live screen of a remote, shown over the relay.
 *   - the main display (id 0) is an H.264 stream decoded with MediaCodec onto a SurfaceView
 *   - any extra display (e.g. a keypad) arrives as periodic JPEG stills on an ImageView
 * Touches, scrolls and keys are sent back as JSON control messages.
 */
class ScreenView(
    private val activity: Activity,
    private val relayBase: String,
    val room: String,
    val display: Int,
    private val label: String,
    private val onNeedPin: (ScreenView, Boolean) -> Unit,
    private val onName: (String) -> Unit,
    private val onStateChanged: () -> Unit,
) : FrameLayout(activity) {

    private val isVideo = display == 0
    private val main = Handler(Looper.getMainLooper())

    private var conn: Relay.Conn? = null
    @Volatile private var token: String = ""
    @Volatile var failed = false; private set
    @Volatile var livePainted = false; private set
    @Volatile var ready = false; private set
    @Volatile private var sending = false

    // Optional callbacks (set by the host after construction)
    var onReady: (() -> Unit)? = null
    var onFileResult: ((ok: Boolean, name: String) -> Unit)? = null

    private var streamW = 0
    private var streamH = 0
    private val rotation = if (display == 0) 0 else 180

    private val surfaceView: AspectSurfaceView? = if (isVideo) AspectSurfaceView(activity) else null
    private val imageView: AspectImageView? = if (!isVideo) AspectImageView(activity) else null
    private val overlay = TextView(activity).apply {
        setTextColor(Color.WHITE); textSize = 15f; gravity = Gravity.CENTER
        setPadding(40, 40, 40, 40)
    }

    // ---------- decoder state (main display only) ----------
    private val lock = Any()
    private var codec: MediaCodec? = null
    private var haveSurface = false
    private var configData: ByteArray? = null
    @Volatile private var waitForKey = true
    private val freeInputs = ArrayDeque<Int>()
    private val pending = ArrayDeque<EncFrame>()
    private var lastResetAt = 0L

    private class EncFrame(val data: ByteArray, val pts: Long, val key: Boolean)

    private var wake: Runnable? = null

    init {
        setBackgroundColor(Color.BLACK)
        val lp = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        if (isVideo) {
            surfaceView!!.layoutParams = lp
            surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) { synchronized(lock) { haveSurface = true; maybeCreateDecoder() } }
                override fun surfaceChanged(holder: SurfaceHolder, f: Int, w: Int, h: Int) {}
                override fun surfaceDestroyed(holder: SurfaceHolder) { synchronized(lock) { haveSurface = false; releaseDecoder() } }
            })
            addView(surfaceView)
        } else {
            imageView!!.layoutParams = lp
            imageView.scaleType = ImageView.ScaleType.FIT_XY
            addView(imageView)
        }
        addView(overlay, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER))
        showOverlay("Connecting…")
        bindInput()
    }

    // ---------- overlay ----------

    private fun showOverlay(text: String, error: Boolean = false) {
        main.post {
            overlay.text = text
            overlay.setTextColor(if (error) Color.parseColor("#F5B544") else Color.WHITE)
            overlay.visibility = View.VISIBLE
            failed = error
            onStateChanged()
        }
    }

    private fun hideOverlay() {
        main.post {
            if (overlay.visibility != View.GONE) { overlay.visibility = View.GONE; onStateChanged() }
        }
    }

    // ---------- connect + protocol ----------

    fun send(o: JSONObject) { conn?.sendJson(o) }
    fun auth(pin: String = "") { send(JSONObject().put("type", "auth").put("token", token).put("pin", pin).put("display", display)) }

    fun connect() {
        token = Store.getToken(activity, room)
        conn = Relay.open(relayBase, room, object : Relay.Handlers() {
            override fun onJson(m: JSONObject) { this@ScreenView.handleJson(m) }
            override fun onVideo(payload: ByteArray) { try { this@ScreenView.handleVideo(payload) } catch (_: Exception) {} }
            override fun onClose(code: Int) {
                if (failed) return
                showOverlay(if (code == 4404 || code == 4408)
                    "The remote isn't connected to the relay. Make sure the companion app is sharing."
                    else "Disconnected from the remote.", true)
            }
            override fun onError() { if (!failed) showOverlay("Couldn't reach the relay.", true) }
        })
    }

    private fun handleJson(m: JSONObject) {
        when (m.optString("type")) {
            "hello" -> auth(token)
            "authfail" -> {
                if (display == 0) onNeedPin(this, m.optString("reason") == "wrong-pin")
                else main.postDelayed({ if (conn != null) { token = Store.getToken(activity, room); auth() } }, 1500)
            }
            "token" -> { token = m.optString("token"); Store.setToken(activity, room, token); Relay.syncPushAsync(activity, relayBase) }
            "ready" -> {
                val t = m.optString("token")
                if (t.isNotEmpty()) { token = t; Store.setToken(activity, room, t); Relay.syncPushAsync(activity, relayBase) }
                streamW = m.optInt("width", 0)
                streamH = m.optInt("height", 0)
                if (display == 0) onName(m.optString("name", m.optString("deviceName", "")))
                main.post {
                    if (streamW > 0 && streamH > 0) {
                        surfaceView?.setAspect(if (rotation == 90 || rotation == 270) streamH else streamW,
                            if (rotation == 90 || rotation == 270) streamW else streamH)
                        imageView?.setAspect(streamW, streamH)
                    }
                }
                synchronized(lock) { maybeCreateDecoder() }
                showOverlay(if (m.optBoolean("fileOnly", false)) "Screen sharing is off — you can still send a file." else "Waiting for video…")
                if (display == 0) { ready = true; startWake(); main.post { onReady?.invoke() } }
            }
            "notice" -> showOverlay(m.optString("text"), true)
            "file-ok" -> main.post { onFileResult?.invoke(true, m.optString("name")) }
            "file-err" -> main.post { onFileResult?.invoke(false, m.optString("name")) }
        }
    }

    // ---------- send a file to the remote (over this live connection) ----------

    /** Streams a file to the remote as file-begin + type-3 chunks + file-end. [onProgress] gets 0-100. */
    fun sendFile(name: String, mime: String, size: Long, openStream: () -> java.io.InputStream,
                 onProgress: (Int) -> Unit, onError: (String) -> Unit) {
        val c = conn
        if (c == null || sending) { onError("Not connected."); return }
        sending = true
        kotlin.concurrent.thread {
            try {
                c.sendJson(JSONObject().put("type", "file-begin").put("name", name).put("size", size).put("mime", mime))
                openStream().use { ins ->
                    val buf = ByteArray(128 * 1024)
                    var sent = 0L
                    while (true) {
                        val r = ins.read(buf); if (r <= 0) break
                        var guard = 0
                        while (c.queued() > 8L * 1024 * 1024 && guard < 3000) { Thread.sleep(10); guard++ }
                        val chunk = if (r == buf.size) buf else buf.copyOf(r)
                        if (c.sendBytes(3, chunk) < 0) throw RuntimeException("connection closed")
                        sent += r
                        val pct = if (size > 0) ((sent * 100) / size).toInt() else 0
                        main.post { onProgress(pct) }
                    }
                }
                c.sendJson(JSONObject().put("type", "file-end").put("name", name))
            } catch (e: Exception) {
                main.post { onError(e.message ?: "Couldn't send the file.") }
            } finally {
                sending = false
            }
        }
    }

    // ---------- video ----------

    private fun u64(b: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (b[off + i].toLong() and 0xff)
        return v
    }

    private fun handleVideo(payload: ByteArray) {
        if (payload.isEmpty()) return
        val flags = payload[0].toInt()
        if (flags and 16 != 0) { drawJpeg(payload.copyOfRange(9, payload.size)); return }
        val isConfig = flags and 1 != 0
        val isKey = flags and 2 != 0
        val pts = u64(payload, 1)
        val data = payload.copyOfRange(9, payload.size)
        if (isConfig) { setConfig(data); return }
        synchronized(lock) {
            if (codec == null) return
            if (waitForKey && !isKey) return
            if (isKey) waitForKey = false
            if (pending.size > 12) {
                // Falling behind: drop what's waiting and restart from a key frame
                pending.clear()
                waitForKey = true
                requestResetThrottled()
                if (!isKey) return
            }
            pending.add(EncFrame(data, pts, isKey))
            pump()
        }
    }

    private fun setConfig(data: ByteArray) {
        synchronized(lock) {
            val cur = configData
            if (cur != null && cur.contentEquals(data)) return
            configData = data
            releaseDecoder()
            maybeCreateDecoder()
        }
    }

    private fun requestResetThrottled() {
        val now = System.currentTimeMillis()
        if (now - lastResetAt < 500) return
        lastResetAt = now
        send(JSONObject().put("type", "reset"))
    }

    // must hold lock
    private fun maybeCreateDecoder() {
        if (!isVideo || codec != null) return
        val cfg = configData ?: return
        val holder = surfaceView?.holder ?: return
        if (!haveSurface || streamW <= 0 || streamH <= 0) return
        try {
            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, streamW, streamH)
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(cfg))
            val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            c.setCallback(object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(mc: MediaCodec, index: Int) {
                    synchronized(lock) { if (codec === mc) { freeInputs.add(index); pump() } }
                }
                override fun onOutputBufferAvailable(mc: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                    try { mc.releaseOutputBuffer(index, true) } catch (_: Exception) {}
                    if (!livePainted) { livePainted = true; hideOverlay() }
                }
                override fun onOutputFormatChanged(mc: MediaCodec, format: MediaFormat) {}
                override fun onError(mc: MediaCodec, e: MediaCodec.CodecException) {
                    synchronized(lock) { if (codec === mc) { releaseDecoder(); waitForKey = true; requestResetThrottled(); maybeCreateDecoder() } }
                }
            })
            c.configure(fmt, holder.surface, null, 0)
            c.start()
            codec = c
            freeInputs.clear()
            pending.clear()
            waitForKey = true
            requestResetThrottled()   // ask the remote for a key frame so video starts promptly
        } catch (_: Exception) {
            codec = null
        }
    }

    // must hold lock
    private fun pump() {
        val c = codec ?: return
        while (freeInputs.isNotEmpty() && pending.isNotEmpty()) {
            val index = freeInputs.poll()
            val f = pending.poll()
            try {
                val buf = c.getInputBuffer(index) ?: continue
                buf.clear()
                buf.put(f.data)
                c.queueInputBuffer(index, 0, f.data.size, f.pts, 0)
            } catch (_: Exception) {
                break
            }
        }
    }

    // must hold lock. Release off the lock: MediaCodec.stop()/release() can block on the
    // codec's async-callback thread, which itself waits for this lock -> deadlock if done inline.
    private fun releaseDecoder() {
        val c = codec ?: return
        codec = null
        freeInputs.clear()
        pending.clear()
        kotlin.concurrent.thread(name = "codec-release") {
            try { c.stop() } catch (_: Exception) {}
            try { c.release() } catch (_: Exception) {}
        }
    }

    private fun drawJpeg(jpeg: ByteArray) {
        try {
            var bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return
            if (rotation != 0) {
                val mx = Matrix().apply { postRotate(rotation.toFloat()) }
                bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, mx, true)
            }
            if (streamW <= 0) { streamW = bmp.width; streamH = bmp.height }
            val b = bmp
            main.post {
                imageView?.setAspect(b.width, b.height)
                imageView?.setImageBitmap(b)
                if (!livePainted) { livePainted = true }
                hideOverlay()
            }
        } catch (_: Exception) {}
    }

    // ---------- input ----------

    private fun deviceXY(x: Float, y: Float): Pair<Int, Int> {
        val v = if (isVideo) surfaceView!! else imageView!!
        val vw = v.width.coerceAtLeast(1); val vh = v.height.coerceAtLeast(1)
        val sw = if (streamW > 0) streamW else vw
        val sh = if (streamH > 0) streamH else vh
        var cx = (x / vw * sw)
        var cy = (y / vh * sh)
        if (rotation == 180) { cx = sw - 1 - cx; cy = sh - 1 - cy }
        val dx = cx.toInt().coerceIn(0, sw - 1)
        val dy = cy.toInt().coerceIn(0, sh - 1)
        return dx to dy
    }

    private fun touchMsg(action: String, pointerId: Int, x: Float, y: Float): JSONObject {
        val (dx, dy) = deviceXY(x, y)
        return JSONObject().put("type", "touch").put("action", action).put("pointerId", pointerId)
            .put("x", dx).put("y", dy).put("w", if (streamW > 0) streamW else 1).put("h", if (streamH > 0) streamH else 1)
    }

    private fun bindInput() {
        val target: View = if (isVideo) surfaceView!! else imageView!!
        target.isClickable = true
        target.setOnTouchListener { _, e ->
            if (failed) return@setOnTouchListener false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    val i = e.actionIndex
                    send(touchMsg("down", e.getPointerId(i), e.getX(i), e.getY(i)))
                }
                MotionEvent.ACTION_MOVE -> {
                    for (i in 0 until e.pointerCount) send(touchMsg("move", e.getPointerId(i), e.getX(i), e.getY(i)))
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    val i = e.actionIndex
                    send(touchMsg("up", e.getPointerId(i), e.getX(i), e.getY(i)))
                }
                MotionEvent.ACTION_CANCEL -> {
                    for (i in 0 until e.pointerCount) send(touchMsg("up", e.getPointerId(i), e.getX(i), e.getY(i)))
                }
            }
            true
        }
    }

    /** Scroll from the centre of this screen (used by the control bar's Up/Down buttons). */
    fun scroll(dir: Int) {
        val v = if (isVideo) surfaceView!! else imageView!!
        val (dx, dy) = deviceXY(v.width / 2f, v.height / 2f)
        send(JSONObject().put("type", "scroll").put("x", dx).put("y", dy)
            .put("w", if (streamW > 0) streamW else 1).put("h", if (streamH > 0) streamH else 1)
            .put("hscroll", 0).put("vscroll", if (dir > 0) 3 else -3))
    }

    private fun startWake() {
        stopWake()
        val r = object : Runnable {
            override fun run() {
                send(JSONObject().put("type", "key").put("keycode", 224))
                main.postDelayed(this, 20000)
            }
        }
        wake = r
        main.postDelayed(r, 20000)
    }

    private fun stopWake() { wake?.let { main.removeCallbacks(it) }; wake = null }

    fun close() {
        stopWake()
        try { conn?.close() } catch (_: Exception) {}
        conn = null
        synchronized(lock) { releaseDecoder() }
    }

    // ---------- aspect-preserving child views ----------

    private class AspectSurfaceView(ctx: Context) : SurfaceView(ctx) {
        private var aw = 9; private var ah = 16
        fun setAspect(w: Int, h: Int) { if (w > 0 && h > 0 && (w != aw || h != ah)) { aw = w; ah = h; requestLayout() } }
        override fun onMeasure(ws: Int, hs: Int) { val (w, h) = fitAspect(ws, hs, aw, ah); setMeasuredDimension(w, h) }
    }

    private class AspectImageView(ctx: Context) : ImageView(ctx) {
        private var aw = 9; private var ah = 16
        fun setAspect(w: Int, h: Int) { if (w > 0 && h > 0 && (w != aw || h != ah)) { aw = w; ah = h; requestLayout() } }
        override fun onMeasure(ws: Int, hs: Int) { val (w, h) = fitAspect(ws, hs, aw, ah); setMeasuredDimension(w, h) }
    }
}

/** Fit an (aw:ah) box inside the given measure specs, preserving aspect ratio. */
private fun fitAspect(widthSpec: Int, heightSpec: Int, aw: Int, ah: Int): Pair<Int, Int> {
    val maxW = View.MeasureSpec.getSize(widthSpec)
    val maxH = View.MeasureSpec.getSize(heightSpec)
    if (aw <= 0 || ah <= 0 || maxW <= 0 || maxH <= 0) return maxW to maxH
    var w = maxW; var h = w.toLong() * ah / aw
    if (h > maxH) { h = maxH.toLong(); w = (h * aw / ah).toInt() }
    return w to h.toInt()
}
