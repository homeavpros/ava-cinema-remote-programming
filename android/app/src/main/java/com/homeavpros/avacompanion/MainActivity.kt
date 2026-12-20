package com.homeavpros.avacompanion

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** One simple screen: turn on control once, then Start/Stop sharing. Shows the pairing PIN. */
class MainActivity : Activity() {

    private val REQUEST_CAPTURE = 1
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var accessStatus: TextView
    private lateinit var accessButton: Button
    private lateinit var restrictedHelp: TextView
    private lateinit var appInfoButton: Button
    private lateinit var fixButton: Button
    private lateinit var shareStatus: TextView
    private lateinit var shareButton: Button
    private lateinit var pinText: TextView
    private lateinit var errorText: TextView
    private lateinit var updateStatus: TextView
    private lateinit var screensText: TextView
    private lateinit var keysText: TextView
    private lateinit var tsStatus: TextView
    private lateinit var tsButton: Button
    private lateinit var tsLink: TextView
    private lateinit var tsQr: ImageView
    private lateinit var tsOpen: Button
    private var tsQrUrl: String? = null
    private lateinit var updateButton: Button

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

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(28))
            setBackgroundColor(bg)
        }
        column.addView(label("AVA Remote Companion", 22f, cText, bold = true))
        column.addView(label("Lets AVA Cinema Remote Programming on your computer see and control this remote. No developer mode needed.", 14f, muted).apply {
            setPadding(0, dp(6), 0, dp(20))
        })

        // Step 1: accessibility (once)
        val card1 = card()
        card1.addView(label("1 · Allow control (once)", 16f, cText, bold = true))
        accessStatus = label("", 14f, muted).apply { setPadding(0, dp(4), 0, dp(10)) }
        card1.addView(accessStatus)
        accessButton = button("Open Accessibility settings") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        card1.addView(accessButton)
        restrictedHelp = label(
            "Switch grayed out (“Restricted setting”)? Tap Fix restricted setting: the app reinstalls itself the way an app store would, then try the switch again. Or use Open app info → ⋮ → “Allow restricted settings” if your remote shows it.",
            13f, muted
        ).apply { setPadding(0, dp(12), 0, dp(8)) }
        card1.addView(restrictedHelp)
        appInfoButton = button("Open app info", primary = false) {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$packageName"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
        card1.addView(appInfoButton)
        fixButton = button("Fix restricted setting", primary = false) {
            if (!Updater.canInstall(this)) {
                AppState.lastError = "First allow this app to install apps (the switch on the next screen), then tap Fix again."
                startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, android.net.Uri.parse("package:$packageName"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } else {
                AppState.lastError = null
                if (AppState.sharing) startService(Intent(this, StreamService::class.java).setAction(StreamService.ACTION_STOP))
                Updater.reinstallAsStore(this)
            }
            refresh()
        }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(8) }
        card1.addView(fixButton)
        column.addView(card1)

        // Step 2: share
        val card2 = card()
        card2.addView(label("2 · Share the screen", 16f, cText, bold = true))
        shareStatus = label("", 14f, muted).apply { setPadding(0, dp(4), 0, dp(10)) }
        card2.addView(shareStatus)
        shareButton = button("Start") { toggleSharing() }
        card2.addView(shareButton)
        column.addView(card2)

        // PIN
        val card3 = card()
        card3.addView(label("Pairing PIN", 16f, cText, bold = true))
        card3.addView(label("Enter this on your computer the first time it connects.", 14f, muted).apply { setPadding(0, dp(4), 0, dp(8)) })
        pinText = label("", 34f, cText, bold = true).apply { letterSpacing = 0.2f; typeface = Typeface.MONOSPACE }
        card3.addView(pinText)
        card3.addView(button("Forget paired computers", primary = false) {
            AppState.forgetComputers(this)
            refresh()
        }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(10) })
        column.addView(card3)

        // Away from home (built-in Tailscale)
        val cardTs = card()
        cardTs.addView(label("Away from home", 16f, cText, bold = true))
        tsStatus = label("", 14f, muted).apply { setPadding(0, dp(4), 0, dp(10)) }
        cardTs.addView(tsStatus)
        tsQr = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(200), dp(200)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(8) }
            visibility = View.GONE
        }
        cardTs.addView(tsQr)
        tsLink = label("", 12f, muted).apply { setTextIsSelectable(true); visibility = View.GONE; setPadding(0, 0, 0, dp(8)) }
        cardTs.addView(tsLink)
        tsOpen = button("Open sign-in link here", primary = false) {
            tsQrUrl?.let {
                try { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(it)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                catch (_: Exception) { AppState.lastError = "No web browser on this remote. Scan the QR code with your phone instead." }
            }
        }.apply { visibility = View.GONE; (layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(8) }
        cardTs.addView(tsOpen)
        tsButton = button("Turn on", primary = false) { onTsButton() }
        cardTs.addView(tsButton)
        column.addView(cardTs)

        // Updates
        val card4 = card()
        card4.addView(label("Updates", 16f, cText, bold = true))
        updateStatus = label("", 14f, muted).apply { setPadding(0, dp(4), 0, dp(10)) }
        card4.addView(updateStatus)
        updateButton = button("Check for updates", primary = false) { onUpdateButton() }
        card4.addView(updateButton)
        column.addView(card4)

        // Screens (helps when the keypad doesn't show on the computer)
        val card5 = card()
        card5.addView(label("Screens", 16f, cText, bold = true))
        screensText = label("", 13f, muted).apply { setPadding(0, dp(4), 0, 0); setTextIsSelectable(true) }
        card5.addView(screensText)
        column.addView(card5)

        // Keypad test: shows what physical keypad buttons send
        val card6 = card()
        card6.addView(label("Keypad test", 16f, cText, bold = true))
        card6.addView(label("Press buttons on the remote's keypad. Each press shows here.", 13f, muted).apply { setPadding(0, dp(4), 0, dp(6)) })
        keysText = label("", 13f, cText).apply { setTextIsSelectable(true) }
        card6.addView(keysText)
        column.addView(card6)

        errorText = label("", 13f, amber).apply { setPadding(0, dp(12), 0, 0) }
        column.addView(errorText)

        setContentView(ScrollView(this).apply { setBackgroundColor(bg); addView(column) })

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
    }

    private val ticker = object : Runnable {
        override fun run() { refresh(); handler.postDelayed(this, 1000) }
    }

    override fun onResume() {
        super.onResume()
        TailscaleManager.start(this)
        handler.post(ticker)
        // Check for a new version each time the app is opened (installs it if allowed and not sharing)
        Updater.check(this, autoInstall = true)
    }

    private fun onTsButton() {
        TailscaleManager.clearCrash(this)
        TailscaleManager.setEnabled(this, !TailscaleManager.isEnabled(this))
        refresh()
    }

    private fun refreshTs() {
        val on = TailscaleManager.isEnabled(this)
        val st = TailscaleManager.status(this)
        val crash = if (on) TailscaleManager.crashReport(this) else null
        val state = st.optString("state")
        val url = st.optString("authURL")
        var showQr = false
        tsStatus.text = when {
            !on -> "Lets your computer reach this remote from anywhere, using built-in Tailscale (free). Nothing else to install."
            crash != null && state != "Running" -> "Tailscale stopped with an error. Please send this to support:\n\n$crash"
            state == "NeedsLogin" && url.isNotEmpty() -> { showQr = true; "Sign in to Tailscale: scan this with your phone (or open the link), and use the same account as on your computer." }
            state == "NeedsLogin" || state == "Starting" || state == "NoState" || state == "Stopped" -> "Starting Tailscale…"
            state == "NotRunning" -> "Tailscale isn't running. Tap Turn off, then Turn on to restart it."
            state == "NeedsMachineAuth" -> "Waiting for approval in your Tailscale admin console."
            state == "Running" -> "✓ On, as “${st.optString("name")}” (${st.optString("user")}). Your computer can reach this remote while it's sharing."
            state == "Error" -> "Problem: ${st.optString("error")}"
            else -> "Tailscale: $state"
        }
        tsStatus.setTextColor(if (on && state == "Running") green else muted)
        if (showQr && url != tsQrUrl) {
            tsQrUrl = url
            try { tsQr.setImageBitmap(TailscaleManager.qr(url, dp(200))) } catch (_: Exception) {}
            tsLink.text = url
        }
        tsQr.visibility = if (showQr) View.VISIBLE else View.GONE
        tsLink.visibility = if (showQr) View.VISIBLE else View.GONE
        tsOpen.visibility = if (showQr) View.VISIBLE else View.GONE
        tsButton.text = if (on) "Turn off" else "Turn on"
    }

    private fun onUpdateButton() {
        when {
            Updater.state == Updater.State.AVAILABLE && !Updater.canInstall(this) ->
                startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, android.net.Uri.parse("package:$packageName"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            Updater.state == Updater.State.AVAILABLE -> {
                if (AppState.sharing) startService(Intent(this, StreamService::class.java).setAction(StreamService.ACTION_STOP))
                Updater.install(this)
            }
            else -> Updater.check(this, autoInstall = true, force = true)
        }
        refresh()
    }
    override fun onPause() { super.onPause(); handler.removeCallbacks(ticker) }

    private fun refresh() {
        val accessOn = isAccessibilityOn()
        accessStatus.text = if (accessOn) "✓ On" else "Off. Tap below, find “AVA Remote Companion” and switch it on."
        accessStatus.setTextColor(if (accessOn) green else amber)
        accessButton.visibility = if (accessOn) View.GONE else View.VISIBLE
        restrictedHelp.visibility = if (accessOn) View.GONE else View.VISIBLE
        appInfoButton.visibility = if (accessOn) View.GONE else View.VISIBLE
        fixButton.visibility = if (accessOn) View.GONE else View.VISIBLE
        fixButton.isEnabled = Updater.state != Updater.State.DOWNLOADING && Updater.state != Updater.State.INSTALLING

        val computer = AppState.connectedComputer
        shareStatus.text = when {
            !AppState.sharing -> "Not sharing. Tap Start, then “Start now” on the next screen."
            computer != null -> "✓ Connected to computer $computer"
            else -> "Sharing. Waiting for your computer… (open AVA Cinema Remote Programming)"
        }
        shareStatus.setTextColor(if (AppState.sharing) green else muted)
        shareButton.text = if (AppState.sharing) "Stop" else "Start"
        pinText.text = AppState.pin(this).chunked(3).joinToString(" ")
        errorText.text = AppState.lastError?.let { "Problem: $it" } ?: ""

        refreshTs()
        keysText.text = if (AppState.recentKeys.isEmpty()) {
            if (isAccessibilityOn()) "(nothing yet)" else "Turn on control above first."
        } else AppState.recentKeys.joinToString("\n")
        screensText.text = try { Screens.describe(this) } catch (e: Exception) { "Couldn't list screens: ${e.message}" }

        val current = "Version ${Updater.installedName(this)}"
        updateStatus.text = when (Updater.state) {
            Updater.State.CHECKING -> "$current · checking…"
            Updater.State.UP_TO_DATE -> "$current · up to date"
            Updater.State.AVAILABLE -> if (Updater.canInstall(this))
                "Version ${Updater.availableName} is available."
            else "Version ${Updater.availableName} is available. Allow this app to install updates (once)."
            Updater.State.DOWNLOADING -> "Downloading version ${Updater.availableName}…"
            Updater.State.INSTALLING -> "Installing… confirm on screen if Android asks."
            Updater.State.FAILED -> "$current · ${Updater.message ?: "update check failed"}"
            Updater.State.IDLE -> current
        }
        updateButton.text = when {
            Updater.state == Updater.State.AVAILABLE && !Updater.canInstall(this) -> "Allow updates"
            Updater.state == Updater.State.AVAILABLE -> "Update now"
            else -> "Check for updates"
        }
        updateButton.isEnabled = Updater.state != Updater.State.DOWNLOADING && Updater.state != Updater.State.INSTALLING
    }

    private fun toggleSharing() {
        if (AppState.sharing) {
            startService(Intent(this, StreamService::class.java).setAction(StreamService.ACTION_STOP))
            handler.postDelayed({ refresh() }, 300)
            return
        }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQUEST_CAPTURE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            AppState.lastError = "Screen sharing wasn't allowed."
            refresh()
            return
        }
        val intent = Intent(this, StreamService::class.java)
            .putExtra(StreamService.EXTRA_RESULT_CODE, resultCode)
            .putExtra(StreamService.EXTRA_DATA, data)
        startForegroundService(intent)
        handler.postDelayed({ refresh() }, 500)
    }

    private fun isAccessibilityOn(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val me = ComponentName(this, ControlService::class.java)
        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabled)
        for (s in splitter) {
            val cn = ComponentName.unflattenFromString(s)
            if (cn != null && cn == me) return true
        }
        return false
    }

    // ---------- tiny UI helpers ----------

    private fun label(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(16))
        background = GradientDrawable().apply { setColor(surface); cornerRadius = dp(14).toFloat() }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = dp(12) }
    }

    private fun button(s: String, primary: Boolean = true, onClick: () -> Unit) = Button(this).apply {
        text = s
        isAllCaps = false
        textSize = 15f
        setTextColor(if (primary) Color.WHITE else cText)
        background = GradientDrawable().apply {
            setColor(if (primary) accent else Color.parseColor("#1B1D22"))
            cornerRadius = dp(10).toFloat()
        }
        gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48))
        setOnClickListener { onClick() }
    }
}
