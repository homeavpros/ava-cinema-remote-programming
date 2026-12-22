package com.homeavpros.avacompanion

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.Base64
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
import android.view.Window
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** One simple screen: turn on control once, then Start/Stop sharing. Shows the pairing PIN. */
class MainActivity : Activity() {

    private val REQUEST_CAPTURE = 1
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var shareStatus: TextView
    private lateinit var shareButton: Button
    private lateinit var pinText: TextView
    private lateinit var errorText: TextView
    private lateinit var updateStatus: TextView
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

    // Pages: the main page, the Options menu, and the pages it opens
    private val pages = HashMap<String, View>()
    private var page = "main"
    private lateinit var bottomBar: LinearLayout
    private lateinit var accessMenuButton: Button
    private lateinit var shareAccessHint: TextView
    private lateinit var dealerCard: View
    private lateinit var dealerNameText: TextView
    private lateinit var dealerPhoneText: TextView
    private lateinit var dealerEmailText: TextView
    private lateinit var dealerWebsiteText: TextView
    private lateinit var dealerLogo: ImageView
    private lateinit var qrCard: View
    private lateinit var qrImage: ImageView
    private var lastQrVcard: String = ""
    private lateinit var keyboardMenuButton: Button
    private lateinit var reachableMenuButton: Button
    private lateinit var batteryToneMenuButton: Button
    private lateinit var updatesMenuButton: Button

