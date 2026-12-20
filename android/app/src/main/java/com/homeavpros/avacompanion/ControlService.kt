package com.homeavpros.avacompanion

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.hardware.display.DisplayManager
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject

/**
 * Turns commands from the computer into taps, swipes, buttons and typing.
 * Android only allows this for an accessibility service the user has switched on.
 */
class ControlService : AccessibilityService() {

    companion object {
        @Volatile var instance: ControlService? = null
            private set
    }

    private class Stroke(val path: Path, val startTime: Long)
    private val strokes = HashMap<Long, Stroke>()

    override fun onServiceConnected() {
        instance = this
        AppState.updateKeyboard(this)
    }

    /** Hide or bring back this remote's on-screen keyboard (Android 7+). */
    fun setKeyboardHidden(hidden: Boolean) {
        if (Build.VERSION.SDK_INT < 24) return
        try {
            softKeyboardController.setShowMode(
                if (hidden) AccessibilityService.SHOW_MODE_HIDDEN else AccessibilityService.SHOW_MODE_AUTO
            )
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        setKeyboardHidden(false)
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    /** Watch (never block) hardware key presses, so the Keypad test can show what keypad buttons send. */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            val device = InputDevice.getDevice(event.deviceId)?.name ?: "device ${event.deviceId}"
            AppState.noteKey("${KeyEvent.keyCodeToString(event.keyCode)} (key ${event.keyCode}, scan ${event.scanCode}) from $device")
        }
        return false
    }
    override fun onInterrupt() {}

    /** Called on the main thread. Video coordinates are scaled to the real screen. */
    fun handle(
        msg: JSONObject, videoW: Int, videoH: Int, screenW: Int, screenH: Int,
        displayId: Int = 0, onRejected: (() -> Unit)? = null
    ) {
        fun sx(x: Int, w: Int) = (x.toFloat() * screenW / maxOf(1, w)).coerceIn(0f, screenW - 1f)
        fun sy(y: Int, h: Int) = (y.toFloat() * screenH / maxOf(1, h)).coerceIn(0f, screenH - 1f)

        when (msg.optString("type")) {
            "touch" -> {
                val id = msg.optLong("pointerId", -2)
                val w = msg.optInt("w", videoW)
                val h = msg.optInt("h", videoH)
                val x = sx(msg.optInt("x"), w)
                val y = sy(msg.optInt("y"), h)
                when (msg.optString("action")) {
                    "down" -> strokes[id] = Stroke(Path().apply { moveTo(x, y) }, SystemClock.uptimeMillis())
                    "move" -> strokes[id]?.path?.lineTo(x, y)
                    "up" -> {
                        val s = strokes.remove(id) ?: return
                        s.path.lineTo(x, y)
                        val duration = (SystemClock.uptimeMillis() - s.startTime).coerceIn(1, 10_000)
                        dispatch(s.path, duration, displayId, onRejected)
                    }
                }
            }
            "scroll" -> {
                val w = msg.optInt("w", videoW)
                val h = msg.optInt("h", videoH)
                val x = sx(msg.optInt("x"), w)
                val y = sy(msg.optInt("y"), h)
                val dy = msg.optDouble("vscroll", 0.0).toFloat()
                val dx = msg.optDouble("hscroll", 0.0).toFloat()
                // Mouse wheel = a short swipe (content moves with the finger)
                val dist = screenH * 0.12f
                val path = Path().apply {
                    moveTo(x, y)
                    lineTo((x + dx * dist).coerceIn(0f, screenW - 1f), (y + dy * dist).coerceIn(0f, screenH - 1f))
                }
                dispatch(path, 150, displayId, onRejected)
            }
            "key" -> when (msg.optInt("keycode")) {
                4 -> performGlobalAction(GLOBAL_ACTION_BACK)
                3 -> performGlobalAction(GLOBAL_ACTION_HOME)
                187 -> performGlobalAction(GLOBAL_ACTION_RECENTS)
                24 -> volume(AudioManager.ADJUST_RAISE)
                25 -> volume(AudioManager.ADJUST_LOWER)
                66 -> pressEnter()
                67 -> editText { it.dropLast(1) }
                112 -> {} // forward delete: not supported
                224 -> {} // keep-awake ping, handled by the streaming service
            }
            "text" -> {
                val text = msg.optString("text")
                if (text.isNotEmpty()) editText { it + text }
            }
            "wake" -> {} // the streaming service keeps the screen on
        }
    }

