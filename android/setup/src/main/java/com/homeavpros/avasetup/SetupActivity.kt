package com.homeavpros.avasetup

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Installs AVA Remote Companion the way an app store does (a "session" install).
 * On Android 13+, apps installed from a downloaded file get "Restricted setting" and can't
 * turn on their accessibility option. Installed by this app, the companion isn't restricted.
 */
class SetupActivity : Activity() {

    companion object {
        const val COMPANION = "com.homeavpros.avacompanion"
        const val APK_URL = "https://github.com/homeavpros/ava-cinema-remote-programming/releases/download/companion-latest/ava-remote-companion.apk"
        @Volatile var status: String = ""
        @Volatile var busy = false
        @Volatile var installed = false
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var step1: TextView
    private lateinit var step2: TextView
    private lateinit var step3: TextView
    private lateinit var allowBtn: Button
    private lateinit var removeBtn: Button
    private lateinit var installBtn: Button
    private lateinit var openBtn: Button
    private lateinit var statusText: TextView

    private val bg = Color.parseColor("#0B0C0F")
    private val surface = Color.parseColor("#141519")
    private val cText = Color.parseColor("#F2F3F5")
    private val muted = Color.parseColor("#A4A8B3")
    private val accent = Color.parseColor("#6E7BFF")
    private val green = Color.parseColor("#3DDC84")
    private val amber = Color.parseColor("#F5B544")

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(28))
            setBackgroundColor(bg)
        }
        col.addView(label("AVA Remote Setup", 22f, cText, bold = true))
        col.addView(label("Installs AVA Remote Companion so its “Allow control” switch isn’t blocked as a “Restricted setting”.", 14f, muted).apply {
            setPadding(0, dp(6), 0, dp(20))
        })

        val c1 = card()
        step1 = label("", 15f, cText, bold = true)
        c1.addView(step1)
        allowBtn = button("Allow installs (once)") {
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
        }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(10) }
        c1.addView(allowBtn)
        col.addView(c1)

        val c2 = card()
        step2 = label("", 15f, cText, bold = true)
        c2.addView(step2)
        removeBtn = button("Remove the old copy") {
            @Suppress("DEPRECATION")
            startActivity(Intent(Intent.ACTION_UNINSTALL_PACKAGE, Uri.parse("package:$COMPANION")))
        }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(10) }
        c2.addView(removeBtn)
        col.addView(c2)

        val c3 = card()
        step3 = label("", 15f, cText, bold = true)
        c3.addView(step3)
        installBtn = button("Install AVA Remote Companion") { install() }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(10) }
        c3.addView(installBtn)
        openBtn = button("Open AVA Remote Companion") {
            packageManager.getLaunchIntentForPackage(COMPANION)?.let { startActivity(it) }
        }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(10) }
        c3.addView(openBtn)
        col.addView(c3)

        statusText = label("", 14f, amber).apply { setPadding(0, dp(8), 0, 0) }
        col.addView(statusText)
        col.addView(label("Published by Home AV Pros · Not affiliated with or endorsed by AVA.", 12f, Color.parseColor("#6D717C")).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(20), 0, 0)
        })
        setContentView(ScrollView(this).apply { setBackgroundColor(bg); addView(col) })
    }

    private val ticker = object : Runnable { override fun run() { refresh(); handler.postDelayed(this, 700) } }
    override fun onResume() { super.onResume(); handler.post(ticker) }
    override fun onPause() { super.onPause(); handler.removeCallbacks(ticker) }

    private fun companionInstalled() = try { packageManager.getPackageInfo(COMPANION, 0); true } catch (_: PackageManager.NameNotFoundException) { false }

    private fun refresh() {
        val canInstall = packageManager.canRequestPackageInstalls()
        val present = companionInstalled()
        if (!present && !busy) installed = false

        step1.text = if (canInstall) "1 · Allow installs  ✓" else "1 · Allow installs: tap below and turn on “Allow from this source”, then press Back"
        step1.setTextColor(if (canInstall) green else cText)
        allowBtn.visibility = if (canInstall) android.view.View.GONE else android.view.View.VISIBLE

        val needsRemove = present && !installed
        step2.text = if (needsRemove) "2 · Remove the old copy: it was installed from a download, so it stays restricted. Tap below and confirm. (Your computer will ask for the new PIN once.)"
            else "2 · Remove the old copy  ✓"
        step2.setTextColor(if (needsRemove) cText else green)
        removeBtn.visibility = if (needsRemove) android.view.View.VISIBLE else android.view.View.GONE

        step3.text = when {
            installed && present -> "3 · Installed  ✓  Open it, go to Options → Allow control and switch it on. The switch won’t be grayed out now."
            else -> "3 · Install AVA Remote Companion"
        }
        step3.setTextColor(if (installed && present) green else cText)
        installBtn.visibility = if (installed && present) android.view.View.GONE else android.view.View.VISIBLE
        installBtn.isEnabled = canInstall && !needsRemove && !busy
        installBtn.alpha = if (installBtn.isEnabled) 1f else 0.45f
        openBtn.visibility = if (installed && present) android.view.View.VISIBLE else android.view.View.GONE
        statusText.text = status
    }

    private fun install() {
        if (busy) return
        busy = true
        status = "Downloading AVA Remote Companion…"
        val app = applicationContext
        thread(name = "install") {
            try {
                val apk = File(cacheDir, "companion.apk")
                download(APK_URL, apk)
                status = "Installing… confirm on screen if Android asks."
                val installer = packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setAppPackageName(COMPANION)
                if (Build.VERSION.SDK_INT >= 33) params.setPackageSource(PackageInstaller.PACKAGE_SOURCE_STORE)
                val id = installer.createSession(params)
                installer.openSession(id).use { s ->
                    s.openWrite("base.apk", 0, apk.length()).use { out ->
                        apk.inputStream().use { it.copyTo(out) }
                        s.fsync(out)
                    }
                    val pi = PendingIntent.getBroadcast(app, id, Intent(app, InstallResultReceiver::class.java),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                    s.commit(pi.intentSender)
                }
            } catch (e: Exception) {
                status = "Couldn't install: ${e.message}. Check the internet connection and try again."
                busy = false
            }
        }
    }

    private fun download(url: String, dest: File) {
        var u = URL(url)
        repeat(6) {
            val c = u.openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 15000
            c.readTimeout = 30000
            when (c.responseCode) {
                in 300..399 -> { u = URL(u, c.getHeaderField("Location")); c.disconnect() }
                200 -> { c.inputStream.use { inp -> dest.outputStream().use { inp.copyTo(it) } }; return }
                else -> throw Exception("download failed (${c.responseCode})")
            }
        }
        throw Exception("too many redirects")
    }

    private fun label(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(16))
        background = GradientDrawable().apply { setColor(surface); cornerRadius = dp(14).toFloat() }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(12) }
    }

    private fun button(s: String, onClick: () -> Unit) = Button(this).apply {
        text = s; isAllCaps = false; textSize = 15f; setTextColor(Color.WHITE)
        background = GradientDrawable().apply { setColor(accent); cornerRadius = dp(10).toFloat() }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48))
        setOnClickListener { onClick() }
    }
}

class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm: Intent? = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
                confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)?.let { context.startActivity(it) }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                SetupActivity.installed = true
                SetupActivity.busy = false
                SetupActivity.status = ""
            }
            else -> {
                SetupActivity.busy = false
                SetupActivity.status = "Install didn't finish: " + (intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "cancelled") + ". Tap Install to try again."
            }
        }
    }
}
