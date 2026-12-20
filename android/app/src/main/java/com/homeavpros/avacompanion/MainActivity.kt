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
import android.widget.EditText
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
    private lateinit var relayInput: EditText
    private lateinit var relayStatus: TextView
    private lateinit var addCodeText: TextView
    private lateinit var addCodeButton: Button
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
        column.addView(label("Lets the AVA Cinema Remote Companion Desktop app on your computer see and control this remote. No developer mode needed.", 14f, muted).apply {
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

        // Away from home (relay)
        val cardRelay = card()
        cardRelay.addView(label("Away from home", 16f, cText, bold = true))
        relayStatus = label("", 14f, muted).apply { setPadding(0, dp(4), 0, dp(8)) }
        cardRelay.addView(relayStatus)
        relayInput = EditText(this).apply {
            hint = "Built-in relay (type an address only to use a different one)"
            setHintTextColor(Color.parseColor("#6D717C"))
            setTextColor(cText)
            textSize = 15f
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            background = GradientDrawable().apply { setColor(bg); cornerRadius = dp(10).toFloat(); setStroke(dp(1), Color.parseColor("#33FFFFFF")) }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }
            setText(RelayClient.relayUrl(this@MainActivity)?.takeIf { it != RelayClient.DEFAULT_RELAY }?.removePrefix("https://") ?: "")
        }
        cardRelay.addView(relayInput)
        cardRelay.addView(button("Save relay address", primary = false) {
            var u = relayInput.text.toString().trim().trimEnd('/')
            if (u.isEmpty()) {
                RelayClient.clear(this)
            } else {
                if (!u.startsWith("http")) u = "https://$u"
                if (!u.startsWith("https://")) { AppState.lastError = "The relay address must start with https://"; refresh(); return@button }
                RelayClient.setRelayUrl(this, u)
                AppState.lastError = null
            }
            refresh()
        })
        addCodeText = label("", 13f, muted).apply { setPadding(0, dp(12), 0, dp(6)); setTextIsSelectable(true); visibility = View.GONE }
        cardRelay.addView(addCodeText)
        addCodeButton = button("Add this remote to a computer", primary = false) {
            addCodeText.visibility = View.VISIBLE
            addCodeText.setTextColor(muted)
            addCodeText.text = "Making a code…"
            Thread {
                val result = try {
                    val code = RelayClient.makeAddCode(this)
                    "On the computer, under Away from home → Add a remote with a code, type:\n\n$code\n\nValid for 15 minutes. Then click Open and enter the PIN below (Pairing PIN)."
                } catch (e: Exception) {
                    "Couldn't make a code: ${e.message}"
                }
                runOnUiThread {
                    addCodeText.text = result
                    addCodeText.setTextColor(if (result.startsWith("Couldn't")) amber else cText)
                }
            }.start()
        }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(8) }
        cardRelay.addView(addCodeButton)
        column.addView(cardRelay)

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
        handler.post(ticker)
        // Check for a new version each time the app is opened (installs it if allowed and not sharing)
        Updater.check(this, autoInstall = true)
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
            computer != null && computer.startsWith("127.") -> "✓ Connected to your computer through the relay (away from home)"
            computer != null -> "✓ Connected to computer $computer"
            else -> "Sharing. Waiting for your computer… (open AVA Cinema Remote Companion Desktop)" +
                (if (RelayClient.relayUrl(this) != null) "\nAway from home: ${RelayClient.state}" else "")
        }
        shareStatus.setTextColor(if (AppState.sharing) green else muted)
        shareButton.text = if (AppState.sharing) "Stop" else "Start"
        pinText.text = AppState.pin(this).chunked(3).joinToString(" ")
        errorText.text = AppState.lastError?.let { "Problem: $it" } ?: ""

        val relayUrl = RelayClient.relayUrl(this)
        relayStatus.text = when {
            relayUrl == null -> "Lets your computer reach this remote from anywhere."
            !AppState.sharing -> "Relay saved. It connects while sharing (tap Start above)."
            else -> "Relay: ${RelayClient.state}" +
                (if (relayUrl != RelayClient.DEFAULT_RELAY) "\nAddress: ${relayUrl.removePrefix("https://")}" else " (built in)") +
                "\n${RelayClient.summary()}"
        }
        relayStatus.setTextColor(if (AppState.sharing && RelayClient.state == "Connected") green else muted)
        addCodeButton.visibility = if (relayUrl != null) View.VISIBLE else View.GONE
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