    private fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(24), dp(20), dp(24))
        setBackgroundColor(bg)
    }

    private fun scroll(col: View) = ScrollView(this).apply {
        setBackgroundColor(bg)
        isFillViewport = true
        addView(col)
    }

    /** Top of every page opened from Options: a Back button and a title. */
    private fun subPage(title: String, backTo: String): LinearLayout {
        val col = column()
        col.addView(TextView(this).apply {
            text = "‹  Back"
            textSize = 16f
            setTextColor(accent)
            setPadding(0, dp(4), dp(24), dp(12))
            setOnClickListener { showPage(backTo) }
        })
        col.addView(label(title, 22f, cText, bold = true).apply { setPadding(0, 0, 0, dp(16)) })
        return col
    }

    private fun showPage(name: String) {
        page = name
        for ((k, v) in pages) v.visibility = if (k == name) View.VISIBLE else View.GONE
        bottomBar.visibility = if (name == "main") View.VISIBLE else View.GONE
        (pages[name] as? ScrollView)?.scrollTo(0, 0)
        refresh()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when (page) {
            "main" -> @Suppress("DEPRECATION") super.onBackPressed()
            "options" -> showPage("main")
            else -> showPage("options")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bg
        window.navigationBarColor = bg

        // ---------- Main page ----------
        val column = column()
        column.addView(label("AVA Remote Companion", 22f, cText, bold = true))
        column.addView(label("Lets your remote agent access this remote to help set it up and program it. No developer mode needed.", 14f, muted).apply {
            setPadding(0, dp(6), 0, dp(20))
        })


        // Share
        val card2 = card()
        card2.addView(label("Share the screen", 16f, cText, bold = true))
        shareStatus = label("", 14f, muted).apply { setPadding(0, dp(4), 0, dp(10)) }
        card2.addView(shareStatus)
        shareButton = button("Start") { toggleSharing() }
        card2.addView(shareButton)
        shareAccessHint = label("Control is off, so the computer can only watch. Turn it on in Options → Allow control.", 13f, amber).apply {
            setPadding(0, dp(10), 0, 0)
            setOnClickListener { showPage("access") }
        }
        card2.addView(shareAccessHint)
        column.addView(card2)

        // Pairing PIN
        val card3 = card()
        card3.addView(label("Pairing PIN", 16f, cText, bold = true))
        card3.addView(label("Please provide this to your support agent when asked.", 14f, muted).apply { setPadding(0, dp(4), 0, dp(8)) })
        pinText = label("", 34f, cText, bold = true).apply { letterSpacing = 0.2f; typeface = Typeface.MONOSPACE }
        card3.addView(pinText)
        card3.addView(button("Forget paired computers", primary = false) {
            AppState.forgetComputers(this)
            refresh()
        }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(10) })
        card3.addView(label("*Pressing this will disable certain remote services provided by your CI", 12f, amber).apply { setPadding(0, dp(8), 0, 0) })
        column.addView(card3)

        // Your installer (dealer) — shown only when the desktop app has sent contact info
        val cardDealer = card()
        cardDealer.addView(label("Your Installer", 16f, cText, bold = true))
        val dealerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        dealerLogo = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(64)).apply { rightMargin = dp(14) }
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
        }
        dealerRow.addView(dealerLogo)
        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        dealerNameText = label("", 15f, cText)
        dealerPhoneText = label("", 14f, muted).apply { setPadding(0, dp(2), 0, 0) }
        dealerEmailText = label("", 14f, muted).apply { setPadding(0, dp(2), 0, 0) }
        dealerWebsiteText = label("", 14f, muted).apply { setPadding(0, dp(2), 0, 0) }
        infoCol.addView(dealerNameText)
        infoCol.addView(dealerPhoneText)
        infoCol.addView(dealerEmailText)
        infoCol.addView(dealerWebsiteText)
        dealerRow.addView(infoCol)
        cardDealer.addView(dealerRow)
        cardDealer.addView(label("Tap to save to your contacts", 12.5f, accent).apply { setPadding(0, dp(10), 0, 0) })
        cardDealer.setOnClickListener { showInstallerDialog() }
        dealerCard = cardDealer
        column.addView(cardDealer)

        errorText = label("", 13f, amber).apply { setPadding(0, dp(12), 0, 0) }
        column.addView(errorText)
        column.addView(label("Published by Home AV Pros · Not affiliated with or endorsed by AVA.", 12f, Color.parseColor("#6D717C")).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, dp(4))
        })
        pages["main"] = scroll(column)

        // ---------- Options menu ----------
        val opts = subPage("Options", "main")
        accessMenuButton = menuButton("Allow control (once)") { showPage("access") }
        opts.addView(accessMenuButton)
        opts.addView(menuButton("Name this remote") { showPage("dealer") })
        updatesMenuButton = menuButton("Check for updates") { showPage("updates"); onUpdateButton() }
        opts.addView(updatesMenuButton)
        opts.addView(menuButton("Ashely's Control Code") { showPage("add"); makeAddCode() })
        opts.addView(menuButton("Use a different relay") { showPage("relay") })
        opts.addView(menuButton("Odds & Ends") { showPage("odds") })
        pages["options"] = scroll(opts)

        // ---------- Dealer page ----------
        val dealer = subPage("Name this remote", "options")
        dealer.addView(label("Name this remote and save it. The name shows on your computer, so you can recall this remote later (it appears under “Dealer Installed Remotes”).", 14f, muted).apply { setPadding(0, 0, 0, dp(12)) })
        val dealerName = EditText(this).apply {
            hint = "Remote name (e.g. Smith Theater)"
            setHintTextColor(Color.parseColor("#6D717C"))
            setTextColor(cText)
            textSize = 16f
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_WORDS
            background = GradientDrawable().apply { setColor(surface); cornerRadius = dp(10).toFloat(); setStroke(dp(1), Color.parseColor("#33FFFFFF")) }
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) }
            setText(AppState.remoteName(this@MainActivity) ?: "")
        }
        dealer.addView(dealerName)
        val dealerMsg = label("", 13f, green).apply { setPadding(0, dp(8), 0, 0) }
        dealer.addView(button("Save remote") {
            val n = dealerName.text.toString().trim()
            AppState.setRemoteName(this, n)
            dealerMsg.setTextColor(green)
            dealerMsg.text = if (n.isEmpty()) "Using the device's default name." else "Saved. Your computer will show \u201C$n\u201D under Dealer Installed Remotes."
            refresh()
        })
        dealer.addView(dealerMsg)
        dealer.tag = dealerName
        pages["dealer"] = scroll(dealer)


        // ---------- Odds & Ends page ----------
        val odds = subPage("Odds & Ends", "options")
        // Relay status (away-from-home connection)
        val cardRelay = card()
        cardRelay.addView(label("Relay status", 16f, cText, bold = true))
        relayStatus = label("", 14f, muted).apply { setPadding(0, dp(4), 0, 0) }
        cardRelay.addView(relayStatus)
        odds.addView(cardRelay)
        keyboardMenuButton = menuButton("Hide keyboard while connected") {
            AppState.setHideKeyboardWhenConnected(this, !AppState.hideKeyboardWhenConnected(this))
            refresh()
        }
        odds.addView(keyboardMenuButton)
        // Always reachable for support (keeps a background connection so the dealer can locate/connect)
        reachableMenuButton = menuButton("Keep reachable for support") {
            val turningOff = AppState.alwaysReachable(this)
            AppState.setAlwaysReachable(this, !turningOff)
            if (turningOff) ReachService.stopNow() else ReachService.ensure(this)
            refresh()
        }
        odds.addView(reachableMenuButton)
        val cardReach = card()
        cardReach.addView(label("When on, this remote stays signed in to the relay in the background so your computer can find it and play a locate tone even when no one has started sharing. Viewing the screen still needs someone to tap Start here. Leave on for installed remotes that stay powered.", 13f, muted))
        odds.addView(cardReach)
        // 10% Battery tone
        batteryToneMenuButton = menuButton("10% Battery tone") {
            val turningOff = AppState.batteryTone(this)
            AppState.setBatteryTone(this, !turningOff)
            if (turningOff) BatteryGuard.cancel(this) else BatteryGuard.start(this)
            refresh()
        }
        odds.addView(batteryToneMenuButton)
        val cardBatt = card()
        cardBatt.addView(label("When on, this remote beeps every 5 minutes once the battery is at or below 10% and it isn't charging, so it gets plugged in before it dies. A popup lets you mute it for 4 hours; plugging in stops it.", 13f, muted))
        odds.addView(cardBatt)
        // Save your Installer — a QR the customer scans to save the dealer as a contact
        val cardQr = card()
        cardQr.addView(label("Save your Installer", 16f, cText, bold = true))
        cardQr.addView(label("Save to your contacts", 13f, muted).apply { setPadding(0, dp(4), 0, dp(10)) })
        qrImage = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(180), dp(180)).apply { gravity = Gravity.CENTER_HORIZONTAL }
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.WHITE)
            val pad = dp(10); setPadding(pad, pad, pad, pad)
        }
        cardQr.addView(qrImage)
        cardQr.addView(label("Scan with your phone's camera to add your installer's contact.", 12f, muted).apply { setPadding(0, dp(10), 0, 0) })
        qrCard = cardQr
        odds.addView(cardQr)

        pages["odds"] = scroll(odds)

        // ---------- Updates page ----------
        val upd = subPage("Updates", "options")
        val card4 = card()
        updateStatus = label("", 15f, cText).apply { setPadding(0, 0, 0, dp(12)) }
        card4.addView(updateStatus)
        updateButton = button("Check for updates", primary = false) { onUpdateButton() }
        card4.addView(updateButton)
        upd.addView(card4)
        pages["updates"] = scroll(upd)

        // ---------- Allow control page ----------
        val acc = subPage("Allow control (once)", "options")
        acc.addView(label("Follow these steps once so your computer can tap and press buttons on this remote.", 14f, muted).apply { setPadding(0, 0, 0, dp(12)) })

        acc.addView(stepCard(
            "1 · Open Accessibility and find AVA Remote Companion",
            "Open Accessibility", { openAccessibilitySettings() }))
        acc.addView(stepCard(
            "2 · Tap the AVA Remote Companion switch. If a “Restricted setting” message pops up, close it, then come back here.",
            null, null))
        acc.addView(stepCard(
            "3 · Open your device's Apps list, then tap “AVA Remote Companion” to reach its App info page.",
            "Open Apps", { openAppsList() }))
        acc.addView(stepCard(
            "4 · Tap ⋮ (top right) → “Allow restricted settings”, then come back here. (The ⋮ only appears after step 2.)",
            null, null))
        acc.addView(stepCard(
            "5 · Open Accessibility again and turn the AVA Remote Companion switch on. It should work now.",
            "Open Accessibility", { openAccessibilitySettings() }))
        acc.addView(button("How this app uses Accessibility", primary = false) { showAccessibilityDialog() }
            .apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(8) })
        pages["access"] = scroll(acc)

        // ---------- Different relay page ----------
        val rel = subPage("Use a different relay", "options")
        rel.addView(label("This remote uses the built-in relay so your computer can reach it from anywhere. Only type an address here if you run your own relay. Leave it empty to use the built-in one.", 14f, muted).apply { setPadding(0, 0, 0, dp(12)) })
        relayInput = EditText(this).apply {
            hint = "Relay address (empty = built-in)"
            setHintTextColor(Color.parseColor("#6D717C"))
            setTextColor(cText)
            textSize = 15f
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            background = GradientDrawable().apply { setColor(surface); cornerRadius = dp(10).toFloat(); setStroke(dp(1), Color.parseColor("#33FFFFFF")) }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) }
            setText(RelayClient.relayUrl(this@MainActivity)?.takeIf { it != RelayClient.DEFAULT_RELAY }?.removePrefix("https://") ?: "")
        }
        rel.addView(relayInput)
        val relayMsg = label("", 13f, muted).apply { setPadding(0, dp(10), 0, 0) }
        rel.addView(button("Save") {
            var u = relayInput.text.toString().trim().trimEnd('/')
            if (u.isEmpty()) {
                RelayClient.clear(this)
                relayMsg.setTextColor(green); relayMsg.text = "Using the built-in relay."
            } else {
                if (!u.startsWith("http")) u = "https://$u"
                if (!u.startsWith("https://")) { relayMsg.setTextColor(amber); relayMsg.text = "The relay address must start with https://"; return@button }
                RelayClient.setRelayUrl(this, u)
                relayMsg.setTextColor(green); relayMsg.text = "Saved. Your computer needs the same relay address."
            }
            AppState.lastError = null
            refresh()
        })
        rel.addView(button("Use default relay", primary = false) {
            relayInput.setText("")
            RelayClient.clear(this)
            relayMsg.setTextColor(green); relayMsg.text = "Using the default (built-in) relay."
            AppState.lastError = null
            refresh()
        }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(8) })
        rel.addView(relayMsg)
        pages["relay"] = scroll(rel)

        // ---------- Add this remote to a computer page ----------
        val add = subPage("Ashely's Control Code", "options")
        add.addView(label("Give this code to your remote support agent so they can connect to this remote from off-site. The code expires after 15 minutes.", 14f, muted).apply { setPadding(0, 0, 0, dp(12)) })
        val addCard = card()
        addCodeText = label("", 15f, cText).apply { setTextIsSelectable(true) }
        addCard.addView(addCodeText)
        add.addView(addCard)
        addCodeButton = button("Make a new code", primary = false) { makeAddCode() }
        add.addView(addCodeButton)
        pages["add"] = scroll(add)

        // ---------- Bottom bar with the Options button ----------
        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(surface)
            setPadding(dp(20), dp(10), dp(20), dp(12))
            addView(button("Options", primary = false) { showPage("options") }.apply {
                text = "☰   Options"
            })
        }

        val content = android.widget.FrameLayout(this).apply { setBackgroundColor(bg) }
        for (v in pages.values) content.addView(v)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            addView(content, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(bottomBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        setContentView(root)
        showPage("main")

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
    }

    private val accessibilityDisclosure =
        "AVA Remote Companion uses Android's Accessibility service so an authorized technician can " +
        "operate this remote during a support session. When you turn it on, the app performs the taps, " +
        "swipes, scrolls, and button presses that your dealer's computer sends, so your remote can be set " +
        "up and controlled remotely. It reads on-screen content only to carry out those actions while " +
        "you're connected.\n\nThis is for remote AV support — it is not an accessibility aid for users " +
        "with disabilities. You choose whether to enable it, and you can turn it off anytime here in " +
        "Options or in Android Settings → Accessibility."

    /** Popup explaining the Accessibility service (opened from the Allow control page). */
    private fun showAccessibilityDialog() {
        val dlg = Dialog(this)
        val pad = dp(24)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        content.addView(label("How this app uses Accessibility", 18f, amber, bold = true))
        content.addView(label(accessibilityDisclosure, 14f, cText).apply { setPadding(0, dp(12), 0, dp(18)) })
        content.addView(button("Got it") { dlg.dismiss() })
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dlg.setContentView(ScrollView(this).apply { addView(content) })
        dlg.window?.setBackgroundDrawable(GradientDrawable().apply { setColor(surface); cornerRadius = dp(22).toFloat() })
        dlg.window?.setLayout((resources.displayMetrics.widthPixels * 0.9f).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT)
        dlg.show()
    }

    /** Popup with the "Save your Installer" QR, opened by tapping the Your Installer card. */
    private fun showInstallerDialog() {
        val vcard = DealerQr.vcard(this)
        if (vcard.isEmpty()) return
        val dlg = Dialog(this)
        val pad = dp(24)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad, pad, pad)
        }
        content.addView(label("Save your Installer", 18f, cText, bold = true))
        content.addView(label("Save to your contacts", 14f, muted).apply { setPadding(0, dp(4), 0, dp(16)) })
        content.addView(ImageView(this).apply {
            val sz = dp(240)
            layoutParams = LinearLayout.LayoutParams(sz, sz)
            setBackgroundColor(Color.WHITE)
            val p = dp(12); setPadding(p, p, p, p)
            setImageBitmap(DealerQr.bitmap(vcard, 640))
        })
        content.addView(label("Scan with your phone's camera to add your installer's contact.", 12.5f, muted).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, dp(18))
        })
        content.addView(button("Close") { dlg.dismiss() })
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dlg.setContentView(ScrollView(this).apply { addView(content) })
        dlg.window?.setBackgroundDrawable(GradientDrawable().apply { setColor(surface); cornerRadius = dp(22).toFloat() })
        dlg.window?.setLayout((resources.displayMetrics.widthPixels * 0.9f).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT)
        dlg.show()
    }

    /** Open Accessibility settings, with fallbacks. */
    private fun openAccessibilitySettings() {
        val tries = listOf(
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        for (i in tries) { try { startActivity(i); return } catch (_: Exception) {} }
        AppState.lastError = "Couldn't open Settings. Open it yourself: Settings → Accessibility → AVA Remote Companion."
        refresh()
    }

    /** The name shown for this remote (custom name, else the device name). */
    private fun deviceLabel(): String {
        AppState.remoteName(this)?.let { return it }
        val n = android.provider.Settings.Global.getString(contentResolver, "device_name")
        return if (!n.isNullOrBlank()) n else "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim()
    }

    /** Open the device's Apps list (not this app's page), so the user picks AVA Remote Companion. */
    private fun openAppsList() {
        val tries = listOf(
            Intent(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            Intent(Settings.ACTION_APPLICATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        for (i in tries) { try { startActivity(i); return } catch (_: Exception) {} }
        AppState.lastError = "Couldn't open Settings. Open it yourself: Settings → Apps → AVA Remote Companion."
        refresh()
    }

    /** One numbered step: instruction text, and (when given) a button that opens what's needed. */
    private fun stepCard(text: String, buttonLabel: String?, onClick: (() -> Unit)?): LinearLayout {
        val c = card()
        c.addView(label(text, 14f, cText).apply { setLineSpacing(dp(3).toFloat(), 1f) })
        if (buttonLabel != null && onClick != null) {
            c.addView(button(buttonLabel, primary = false) { onClick() }
                .apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(10) })
        }
        return c
    }

    private fun makeAddCode() {
        addCodeText.setTextColor(muted)
        addCodeText.text = "Making a code…"
        addCodeButton.isEnabled = false
        Thread {
            val result = try {
                val code = RelayClient.makeAddCode(this)
                "Give this code to your remote support agent:\n\n$code\n\nThey enter it on their computer under “Add remote with code”, then connect using the Pairing PIN from this app's main page.\n\nThe code expires after 15 minutes. Make a new one if it runs out." +
                    (if (!AppState.sharing) "\n\nKeep this remote sharing: tap Start on the main page." else "")
            } catch (e: Exception) {
                "Couldn't make a code: ${e.message}"
            }
            runOnUiThread {
                addCodeText.text = result
                addCodeText.setTextColor(if (result.startsWith("Couldn't")) amber else cText)
                addCodeButton.isEnabled = true
            }
        }.start()
    }

    /** A wide menu row: title on the left, an arrow on the right. */
    private fun menuButton(s: String, onClick: () -> Unit) = button(s, primary = false, onClick).apply {
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        setPadding(dp(16), 0, dp(16), 0)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(56)).apply { bottomMargin = dp(10) }
    }

    private val ticker = object : Runnable {
        override fun run() { refresh(); handler.postDelayed(this, 1000) }
    }

    override fun onResume() {
        super.onResume()
        AppState.appOpen = true
        handler.post(ticker)
        // Check for a new version each time the app is opened (installs it if allowed and not sharing)
        Updater.check(this, autoInstall = true)
        // Keep the remote reachable in the background when enabled and not already sharing
        ReachService.ensure(this)
        // Make sure the low-battery watch is scheduled
        BatteryGuard.start(this)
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
    override fun onPause() { super.onPause(); AppState.appOpen = false; handler.removeCallbacks(ticker) }

    private fun decodeLogo(dataUrl: String): Bitmap? {
        if (dataUrl.isEmpty()) return null
        return try {
            val b64 = dataUrl.substringAfter(",", dataUrl)
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Exception) { null }
    }

    private fun refresh() {
        val accessOn = isAccessibilityOn()
        accessMenuButton.text = "Allow control (once)   ·   " + (if (accessOn) "On" else "Off")
        accessMenuButton.setTextColor(if (accessOn) green else amber)
        shareAccessHint.visibility = if (accessOn) View.GONE else View.VISIBLE
        val hideKb = AppState.hideKeyboardWhenConnected(this)
        keyboardMenuButton.text = "Hide keyboard while connected   ·   " + (if (hideKb) "On" else "Off")
        keyboardMenuButton.setTextColor(if (hideKb) green else muted)
        val reachable = AppState.alwaysReachable(this)
        reachableMenuButton.text = "Keep reachable for support   ·   " + (if (reachable) "On" else "Off")
        reachableMenuButton.setTextColor(if (reachable) green else muted)
        val battTone = AppState.batteryTone(this)
        batteryToneMenuButton.text = "10% Battery tone   ·   " + (if (battTone) "On" else "Off")
        batteryToneMenuButton.setTextColor(if (battTone) green else muted)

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

        val hasDealer = AppState.hasDealer(this)
        dealerCard.visibility = if (hasDealer) View.VISIBLE else View.GONE
        if (hasDealer) {
            val n = AppState.dealerName(this); val p = AppState.dealerPhone(this)
            val e = AppState.dealerEmail(this); val w = AppState.dealerWebsite(this)
            dealerNameText.text = n; dealerNameText.visibility = if (n.isNotEmpty()) View.VISIBLE else View.GONE
            dealerPhoneText.text = p; dealerPhoneText.visibility = if (p.isNotEmpty()) View.VISIBLE else View.GONE
            dealerEmailText.text = e; dealerEmailText.visibility = if (e.isNotEmpty()) View.VISIBLE else View.GONE
            dealerWebsiteText.text = w; dealerWebsiteText.visibility = if (w.isNotEmpty()) View.VISIBLE else View.GONE
            val bmp = decodeLogo(AppState.dealerLogo(this))
            if (bmp != null) { dealerLogo.setImageBitmap(bmp); dealerLogo.visibility = View.VISIBLE }
            else { dealerLogo.setImageDrawable(null); dealerLogo.visibility = View.GONE }
        }
        // "Save your Installer" QR — only when there's contact info to share
        val vcard = DealerQr.vcard(this)
        if (vcard.isNotEmpty()) {
            qrCard.visibility = View.VISIBLE
            if (vcard != lastQrVcard) {
                lastQrVcard = vcard
                qrImage.setImageBitmap(DealerQr.bitmap(vcard, 512))
            }
        } else {
            qrCard.visibility = View.GONE
            lastQrVcard = ""
            qrImage.setImageDrawable(null)
        }
        errorText.text = AppState.lastError?.let { "Problem: $it" } ?: ""


        val relayUrl = RelayClient.relayUrl(this)
        val relayOnline = AppState.sharing && RelayClient.state == "Connected"
        relayStatus.text = if (relayOnline) {
            "● Online — your computer can reach this remote from anywhere." +
                (if (relayUrl != null && relayUrl != RelayClient.DEFAULT_RELAY) "\nRelay: ${relayUrl.removePrefix("https://")}" else "")
        } else {
            "● Offline — " + when {
                !AppState.sharing -> "tap Start on the main page to go online."
                RelayClient.state == "Connecting" || RelayClient.state == "Reconnecting" -> "connecting…"
                else -> RelayClient.state
            }
        }
        relayStatus.setTextColor(if (relayOnline) green else muted)

        val current = "Version ${Updater.installedName(this)}"
        updateStatus.text = when (Updater.state) {
            Updater.State.CHECKING -> "$current · checking…"
            Updater.State.UP_TO_DATE -> "$current · up to date"
            Updater.State.AVAILABLE -> if (Updater.canInstall(this))
                "Version ${Updater.availableName} is available."
            else "Version ${Updater.availableName} is available. Allow this app to install updates (once)."
            Updater.State.DOWNLOADING -> "Downloading version ${Updater.availableName}…"
            Updater.State.INSTALLING -> "Installing… tap Install on screen (and “Install anyway” if Play Protect warns)."
            Updater.State.FAILED -> "$current · ${Updater.message ?: "update check failed"}"
            Updater.State.IDLE -> current
        }
        updateButton.text = when {
            Updater.state == Updater.State.AVAILABLE && !Updater.canInstall(this) -> "Allow updates"
            Updater.state == Updater.State.AVAILABLE -> "Update now"
            else -> "Check for updates"
        }
        updateButton.isEnabled = Updater.state != Updater.State.DOWNLOADING && Updater.state != Updater.State.INSTALLING
        updatesMenuButton.text = if (Updater.state == Updater.State.AVAILABLE)
            "Check for updates   ·   Update available" else "Check for updates   ·   Version ${Updater.installedName(this)}"
        updatesMenuButton.setTextColor(if (Updater.state == Updater.State.AVAILABLE) accent else cText)
    }

    private fun toggleSharing() {
        if (AppState.sharing) {
            startService(Intent(this, StreamService::class.java).setAction(StreamService.ACTION_STOP))
            handler.postDelayed({ refresh() }, 300)
            return
        }
        // Hand the TCP port over before the consent dialog, so it's free when the stream service binds
        ReachService.stopNow()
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
            ReachService.resume(this)   // bring reachability back; we didn't start sharing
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
