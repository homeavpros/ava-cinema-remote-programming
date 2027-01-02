package com.homeavpros.avacompanion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * Receives a file pushed from a dealer over one connection (file-begin -> type-3 chunks -> file-end),
 * saving it into the app's own external files dir (Transfers/) — no storage permission needed at any
 * API level — and posting a "File received" notification. One instance per connection.
 *
 * Shared by StreamService (while sharing) and ReachService (while only reachable) so a dealer can
 * push a file whether or not the remote is actively sharing its screen.
 */
class FileReceiver(private val ctx: Context) {
    private var stream: java.io.OutputStream? = null
    private var part: File? = null
    private var name = ""
    private var mime = ""

    private fun transfersDir(): File = File(ctx.getExternalFilesDir(null), "Transfers").apply { mkdirs() }

    private fun safeName(raw: String): String {
        val n = raw.substringAfterLast('/').substringAfterLast('\\').trim()
        val cleaned = n.replace(Regex("[^A-Za-z0-9 ._()\\-]"), "_").take(120)
        return if (cleaned.isEmpty()) "file" else cleaned
    }

    fun begin(msg: JSONObject) {
        cancel()
        try {
            name = safeName(msg.optString("name", "file"))
            mime = msg.optString("mime", "application/octet-stream")
            part = File(transfersDir(), "$name.part")
            stream = BufferedOutputStream(FileOutputStream(part))
        } catch (_: Exception) { cancel() }
    }

    fun chunk(payload: ByteArray) {
        try { stream?.write(payload) } catch (_: Exception) {}
    }

    fun cancel() {
        try { stream?.close() } catch (_: Exception) {}
        try { part?.takeIf { it.name.endsWith(".part") }?.delete() } catch (_: Exception) {}
        stream = null; part = null; name = ""; mime = ""
    }

    /** Finalize the current transfer. [reply] is called with a file-ok / file-err JSON to send back. */
    fun end(reply: (JSONObject) -> Unit) {
        val p = part
        val nm = name
        val mm = mime
        try { stream?.flush(); stream?.close() } catch (_: Exception) {}
        stream = null
        if (p == null || !p.exists()) { cancel(); reply(JSONObject().put("type", "file-err").put("name", nm)); return }
        var dest = File(transfersDir(), nm)
        if (dest.exists()) {
            val dot = nm.lastIndexOf('.')
            val base = if (dot > 0) nm.substring(0, dot) else nm
            val ext = if (dot > 0) nm.substring(dot) else ""
            var i = 1
            while (dest.exists() && i < 1000) { dest = File(transfersDir(), "$base ($i)$ext"); i++ }
        }
        val ok = p.renameTo(dest)
        part = null; name = ""; mime = ""
        if (ok) {
            try { notifyReceived(dest, mm) } catch (_: Exception) {}
            reply(JSONObject().put("type", "file-ok").put("name", dest.name).put("size", dest.length()))
        } else {
            try { p.delete() } catch (_: Exception) {}
            reply(JSONObject().put("type", "file-err").put("name", nm))
        }
    }

    private fun notifyReceived(file: File, mime: String) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel("files", "File transfers", NotificationManager.IMPORTANCE_DEFAULT))
        }
        val root = ctx.getExternalFilesDir(null) ?: return
        val rel = file.relativeTo(root).path.replace('\\', '/')
        val uri = Uri.parse("content://${ctx.packageName}.files/$rel")
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, if (mime.isBlank()) "application/octet-stream" else mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        val pi = PendingIntent.getActivity(ctx, file.hashCode(), view, flags)
        val n = Notification.Builder(ctx, "files")
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("File received")
            .setContentText(file.name)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        nm.notify(("file" + file.name).hashCode(), n)
    }
}
