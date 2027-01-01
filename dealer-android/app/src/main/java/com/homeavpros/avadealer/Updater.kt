package com.homeavpros.avadealer

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Keeps the dealer app up to date from the repo's "dealer-latest" GitHub release.
 * GitHub Actions publishes dealer-version.json next to the APK. Android itself checks
 * that every update is signed with the same key as the installed app.
 */
object Updater {
    private const val BASE = "https://github.com/homeavpros/ava-cinema-remote-programming/releases/download/dealer-latest/"
    private const val CHECK_EVERY_MS = 60 * 60 * 1000L

    enum class State { IDLE, CHECKING, UP_TO_DATE, AVAILABLE, DOWNLOADING, INSTALLING, FAILED }

    @Volatile var state = State.IDLE
    @Volatile var availableName: String? = null
    @Volatile var message: String? = null
    @Volatile private var availableCode = 0L
    @Volatile private var lastCheck = 0L
    private val main = Handler(Looper.getMainLooper())

    fun installedCode(ctx: Context): Long =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode

    fun installedName(ctx: Context): String =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""

    fun canInstall(ctx: Context) = ctx.packageManager.canRequestPackageInstalls()

    fun check(ctx: Context, force: Boolean = false) {
        if (state == State.CHECKING || state == State.DOWNLOADING || state == State.INSTALLING) return
        if (!force && System.currentTimeMillis() - lastCheck < CHECK_EVERY_MS && state != State.IDLE) return
        lastCheck = System.currentTimeMillis()
        state = State.CHECKING
        val app = ctx.applicationContext
        thread(name = "update-check") {
            try {
                val json = JSONObject(httpGetText(BASE + "dealer-version.json?t=" + System.currentTimeMillis()))
                val code = json.getLong("versionCode")
                if (code > installedCode(app)) {
                    availableCode = code
                    availableName = json.optString("versionName", code.toString())
                    state = State.AVAILABLE
                } else {
                    state = State.UP_TO_DATE
                }
                message = null
            } catch (e: Exception) {
                state = State.FAILED
                message = "Couldn't check for updates (${e.message})"
            }
        }
    }

    /** Download the latest APK and open Android's standard installer. */
    fun install(ctx: Context) {
        if (state == State.DOWNLOADING || state == State.INSTALLING) return
        val app = ctx.applicationContext
        if (availableCode == 0L) availableCode = installedCode(app)
        state = State.DOWNLOADING
        thread(name = "update-install") {
            try {
                val apk = File(app.cacheDir, "update.apk")
                httpDownload(BASE + "ava-remote-dealer.apk?v=$availableCode", apk)
                state = State.INSTALLING
                main.post {
                    try {
                        val uri = Uri.parse("content://${app.packageName}.apk/update.apk")
                        val i = Intent(Intent.ACTION_VIEW)
                            .setDataAndType(uri, "application/vnd.android.package-archive")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                        app.startActivity(i)
                        lastCheck = System.currentTimeMillis()
                        state = State.AVAILABLE
                        message = null
                    } catch (e: Exception) {
                        state = State.FAILED
                        message = "Couldn't open the installer (${e.message})"
                    }
                }
            } catch (e: Exception) {
                state = State.FAILED
                message = "Update failed (${e.message})"
            }
        }
    }

    private fun open(url: String): HttpURLConnection {
        var u = URL(url)
        repeat(5) {
            val c = u.openConnection() as HttpURLConnection
            c.connectTimeout = 15000
            c.readTimeout = 30000
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", "AvaRemoteDealer")
            val code = c.responseCode
            if (code in 300..399) {
                val loc = c.getHeaderField("Location") ?: throw IllegalStateException("bad redirect")
                c.disconnect()
                u = URL(u, loc)
                if (u.protocol != "https") throw IllegalStateException("insecure redirect")
                return@repeat
            }
            if (code != 200) throw IllegalStateException("HTTP $code")
            return c
        }
        throw IllegalStateException("too many redirects")
    }

    private fun httpGetText(url: String): String = open(url).inputStream.bufferedReader().use { it.readText() }

    private fun httpDownload(url: String, dest: File) {
        open(url).inputStream.use { input -> dest.outputStream().use { input.copyTo(it) } }
    }
}
