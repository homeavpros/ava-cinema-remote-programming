package com.homeavpros.avacompanion

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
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
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    /** Called on the main thread. Video coordinates are scaled to the real screen. */
    fun handle(msg: JSONObject, videoW: Int, videoH: Int, screenW: Int, screenH: Int) {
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
                        dispatch(s.path, duration)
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
                dispatch(path, 150)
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

    private fun dispatch(path: Path, duration: Long) {
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, duration))
            .build()
        dispatchGesture(gesture, null, null)
    }

    private fun volume(direction: Int) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
    }

    private fun focusedField(): AccessibilityNodeInfo? =
        rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }

    private fun editText(change: (String) -> String) {
        val node = focusedField() ?: return
        val current = if (node.isShowingHintText) "" else (node.text?.toString() ?: "")
        val updated = change(current)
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
    }

    private fun pressEnter() {
        val node = focusedField() ?: return
        if (Build.VERSION.SDK_INT >= 30) {
            node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
    }
}