    private fun dispatch(path: Path, duration: Long, displayId: Int = 0, onRejected: (() -> Unit)? = null) {
        val builder = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, duration))
        if (displayId != 0 && Build.VERSION.SDK_INT >= 30) builder.setDisplayId(displayId)
        val accepted = dispatchGesture(builder.build(), object : GestureResultCallback() {
            override fun onCancelled(gestureDescription: GestureDescription?) { onRejected?.invoke() }
        }, null)
        if (!accepted) onRejected?.invoke()
    }

    // ---------- second screens (e.g. the keypad) ----------
    // Screen sharing only covers the main display, so other displays are captured
    // with accessibility screenshots (Android 11+, about 3 per second at most).

    private val shotExecutor = Executors.newSingleThreadExecutor()

    fun canCaptureOtherDisplays() = Build.VERSION.SDK_INT >= 30

    /** Take a JPEG screenshot of a display. Calls back on a background thread. */
    fun capture(displayId: Int, maxSide: Int, callback: (ByteArray?, String?) -> Unit) {
        if (Build.VERSION.SDK_INT < 30) {
            callback(null, "Showing this screen needs Android 11 or newer.")
            return
        }
        takeScreenshot(displayId, shotExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                try {
                    val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                    result.hardwareBuffer.close()
                    if (hw == null) { callback(null, "Couldn't read the screen."); return }
                    var bmp = hw.copy(Bitmap.Config.ARGB_8888, false)
                    hw.recycle()
                    val scale = minOf(1f, maxSide.toFloat() / maxOf(bmp.width, bmp.height))
                    if (scale < 1f) {
                        val scaled = Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true)
                        bmp.recycle()
                        bmp = scaled
                    }
                    val out = ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.JPEG, 80, out)
                    bmp.recycle()
                    callback(out.toByteArray(), null)
                } catch (e: Exception) {
                    callback(null, e.message)
                }
            }

            override fun onFailure(errorCode: Int) {
                callback(null, when (errorCode) {
                    ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "wait"
                    ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "This screen is protected and can't be shown."
                    ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY -> "That screen isn't available."
                    else -> "Couldn't capture this screen (error $errorCode)."
                })
            }
        })
    }

    /** Real size of a display, for mapping taps. */
    fun displaySize(displayId: Int): Pair<Int, Int>? {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val d = dm.getDisplay(displayId) ?: return null
        val m = android.util.DisplayMetrics()
        @Suppress("DEPRECATION") d.getRealMetrics(m)
        return Pair(m.widthPixels, m.heightPixels)
    }

    private fun volume(direction: Int) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
    }

    private fun focusedField(): AccessibilityNodeInfo? =
        rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }

    // Our own copy of the text we're typing into the focused field. Fast keystrokes read
    // this instead of the field, because Android updates the field a moment after each write,
    // so re-reading it would drop, duplicate or reorder letters.
    private var shadowText: String = ""
    private var shadowKey: String? = null
    private var shadowAt: Long = 0L

    private fun fieldKey(node: AccessibilityNodeInfo): String {
        val id = node.viewIdResourceName
        return if (id != null) "${node.windowId}:$id" else "${node.windowId}:focus"
    }

    private fun editText(change: (String) -> String) {
        val node = focusedField() ?: return
        val key = fieldKey(node)
        val now = SystemClock.uptimeMillis()
        // Use our copy only if it's the same field and we just edited it; otherwise trust the field
        val base = if (key == shadowKey && now - shadowAt < 4000) shadowText
            else if (node.isShowingHintText) "" else (node.text?.toString() ?: "")
        val updated = change(base)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, updated)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        // Put the cursor at the end
        val sel = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, updated.length)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, updated.length)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
        shadowText = updated
        shadowKey = key
        shadowAt = now
    }

    private fun pressEnter() {
        val node = focusedField() ?: return
        if (Build.VERSION.SDK_INT >= 30) {
            node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
    }
}
