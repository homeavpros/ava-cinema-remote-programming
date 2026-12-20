package com.homeavpros.avacompanion

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.DisplayMetrics
import android.view.Display

/** The screens this remote has, as Android reports them to the app. */
object Screens {
    data class Info(val id: Int, val name: String, val width: Int, val height: Int, val flags: Int, val type: String)

    fun list(ctx: Context): List<Info> {
        val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val all = dm.displays.toMutableList()
        // Also ask for "presentation" displays, which some devices only report this way
        for (d in dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)) {
            if (all.none { it.displayId == d.displayId }) all.add(d)
        }
        return all
            .filter { it.name != "ava-companion" } // our own screen-capture surface
            .map { d ->
                val m = DisplayMetrics()
                @Suppress("DEPRECATION") d.getRealMetrics(m)
                Info(d.displayId, d.name ?: "", m.widthPixels, m.heightPixels, d.flags, typeName(d))
            }
            .sortedBy { it.id }
    }

    private fun typeName(d: Display): String {
        val f = d.flags
        val parts = mutableListOf<String>()
        if (f and Display.FLAG_PRIVATE != 0) parts.add("private")
        if (f and Display.FLAG_PRESENTATION != 0) parts.add("presentation")
        if (f and Display.FLAG_SECURE != 0) parts.add("secure")
        if (f and Display.FLAG_ROUND != 0) parts.add("round")
        return parts.joinToString(", ").ifEmpty { "normal" }
    }

    /** Text for the app's "Screens" section. */
    fun describe(ctx: Context): String {
        val sb = StringBuilder("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n")
        val screens = list(ctx)
        for (s in screens) {
            sb.append("• Screen ${s.id}: ${s.name}, ${s.width}×${s.height}, ${s.type}\n")
        }
        if (screens.size < 2) sb.append("Only one screen is visible to apps on this remote.\n")
        if (Build.VERSION.SDK_INT < 30) sb.append("Showing a second screen needs Android 11 or newer.\n")
        return sb.toString().trimEnd()
    }
}
