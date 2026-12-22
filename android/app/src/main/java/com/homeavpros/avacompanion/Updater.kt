package com.homeavpros.avacompanion

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Keeps the companion app up to date from the repo's "companion-latest" GitHub release.
 * GitHub Actions publishes companion-version.json next to the APK. Android itself checks
 * that every update is signed with the same key as the installed app.
 */
object Updater {
    private const val BASE = "https://github.com/homeavpros/ava-cinema-remote-programming/releases/download/companion-latest/"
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

    /** Check for a newer build; if [autoInstall] and allowed, install it right away. */
    fun check(ctx: Context, autoInstall: Boolean, force: Boolean = false) {
        if (state == State.CHECKING || state == State.DOWNLOADING || state == State.INSTALLING) return
        if (!force && System.currentTimeMillis() - lastCheck < CHECK_EVERY_MS && state != State.IDLE) return
        lastCheck = System.currentTimeMillis()
        state = State.CHECKING
        val app = ctx.applicationContext
        thread(name = "update-check") {
            try {
                val json = JSONObject(httpGetText(BASE + "companion-version.json?t=" + System.currentTimeMillis()))
                val code = json.getLong("versionCode")
                if (code > installedCode(app)) {
                    availableCode = code
                    availableName = json.optString("versionName", code.toString())
                    state = State.AVAILABLE
                    if (autoInstall && canInstall(app) && !AppState.sharing) install(app)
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

    /**
     * Reinstall the latest build through Android's app-store style installer.
     * Apps installed this way aren't covered by "restricted settings", which may
     * unlock the Accessibility switch on devices that hide the unlock option.
     */
    fun reinstallAsStore(ctx: Context) {
        if (availableCode == 0L) availableCode = installedCode(ctx)
        install(ctx, storeMode = true)
    }

    const val SETUP_PACKAGE = "com.homeavpros.avasetup"
    @Volatile var setupStatus: String? = null

    /**
     * "Restricted setting" can't be cleared by updating this app. Install the small
     * AVA Remote Setup app (app-store style), which removes this copy and installs a fresh,
     * unrestricted one. Opens it when it's installed.
     */
    fun installSetup(ctx: Context) {
        val app = ctx.applicationContext
        ctx.packageManager.getLaunchIntentForPackage(SETUP_PACKAGE)?.let {
            ctx.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return
        }
        setupStatus = "Downloading AVA Remote Setup…"
        thread(name = "setup-install") {
            try {
                val apk = File(app.cacheDir, "setup.apk")
                httpDownload(BASE + "ava-remote-setup.apk?t=" + System.currentTimeMillis(), apk)
                setupStatus = "Installing AVA Remote Setup… confirm on screen if Android asks."
                val installer = app.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setAppPackageName(SETUP_PACKAGE)
                if (Build.VERSION.SDK_INT >= 33) params.setPackageSource(PackageInstaller.PACKAGE_SOURCE_STORE)
                val id = installer.createSession(params)
                installer.openSession(id).use { session ->
                    session.openWrite("base.apk", 0, apk.length()).use { out ->
                        apk.inputStream().use { it.copyTo(out) }
                        session.fsync(out)
                    }
                    val pi = PendingIntent.getBroadcast(app, 100000 + id,
                        Intent(app, UpdateReceiver::class.java).putExtra("setup", true),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                    session.commit(pi.intentSender)
                }
            } catch (e: Exception) {
                setupStatus = "Couldn't get AVA Remote Setup (${e.message})"
            }
        }
    }

    internal fun onSetupResult(ctx: Context, status: Int, msg: String?, confirm: Intent?) {
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION ->
                confirm?.let { ctx.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            PackageInstaller.STATUS_SUCCESS -> {
                setupStatus = null
                ctx.packageManager.getLaunchIntentForPackage(SETUP_PACKAGE)?.let {
                    try { ctx.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {
                        setupStatus = "AVA Remote Setup is installed. Open it from the app list."
                    }
                }
            }
            else -> setupStatus = "AVA Remote Setup didn't install: ${msg ?: "cancelled"}"
        }
    }

    // True after a silent install was refused (e.g. by the device's verifier), so we retry with a prompt.
    @Volatile private var plainInstall = false
    // Guards against a committed session that never reports back (some devices' verifiers hang on a
    // "quiet" store-style install): if no callback arrives we abandon it and fall back to a prompt.
    @Volatile private var pendingSessionId = -1
    @Volatile private var watchdogCtx: Context? = null
    @Volatile private var watchdogToken = 0
    private const val INSTALL_TIMEOUT_MS = 25_000L
    private const val USER_ACTION_TIMEOUT_MS = 120_000L

    private fun armWatchdog(app: Context, delay: Long) {
        watchdogCtx = app
        val myToken = ++watchdogToken
        main.postDelayed({ if (myToken == watchdogToken && state == State.INSTALLING) onInstallStall() }, delay)
    }
    private fun cancelWatchdog() { watchdogToken++ }

    private fun onInstallStall() {
        if (state != State.INSTALLING) return
        val app = watchdogCtx ?: return
        try { app.packageManager.packageInstaller.abandonSession(pendingSessionId) } catch (_: Exception) {}
        if (!plainInstall) {
            // The quiet attempt never answered — remember that, and retry with the confirmed installer.
            setQuietDisabled(app)
            plainInstall = true
            state = State.AVAILABLE
            message = null
            install(app)
        } else {
            state = State.FAILED
            message = "Update didn't finish. Tap Check for updates to try again."
        }
    }

    // Some devices' verifiers hang or refuse the "quiet" store-style install. Once we see that,
    // skip straight to the confirmed installer on later updates so they don't stall.
    private fun quietDisabled(ctx: Context) =
        ctx.getSharedPreferences("companion", Context.MODE_PRIVATE).getBoolean("quietInstallFails", false)
    private fun setQuietDisabled(ctx: Context) {
        ctx.getSharedPreferences("companion", Context.MODE_PRIVATE).edit().putBoolean("quietInstallFails", true).apply()
    }

    /**
     * Download the APK and hand it to Android's installer.
     *
     * Normal updates open the standard system installer (ACTION_VIEW on the APK via [ApkProvider]).
     * That flow shows Play Protect's warning inline with an "Install anyway" button — the
     * PackageInstaller session API instead suppressed that warning and hung on these devices.
     * [storeMode] (only the Accessibility "reinstall as store" action) uses the quiet session path.
     */
    fun install(ctx: Context, storeMode: Boolean = false) {
        if (state == State.DOWNLOADING || state == State.INSTALLING) return
        val app = ctx.applicationContext
        state = State.DOWNLOADING
        val tryQuiet = storeMode && !plainInstall && !quietDisabled(app)
        thread(name = "update-install") {
            try {
                val apk = File(app.cacheDir, "update.apk")
                httpDownload(BASE + "ava-remote-companion.apk?v=$availableCode", apk)

                if (!storeMode) { launchSystemInstaller(app); return@thread }

                state = State.INSTALLING
                // Arm before committing so a never-returning verifier can't leave us stuck.
                armWatchdog(app, INSTALL_TIMEOUT_MS)

                val installer = app.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setAppPackageName(app.packageName)
                if (tryQuiet) {
                    if (Build.VERSION.SDK_INT >= 33) params.setPackageSource(PackageInstaller.PACKAGE_SOURCE_STORE)
                    if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
                val sessionId = installer.createSession(params)
                pendingSessionId = sessionId
                installer.openSession(sessionId).use { session ->
                    session.openWrite("base.apk", 0, apk.length()).use { out ->
                        apk.inputStream().use { it.copyTo(out) }
                        session.fsync(out)
                    }
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                    val pi = PendingIntent.getBroadcast(app, sessionId, Intent(app, UpdateReceiver::class.java), flags)
                    session.commit(pi.intentSender)
                }
            } catch (e: Exception) {
                cancelWatchdog()
                state = State.FAILED
                message = "Update failed (${e.message})"
            }
        }
    }

    /** Open the standard system installer for the downloaded APK (Play Protect warning shows inline). */
    private fun launchSystemInstaller(app: Context) {
        state = State.INSTALLING
        main.post {
            try {
                val uri = Uri.parse("content://${app.packageName}.apk/update.apk")
                val i = Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                app.startActivity(i)
                // The system installer now owns the flow. Don't auto-reopen it on resume; let the
                // user confirm (incl. "Install anyway") or come back and tap Update again.
                lastCheck = System.currentTimeMillis()
                state = State.AVAILABLE
                message = null
            } catch (e: Exception) {
                state = State.FAILED
                message = "Couldn't open the installer (${e.message})"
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
            c.setRequestProperty("User-Agent", "AvaRemoteCompanion")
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

    internal fun onInstallResult(ctx: Context, status: Int, msg: String?, confirm: Intent?) {
        cancelWatchdog()   // a result arrived; stop the no-callback watchdog
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // Android wants the user to confirm this update
                confirm?.let { try { ctx.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {} }
                // Recover the UI if the user never acts on the confirm dialog.
                armWatchdog(ctx.applicationContext, USER_ACTION_TIMEOUT_MS)
            }
            PackageInstaller.STATUS_SUCCESS -> { state = State.UP_TO_DATE; plainInstall = false }
            else -> {
                // A silent/app-store install can be refused by the device's verifier
                // ("verification failure" / "install not allowed"). Retry with the normal
                // installer the user confirms, which gets past that on most remotes.
                val m = msg ?: "status $status"
                if (!plainInstall) {
                    setQuietDisabled(ctx.applicationContext)
                    plainInstall = true
                    state = State.AVAILABLE
                    message = null
                    install(ctx)
                } else {
                    state = State.FAILED
                    message = "Update failed: $m"
                }
            }
        }
    }
}

class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        val confirm: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
        }
        if (intent.getBooleanExtra("setup", false)) Updater.onSetupResult(context, status, msg, confirm)
        else Updater.onInstallResult(context, status, msg, confirm)
    }
}
