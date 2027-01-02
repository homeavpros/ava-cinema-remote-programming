package com.homeavpros.avadealer

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Base64
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import kotlin.concurrent.thread

/**
 * The dealer-side control app: a native, relay-only port of the browser companion app.
 * Add remotes by their 8-character control code, see which are online, open one to view
 * and control it, and push dealer tools (installer info, Lost Remote Tone, 10% Battery
 * tone, Reachable) — all over the Cloudflare relay.
 */
class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private val REQUEST_LOGO = 42
    private val REQUEST_SENDFILE = 43
    private var pendingSendRoom: String? = null

    private val bg = Color.parseColor("#0B0C0F")
    private val surface = Color.parseColor("#141519")
    private val cText = Color.parseColor("#F2F3F5")
    private val muted = Color.parseColor("#A4A8B3")
    private val accent = Color.parseColor("#6E7BFF")
    private val green = Color.parseColor("#3DDC84")
    private val amber = Color.parseColor("#F5B544")
    private val red = Color.parseColor("#E5484D")

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private val pages = HashMap<String, View>()
    private var page = "devices"
    private lateinit var root: FrameLayout

    // devices page pieces
    private lateinit var onlineList: LinearLayout
    private lateinit var offlineList: LinearLayout
    private lateinit var onlineEmpty: TextView
    private lateinit var offlineHeader: TextView
    private lateinit var addCodeInput: EditText
    private lateinit var addCodeMsg: TextView
    private lateinit var relayMsg: TextView

    // relay page
    private lateinit var relayInput: EditText
    private lateinit var relayStatus: TextView

    // dealer page
    private lateinit var dNameInput: EditText
    private lateinit var dPhoneInput: EditText
    private lateinit var dEmailInput: EditText
    private lateinit var dWebsiteInput: EditText
    private lateinit var dLogoPreview: ImageView
    private lateinit var dealerSaveMsg: TextView
    private var logoDataUrl: String = ""

    // sync page
    private lateinit var syncStateLabel: TextView
    private lateinit var syncCodeField: EditText
    private lateinit var syncLinkedBox: LinearLayout
    private lateinit var syncUnlinkedBox: LinearLayout
    private lateinit var syncInput: EditText
    private lateinit var syncMsg: TextView

    // live page
    private lateinit var stage: FrameLayout
    private lateinit var liveTitle: TextView
    private lateinit var liveChip: TextView
    private var views: List<ScreenView> = emptyList()
    private var pendingPinView: ScreenView? = null

    private val statusState = HashMap<String, Relay.Status>()
    @Volatile private var probing = false

    // ---------- lifecycle ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = FrameLayout(this).apply { setBackgroundColor(bg) }
        pages["devices"] = buildDevicesPage()
        pages["relay"] = buildRelayPage()
        pages["dealer"] = buildDealerPage()
        pages["sync"] = buildSyncPage()
        pages["live"] = buildLivePage()
        for ((_, v) in pages) { v.visibility = View.GONE; root.addView(v) }
        setContentView(root)
        showPage("devices")
        renderRemotes()
        refreshRemotes()
        Updater.check(this)
    }

    override fun onResume() {
        super.onResume()
        Updater.check(this)
        if (page == "devices") refreshRemotes()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when (page) {
            "live" -> stopLive()
            "devices" -> @Suppress("DEPRECATION") super.onBackPressed()
            else -> showPage("devices")
        }
    }

    private fun showPage(name: String) {
        page = name
        for ((k, v) in pages) v.visibility = if (k == name) View.VISIBLE else View.GONE
        (pages[name] as? ScrollView)?.scrollTo(0, 0)
        if (name == "devices") { renderRemotes(); refreshRemotes() }
    }

    // ---------- UI helpers ----------

    private fun label(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color); if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(16))
        background = GradientDrawable().apply { setColor(surface); cornerRadius = dp(14).toFloat() }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = dp(12) }
    }

    private fun button(s: String, primary: Boolean = true, onClick: () -> Unit) = Button(this).apply {
        text = s; isAllCaps = false; textSize = 15f
        setTextColor(if (primary) Color.WHITE else cText)
        background = GradientDrawable().apply { setColor(if (primary) accent else Color.parseColor("#1B1D22")); cornerRadius = dp(10).toFloat() }
        gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48))
        setOnClickListener { onClick() }
    }

    private fun input(hint: String, type: Int = InputType.TYPE_CLASS_TEXT): EditText = EditText(this).apply {
        this.hint = hint; inputType = type
        setTextColor(cText); setHintTextColor(muted)
        background = GradientDrawable().apply { setColor(Color.parseColor("#1B1D22")); cornerRadius = dp(10).toFloat() }
        setPadding(dp(14), dp(12), dp(14), dp(12))
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = dp(10) }
    }

    private fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(24), dp(20), dp(24))
        setBackgroundColor(bg)
    }

    private fun scroll(col: View) = ScrollView(this).apply { setBackgroundColor(bg); isFillViewport = true; addView(col) }

    private fun backRow(title: String): LinearLayout {
        val col = column()
        col.addView(TextView(this).apply {
            text = "‹  Back"; textSize = 16f; setTextColor(accent)
            setPadding(0, dp(4), dp(24), dp(12)); setOnClickListener { showPage("devices") }
        })
        col.addView(label(title, 22f, cText, bold = true).apply { setPadding(0, 0, 0, dp(16)) })
        return col
    }

    // ---------- devices page ----------

    private fun buildDevicesPage(): View {
        val col = panelColumn()

        // Corner tools (refresh + options), right-aligned above the hero
        val cornerTools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        cornerTools.addView(TextView(this).apply {
            text = "⟳"; textSize = 20f; setTextColor(muted); setPadding(dp(10), dp(2), dp(10), dp(2))
            setOnClickListener { refreshRemotes(true) }
        })
        val gear = TextView(this).apply {
            text = "⚙  Options"; textSize = 14f; setTextColor(muted); setPadding(dp(8), dp(2), 0, dp(2))
        }
        gear.setOnClickListener { showOptionsMenu(gear) }
        cornerTools.addView(gear)
        col.addView(cornerTools)

        // Hero: gradient app-icon tile + title + subtitle, centered
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            setPadding(0, dp(8), 0, dp(24))
        }
        hero.addView(heroTile())
        hero.addView(label("AVA Cinema Remote", 22f, cText, bold = true).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(14), 0, dp(6))
        })
        hero.addView(label("Connect to and manage your installed remotes.", 14f, muted).apply { gravity = Gravity.CENTER })
        col.addView(hero)

        col.addView(sectionLabel("ONLINE REMOTES"))
        onlineEmpty = label("", 13f, muted).apply { setPadding(0, 0, 0, dp(8)) }
        col.addView(onlineEmpty)
        onlineList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(onlineList)

        offlineHeader = sectionLabel("DEALER INSTALLED")
        col.addView(offlineHeader)
        offlineList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(offlineList)

        relayMsg = label("", 13f, muted).apply { setPadding(0, dp(4), 0, dp(12)) }
        col.addView(relayMsg)

        // Add a remote
        val add = card()
        add.addView(label("Add a remote", 16f, cText, bold = true))
        add.addView(label("Enter the 8-character code from the remote's companion app (Options ▸ Ashely's Control Code).", 13f, muted).apply { setPadding(0, dp(4), 0, dp(10)) })
        addCodeInput = input("Code, e.g. K7QM-2XPA", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS)
        add.addView(addCodeInput)
        addCodeMsg = label("", 13f, muted).apply { setPadding(0, 0, 0, dp(8)) }
        add.addView(addCodeMsg)
        add.addView(button("Add remote") { addByCode() })
        col.addView(add)

        // Legend (colour key), like the desktop footer
        col.addView(legend())

        col.addView(label("Installer info, Dealer Sync, relay and updates are in ⚙ Options (top right).", 12f, Color.parseColor("#6D717C")).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(14), 0, 0)
        })

        // Layer the content panel over the background photo, like the desktop
        val page = FrameLayout(this).apply {
            setBackgroundColor(bg)
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        }
        page.addView(ImageView(this).apply {
            setImageResource(R.drawable.ava_bg)
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        })
        page.addView(scroll(col).apply { setBackgroundColor(Color.TRANSPARENT) })
        return page
    }

    // A vertical panel that fades from the photo (top) into near-black, echoing the desktop's radial fade.
    private fun panelColumn() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(22), dp(20), dp(22), dp(28))
        background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.parseColor("#B8060709"), Color.parseColor("#F0060709"), Color.parseColor("#FF060709"))
        )
    }

    // The blue gradient rounded-square icon tile with the remote glyph (matches the desktop hero).
    private fun heroTile(): View {
        val size = dp(58)
        val tile = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(size, size)
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#7F8BFF"), Color.parseColor("#4B55D6"))
            ).apply { cornerRadius = dp(17).toFloat() }
        }
        tile.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_remote)
            val pad = dp(15); setPadding(pad, pad, pad, pad)
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        })
        return tile
    }

    // Small uppercase letter-spaced section heading, like the desktop's sectionHead.
    private fun sectionLabel(text: String) = TextView(this).apply {
        setText(text); textSize = 11.5f; setTextColor(Color.parseColor("#6D717C"))
        letterSpacing = 0.09f; setTypeface(typeface, Typeface.BOLD)
        setPadding(dp(2), dp(18), 0, dp(10))
    }

    private fun legendDot(color: Int, text: String) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setPadding(0, 0, dp(16), 0)
        addView(TextView(this@MainActivity).apply { setText("●"); setTextColor(color); textSize = 11f; setPadding(0, 0, dp(6), 0) })
        addView(label(text, 12f, Color.parseColor("#6D717C")))
    }

    private fun legend() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
        setPadding(0, dp(26), 0, 0)
        addView(legendDot(green, "Sharing"))
        addView(legendDot(amber, "Open / reachable"))
        addView(legendDot(red, "Offline"))
    }

    // The Options menu off the gear, mirroring the desktop's Options dropdown.
    private fun showOptionsMenu(anchor: View) {
        val pm = PopupMenu(this, anchor)
        pm.menu.add("Check for updates")
        pm.menu.add("Dealer Sync")
        pm.menu.add("Use a different relay")
        pm.menu.add("Installer info")
        pm.setOnMenuItemClickListener { item ->
            when (item.title.toString()) {
                "Check for updates" -> checkUpdatesInteractive()
                "Dealer Sync" -> { renderSyncPage(); showPage("sync") }
                "Use a different relay" -> showPage("relay")
                "Installer info" -> { loadDealerFields(); showPage("dealer") }
            }
            true
        }
        pm.show()
    }

    private fun checkUpdatesInteractive() {
        Toast.makeText(this, "Checking for updates…", Toast.LENGTH_SHORT).show()
        Updater.check(this, force = true)
        var tries = 0
        val r = object : Runnable {
            override fun run() {
                when (Updater.state) {
                    Updater.State.AVAILABLE -> AlertDialog.Builder(this@MainActivity)
                        .setTitle("Update available")
                        .setMessage("Version ${Updater.availableName} is available. Installed: ${try { Updater.installedName(this@MainActivity) } catch (_: Exception) { "" }}.")
                        .setPositiveButton("Update now") { _, _ -> Updater.install(this@MainActivity) }
                        .setNegativeButton("Later", null).show()
                    Updater.State.UP_TO_DATE -> Toast.makeText(this@MainActivity, "You're up to date.", Toast.LENGTH_SHORT).show()
                    Updater.State.FAILED -> Toast.makeText(this@MainActivity, Updater.message ?: "Update check failed.", Toast.LENGTH_LONG).show()
                    else -> if (tries++ < 12) { handler.postDelayed(this, 600); return }
                }
            }
        }
        handler.postDelayed(r, 600)
    }

    // ---------- device rows ----------

    private fun renderRemotes() {
        if (!::onlineList.isInitialized) return
        onlineList.removeAllViews()
        offlineList.removeAllViews()
        val remotes = Store.remoteList(this)

        val online = remotes.filter { Relay.online(statusState[it.optString("room")]) }
        val rest = remotes.filter { !Relay.online(statusState[it.optString("room")]) }

        onlineEmpty.visibility = View.GONE
        if (remotes.isEmpty()) {
            onlineEmpty.visibility = View.VISIBLE
            onlineEmpty.text = "No remotes added yet. Use “Add a remote” below with the code from the remote's companion app."
        } else if (online.isEmpty()) {
            onlineEmpty.visibility = View.VISIBLE
            onlineEmpty.text = "No remotes online right now. Open the companion app on the remote (and tap Start to view its screen)."
        }
        for (r in online) onlineList.addView(onlineRow(r))

        offlineHeader.visibility = if (rest.isEmpty()) View.GONE else View.VISIBLE
        for (r in rest) offlineList.addView(offlineRow(r))

        relayMsg.text = when {
            remotes.isEmpty() -> ""
            rest.isEmpty() -> "All your remotes are online."
            else -> ""
        }
    }

    private fun rowCard() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(14), dp(12), dp(12), dp(12))
        background = GradientDrawable().apply {
            setColor(surface); cornerRadius = dp(14).toFloat()
            setStroke(dp(1), Color.parseColor("#22FFFFFF"))
        }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = dp(8) }
    }

    // A 40dp rounded tile holding the remote glyph, with a status dot in the corner (like .deviceIcon).
    private fun deviceIcon(dotColor: Int): View {
        val size = dp(42)
        val wrap = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(size, size).apply { rightMargin = dp(13) }
        }
        wrap.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_remote); setColorFilter(muted)
            val p = dp(10); setPadding(p, p, p, p)
            background = GradientDrawable().apply { setColor(Color.parseColor("#1B1D22")); cornerRadius = dp(12).toFloat() }
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        })
        wrap.addView(View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(dotColor); setStroke(dp(2), surface)
            }
            layoutParams = FrameLayout.LayoutParams(dp(13), dp(13), Gravity.END or Gravity.BOTTOM)
        })
        return wrap
    }

    private fun optionsDots(rem: org.json.JSONObject) = TextView(this).apply {
        text = "⋮"; textSize = 20f; setTextColor(muted); setPadding(dp(10), dp(4), dp(10), dp(4))
        setOnClickListener { dealerOptions(this, rem) }
    }

    private fun onlineRow(rem: org.json.JSONObject): View {
        val room = rem.optString("room")
        val s = statusState[room]
        val row = rowCard()
        row.addView(deviceIcon(if (s?.sharing == true) green else amber))
        val tcol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        tcol.addView(label(rem.optString("name"), 15f, cText, bold = true))
        tcol.addView(label(if (s?.sharing == true) "Online through the relay" else "App open · not sharing", 12.5f, Color.parseColor("#6D717C")))
        row.addView(tcol)
        row.addView(optionsDots(rem))
        row.addView(button("Open") { openRemote(room) }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(84), dp(44))
        })
        return row
    }

    private fun offlineRow(rem: org.json.JSONObject): View {
        val room = rem.optString("room")
        val s = statusState[room]
        val reachable = Relay.reachableOnly(s)
        val row = rowCard()
        row.addView(deviceIcon(if (reachable) amber else red))
        val tcol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        tcol.addView(label(rem.optString("name"), 15f, cText, bold = true))
        tcol.addView(label(if (reachable) "Reachable · not sharing" else "Offline", 12.5f, Color.parseColor("#6D717C")))
        row.addView(tcol)
        row.addView(optionsDots(rem))
        return row
    }

    /** The per-remote menu: Lost Remote Tone, 10% Battery tone, Reachable, push installer info, remove. */
    private fun dealerOptions(anchor: View, rem: org.json.JSONObject) {
        val room = rem.optString("room")
        val base = Store.relayBase(this)
        val reachOn = rem.optBoolean("reachable", true)
        val battOn = rem.optBoolean("batteryTone", true)
        val pm = PopupMenu(this, anchor)
        pm.menu.add("Lost Remote Tone")
        pm.menu.add(if (battOn) "10% Battery tone: On" else "10% Battery tone: Off")
        pm.menu.add(if (reachOn) "Reachable: On" else "Reachable: Off")
        if (Store.hasDealer(this)) pm.menu.add("Push my installer info")
        pm.menu.add("Send a file…")
        pm.menu.add("Remove remote")
        pm.setOnMenuItemClickListener { item ->
            when (item.title.toString()) {
                "Lost Remote Tone" -> runAction("Beeping…") { Relay.sendTone(this, base, room) }
                "10% Battery tone: On", "10% Battery tone: Off" ->
                    runAction("Saving…") { Relay.sendBatteryTone(this, base, room, !battOn) }
                "Reachable: On", "Reachable: Off" ->
                    runAction("Saving…") { Relay.sendReachable(this, base, room, !reachOn) }
                "Push my installer info" -> runAction("Sending…") { Relay.sendDealer(this, base, room) }
                "Send a file…" -> startSendFile(room)
                "Remove remote" -> confirmRemove(room, rem.optString("name"))
            }
            true
        }
        pm.show()
    }

    private fun runAction(busy: String, block: () -> Unit) {
        Toast.makeText(this, busy, Toast.LENGTH_SHORT).show()
        thread {
            val err = try { block(); null } catch (e: Exception) { e.message ?: "Failed" }
            Relay.syncPushAsync(this, Store.relayBase(this))
            runOnUiThread {
                Toast.makeText(this, err ?: "Done.", if (err == null) Toast.LENGTH_SHORT else Toast.LENGTH_LONG).show()
                renderRemotes()
            }
        }
    }

    private fun confirmRemove(room: String, name: String) {
        AlertDialog.Builder(this)
            .setTitle("Remove \"$name\"?")
            .setMessage("You can add it back later with its code.")
            .setPositiveButton("Remove") { _, _ -> Store.removeRemote(this, room); statusState.remove(room); Relay.syncPushAsync(this, Store.relayBase(this)); renderRemotes() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- add / refresh ----------

    private fun addByCode() {
        val code = addCodeInput.text.toString()
        addCodeMsg.setTextColor(muted)
        addCodeMsg.text = "Looking for the remote…"
        val base = Store.relayBase(this)
        thread {
            try {
                val room = Relay.resolveCode(base, code)
                val info = Relay.probeInfo(base, room)
                    ?: throw RuntimeException("The remote didn't answer. Make sure the companion app is sharing, then try again.")
                if (info.id.isEmpty()) throw RuntimeException("The remote didn't answer. Make sure the companion app is sharing, then try again.")
                val rem = Store.upsertRemote(this, room, info.id, info.name, info.displays, info.reachable, info.batteryTone)
                statusState[room] = Relay.Status(true, sharing = false, appOpen = true, reachable = info.reachable, batteryTone = info.batteryTone)
                Relay.syncPushAsync(this, base)
                runOnUiThread {
                    addCodeInput.setText("")
                    addCodeMsg.setTextColor(green)
                    addCodeMsg.text = "Added ${rem.optString("name")}. It's under Online Remotes — tap Open and enter its PIN."
                    renderRemotes(); refreshRemotes()
                }
            } catch (e: Exception) {
                runOnUiThread { addCodeMsg.setTextColor(amber); addCodeMsg.text = e.message ?: "Couldn't add the remote." }
            }
        }
    }

    private fun refreshRemotes(manual: Boolean = false) {
        renderRemotes()
        if (probing) return
        probing = true
        val base = Store.relayBase(this)
        thread {
            try {
                if (Store.isLinked(this)) { Relay.syncPull(this, base); runOnUiThread { renderRemotes() } }
                val rooms = Store.remoteList(this).map { it.optString("room") }
                for (room in rooms) {
                    val st = Relay.probeStatus(base, room)
                    statusState[room] = st
                    if (st.live) { Store.setFlag(this, room, "reachable", st.reachable); Store.setFlag(this, room, "batteryTone", st.batteryTone) }
                }
            } finally {
                probing = false
                runOnUiThread { renderRemotes() }
            }
        }
    }

    // ---------- relay page ----------

    private fun buildRelayPage(): View {
        val col = backRow("Relay address")
        val c = card()
        c.addView(label("Remotes and this app must use the same relay. Leave blank to use the built-in AVA relay.", 13f, muted).apply { setPadding(0, 0, 0, dp(10)) })
        relayInput = input("relay address (https://…)", InputType.TYPE_TEXT_VARIATION_URI)
        val saved = Store.relayBase(this)
        relayInput.setText(if (Store.relayIsDefault(this)) "" else saved.replaceFirst(Regex("^https?://"), ""))
        c.addView(relayInput)
        relayStatus = label("", 13f, muted).apply { setPadding(0, 0, 0, dp(10)) }
        c.addView(relayStatus)
        c.addView(button("Save") {
            var u = relayInput.text.toString().trim().trimEnd('/')
            if (u.isEmpty()) { Store.setRelayUrl(this, null); relayStatus.setTextColor(green); relayStatus.text = "Using the built-in relay." }
            else {
                if (!u.startsWith("http://") && !u.startsWith("https://")) u = "https://$u"
                if (!u.startsWith("https://")) { relayStatus.setTextColor(amber); relayStatus.text = "The relay address must start with https://"; return@button }
                Store.setRelayUrl(this, u); relayStatus.setTextColor(green); relayStatus.text = "Saved. Remotes need the same relay address."
            }
            statusState.clear()
        })
        c.addView(button("Use built-in relay", primary = false) {
            relayInput.setText(""); Store.setRelayUrl(this, null); relayStatus.setTextColor(green); relayStatus.text = "Using the built-in relay."
            statusState.clear()
        })
        col.addView(c)
        return scroll(col)
    }

    // ---------- dealer info page ----------

    private fun buildDealerPage(): View {
        val col = backRow("Installer info")
        val c = card()
        c.addView(label("Shown on the remote's main screen as “Your Installer”, and saved to the owner's contacts from the QR there.", 13f, muted).apply { setPadding(0, 0, 0, dp(12)) })
        dNameInput = input("Business name"); c.addView(dNameInput)
        dPhoneInput = input("Phone", InputType.TYPE_CLASS_PHONE); c.addView(dPhoneInput)
        dEmailInput = input("Email", InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS); c.addView(dEmailInput)
        dWebsiteInput = input("Website", InputType.TYPE_TEXT_VARIATION_URI); c.addView(dWebsiteInput)

        c.addView(label("Logo (optional)", 14f, cText, bold = true).apply { setPadding(0, dp(6), 0, dp(6)) })
        dLogoPreview = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(96), dp(96)).apply { bottomMargin = dp(8) }
            scaleType = ImageView.ScaleType.FIT_CENTER; adjustViewBounds = true
        }
        c.addView(dLogoPreview)
        val logoRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        logoRow.addView(button("Choose logo", primary = false) {
            startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("image/*"), REQUEST_LOGO)
        }.apply { layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { rightMargin = dp(8) } })
        logoRow.addView(button("Clear", primary = false) {
            logoDataUrl = ""; dLogoPreview.setImageBitmap(null)
        }.apply { layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f) })
        c.addView(logoRow)

        dealerSaveMsg = label("", 13f, muted).apply { setPadding(0, dp(10), 0, dp(8)) }
        c.addView(dealerSaveMsg)
        c.addView(button("Save") {
            Store.setDealer(this, dNameInput.text.toString(), dPhoneInput.text.toString(),
                dEmailInput.text.toString(), dWebsiteInput.text.toString(), logoDataUrl)
            Relay.syncPushAsync(this, Store.relayBase(this))
            dealerSaveMsg.setTextColor(green)
            dealerSaveMsg.text = "Saved. Use a remote's ⋮ menu ▸ “Push my installer info” to send it."
        })
        col.addView(c)
        return scroll(col)
    }

    private fun loadDealerFields() {
        dNameInput.setText(Store.dealerName(this))
        dPhoneInput.setText(Store.dealerPhone(this))
        dEmailInput.setText(Store.dealerEmail(this))
        dWebsiteInput.setText(Store.dealerWebsite(this))
        logoDataUrl = Store.dealerLogo(this)
        showLogoPreview(logoDataUrl)
        dealerSaveMsg.text = ""
    }

    private fun showLogoPreview(dataUrl: String) {
        val bmp = decodeDataUrl(dataUrl)
        dLogoPreview.setImageBitmap(bmp)
    }

    private fun decodeDataUrl(dataUrl: String): Bitmap? {
        return try {
            val b64 = dataUrl.substringAfter(",", "")
            if (b64.isEmpty()) return null
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Exception) { null }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_LOGO && resultCode == Activity.RESULT_OK) {
            val uri: Uri = data?.data ?: return
            thread {
                try {
                    val src = contentResolver.openInputStream(uri).use { BitmapFactory.decodeStream(it) } ?: return@thread
                    val max = 220
                    val scale = minOf(1f, max.toFloat() / maxOf(src.width, src.height))
                    val out = if (scale < 1f) Bitmap.createScaledBitmap(src, (src.width * scale).toInt().coerceAtLeast(1), (src.height * scale).toInt().coerceAtLeast(1), true) else src
                    val bos = ByteArrayOutputStream()
                    out.compress(Bitmap.CompressFormat.PNG, 100, bos)
                    val url = "data:image/png;base64," + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
                    runOnUiThread { logoDataUrl = url; dLogoPreview.setImageBitmap(out) }
                } catch (_: Exception) {
                    runOnUiThread { Toast.makeText(this, "Couldn't read that image.", Toast.LENGTH_LONG).show() }
                }
            }
        } else if (requestCode == REQUEST_SENDFILE && resultCode == Activity.RESULT_OK) {
            val uri: Uri = data?.data ?: return
            sendPickedFile(uri)
        }
    }

    /** Menu entry: open the remote (if needed) and then the file picker. */
    private fun startSendFile(room: String) {
        val liveHere = page == "live" && views.firstOrNull()?.room == room
        if (liveHere && views.firstOrNull()?.ready == true) { launchFilePicker(); return }
        pendingSendRoom = room
        openRemote(room)
    }

    private fun launchFilePicker() {
        if (views.firstOrNull()?.ready != true) {
            Toast.makeText(this, "Open a remote and wait for its screen, then tap Send.", Toast.LENGTH_LONG).show()
            return
        }
        // Try the Storage Access Framework picker first, then fall back to a GET_CONTENT chooser
        // (some devices — e.g. TV boxes — have no ACTION_OPEN_DOCUMENT handler).
        val open = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        try {
            startActivityForResult(open, REQUEST_SENDFILE)
            return
        } catch (_: Exception) {}
        val get = Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        try {
            startActivityForResult(Intent.createChooser(get, "Choose a file to send"), REQUEST_SENDFILE)
        } catch (_: Exception) {
            Toast.makeText(this, "No file picker is installed on this device. Install a Files app and try again.", Toast.LENGTH_LONG).show()
        }
    }

    private fun sendPickedFile(uri: Uri) {
        val v = views.firstOrNull() ?: return
        val cr = contentResolver
        var name = "file"; var size = -1L
        try {
            cr.query(uri, null, null, null, null)?.use { cur ->
                if (cur.moveToFirst()) {
                    val ni = cur.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (ni >= 0 && !cur.isNull(ni)) name = cur.getString(ni) ?: name
                    val si = cur.getColumnIndex(android.provider.OpenableColumns.SIZE)
                    if (si >= 0 && !cur.isNull(si)) size = cur.getLong(si)
                }
            }
        } catch (_: Exception) {}
        val mime = cr.getType(uri) ?: "application/octet-stream"
        Toast.makeText(this, "Sending $name…", Toast.LENGTH_SHORT).show()
        v.sendFile(name, mime, size,
            openStream = { cr.openInputStream(uri) ?: throw RuntimeException("Couldn't open the file.") },
            onProgress = { },
            onError = { msg -> Toast.makeText(this, "Couldn't send: $msg", Toast.LENGTH_LONG).show() })
    }

    // ---------- dealer sync page ----------

    private fun genSyncCode(): String {
        val up = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"; val lo = "abcdefghijklmnopqrstuvwxyz"
        val dg = "0123456789"; val sy = "!@#\$%&*?+=_-"
        val all = up + lo + dg + sy
        val r = java.security.SecureRandom()
        val chars = mutableListOf(up[r.nextInt(up.length)], lo[r.nextInt(lo.length)], dg[r.nextInt(dg.length)], sy[r.nextInt(sy.length)])
        for (i in 4 until 8) chars.add(all[r.nextInt(all.length)])
        for (i in chars.size - 1 downTo 1) { val j = r.nextInt(i + 1); val t = chars[i]; chars[i] = chars[j]; chars[j] = t }
        return chars.joinToString("")
    }

    private fun buildSyncPage(): View {
        val col = backRow("Dealer Sync")
        val c = card()
        c.addView(label("Link your apps so they share one remote list. Create a code here, then enter it in your other apps.", 13f, muted).apply { setPadding(0, 0, 0, dp(10)) })
        syncStateLabel = label("", 13f, muted); c.addView(syncStateLabel)

        syncLinkedBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, 0) }
        syncCodeField = EditText(this).apply {
            isFocusable = false; setTextColor(cText)
            background = GradientDrawable().apply { setColor(Color.parseColor("#1B1D22")); cornerRadius = dp(10).toFloat() }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }
        }
        syncLinkedBox.addView(syncCodeField)
        syncLinkedBox.addView(button("Copy code", primary = false) {
            val clip = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clip.setPrimaryClip(android.content.ClipData.newPlainText("sync code", Store.syncCode(this)))
            Toast.makeText(this, "Code copied.", Toast.LENGTH_SHORT).show()
        })
        syncLinkedBox.addView(button("Sync now", primary = false) { syncActionAsync("now", null) })
        syncLinkedBox.addView(button("Unlink this app", primary = false) { Store.clearSyncCode(this); renderSyncPage(); syncMsg.setTextColor(muted); syncMsg.text = "Unlinked. This app now keeps its own list." })
        c.addView(syncLinkedBox)

        syncUnlinkedBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, 0) }
        syncUnlinkedBox.addView(button("Create a sync code", primary = false) { syncActionAsync("create", genSyncCode()) })
        syncInput = input("enter 8-character code")
        syncUnlinkedBox.addView(syncInput)
        syncUnlinkedBox.addView(button("Link with code", primary = false) {
            val code = syncInput.text.toString().trim()
            if (!Regex("^([A-Za-z0-9!@#\$%&*?+=_-]{8}|[A-Za-z0-9_-]{16,64})$").matches(code)) { syncMsg.setTextColor(amber); syncMsg.text = "That doesn't look like a sync code." }
            else syncActionAsync("link", code)
        })
        c.addView(syncUnlinkedBox)

        syncMsg = label("", 13f, muted).apply { setPadding(0, dp(10), 0, 0) }
        c.addView(syncMsg)
        col.addView(c)
        return scroll(col)
    }

    private fun renderSyncPage() {
        if (!::syncStateLabel.isInitialized) return
        val linked = Store.isLinked(this)
        syncLinkedBox.visibility = if (linked) View.VISIBLE else View.GONE
        syncUnlinkedBox.visibility = if (linked) View.GONE else View.VISIBLE
        syncStateLabel.setTextColor(if (linked) green else muted)
        syncStateLabel.text = if (linked) "Linked. This app shares its remote list with your other apps." else "Not linked."
        if (linked) syncCodeField.setText(Store.syncCode(this))
    }

    private fun syncActionAsync(action: String, code: String?) {
        syncMsg.setTextColor(muted); syncMsg.text = "Working…"
        val base = Store.relayBase(this)
        thread {
            var ok = true
            when (action) {
                "create", "link" -> {
                    Store.setSyncCode(this, code ?: "")
                    ok = Relay.syncPush(this, base)
                    if (!ok) Store.clearSyncCode(this)
                }
                "now" -> ok = Relay.syncPush(this, base)
            }
            runOnUiThread {
                renderSyncPage()
                if (ok) {
                    syncMsg.setTextColor(green)
                    syncMsg.text = when (action) {
                        "create" -> "Linked. Copy this code into your other apps."
                        "link" -> "Linked. Your remotes will appear in a moment."
                        else -> "Synced."
                    }
                    renderRemotes(); refreshRemotes()
                } else {
                    syncMsg.setTextColor(amber)
                    syncMsg.text = "Couldn't reach the relay. Check the relay address and try again."
                }
            }
        }
    }

    // ---------- live page ----------

    private fun buildLivePage(): View {
        val pageRoot = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK) }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10)); setBackgroundColor(surface)
        }
        topBar.addView(TextView(this).apply { text = "‹ Disconnect"; textSize = 15f; setTextColor(accent); setOnClickListener { stopLive() } })
        liveTitle = label("", 15f, cText, bold = true).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        topBar.addView(liveTitle)
        liveChip = label("Connecting", 12f, muted)
        topBar.addView(liveChip)
        col.addView(topBar)

        stage = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        col.addView(stage)

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setBackgroundColor(surface)
            setPadding(dp(6), dp(6), dp(6), dp(6)); gravity = Gravity.CENTER
        }
        fun ctlKey(labelText: String, keycode: Int) = bar.addView(ctlButton(labelText) { views.firstOrNull()?.send(org.json.JSONObject().put("type", "key").put("keycode", keycode)) })
        ctlKey("‹ Back", 4)
        ctlKey("⌂ Home", 3)
        ctlKey("▭ Recents", 187)
        bar.addView(ctlButton("↑") { views.firstOrNull()?.scroll(1) })
        bar.addView(ctlButton("↓") { views.firstOrNull()?.scroll(-1) })
        bar.addView(ctlButton("⌨ Type") { typeDialog() })
        bar.addView(ctlButton("⇪ Send") { launchFilePicker() })
        col.addView(bar)

        pageRoot.addView(col)
        return pageRoot
    }

    private fun ctlButton(s: String, onClick: () -> Unit) = Button(this).apply {
        text = s; isAllCaps = false; textSize = 13f; setTextColor(cText)
        background = GradientDrawable().apply { setColor(Color.parseColor("#1B1D22")); cornerRadius = dp(8).toFloat() }
        layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { leftMargin = dp(3); rightMargin = dp(3) }
        setOnClickListener { onClick() }
    }

    private fun typeDialog() {
        val v = views.firstOrNull() ?: return
        val et = EditText(this).apply { inputType = InputType.TYPE_CLASS_TEXT }
        AlertDialog.Builder(this)
            .setTitle("Type on the remote")
            .setView(et)
            .setPositiveButton("Send") { _, _ ->
                val t = et.text.toString()
                if (t.isNotEmpty()) v.send(org.json.JSONObject().put("type", "text").put("text", t))
            }
            .setNeutralButton("Enter") { _, _ -> v.send(org.json.JSONObject().put("type", "key").put("keycode", 66)) }
            .setNegativeButton("Backspace") { _, _ -> v.send(org.json.JSONObject().put("type", "key").put("keycode", 67)) }
            .show()
    }

    private fun openRemote(room: String) {
        val rem = Store.remote(this, room) ?: return
        val base = Store.relayBase(this)
        liveTitle.text = rem.optString("name")
        liveChip.text = "Connecting"
        stage.removeAllViews()

        val displaysArr = rem.optJSONArray("displays") ?: JSONArray().put(org.json.JSONObject().put("id", 0))
        val ids = ArrayList<Int>()
        for (i in 0 until displaysArr.length()) ids.add(displaysArr.optJSONObject(i)?.optInt("id", 0) ?: 0)
        if (ids.isEmpty()) ids.add(0)
        ids.sortWith(compareBy({ if (it == 0) -1 else 1 }, { it }))

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        }
        val built = ArrayList<ScreenView>()
        for (id in ids) {
            val sv = ScreenView(this, base, room, id, if (id == 0) "Screen" else "Screen $id",
                onNeedPin = { view, wrong -> runOnUiThread { askPin(view, wrong, rem.optString("name")) } },
                onName = { name -> runOnUiThread { if (name.isNotEmpty()) liveTitle.text = name } },
                onStateChanged = { runOnUiThread { updateLiveChip() } })
            if (id == 0) {
                sv.onReady = { runOnUiThread { if (pendingSendRoom == room) { pendingSendRoom = null; launchFilePicker() } } }
                sv.onFileResult = { ok, n -> runOnUiThread {
                    Toast.makeText(this, if (ok) "Sent to the remote: $n" else "The remote couldn't save the file.", Toast.LENGTH_LONG).show()
                } }
            }
            sv.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
                .apply { topMargin = dp(4); bottomMargin = dp(4) }
            container.addView(sv)
            built.add(sv)
        }
        stage.addView(container)
        views = built
        showPage("live")
        for (v in built) v.connect()
        updateLiveChip()
    }

    private fun updateLiveChip() {
        if (views.isEmpty()) { liveChip.text = "Connecting"; liveChip.setTextColor(muted); return }
        when {
            views.any { it.failed } -> { liveChip.text = "Problem"; liveChip.setTextColor(amber) }
            views.all { it.livePainted } -> { liveChip.text = "● Live"; liveChip.setTextColor(green) }
            else -> { liveChip.text = "Connecting"; liveChip.setTextColor(muted) }
        }
    }

    private fun askPin(view: ScreenView, wrong: Boolean, name: String) {
        pendingPinView = view
        val et = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER; hint = "6-digit PIN"
        }
        AlertDialog.Builder(this)
            .setTitle("Enter the PIN for $name")
            .setMessage(if (wrong) "That PIN didn't match. Try again." else "Enter the 6-digit Pairing PIN shown on the remote.")
            .setView(et)
            .setCancelable(false)
            .setPositiveButton("Pair") { _, _ ->
                val pin = et.text.toString().filter { it.isDigit() }
                if (pin.length == 6) view.auth(pin) else askPin(view, true, name)
            }
            .setNegativeButton("Cancel") { _, _ -> stopLive() }
            .show()
    }

    private fun stopLive() {
        for (v in views) v.close()
        views = emptyList()
        stage.removeAllViews()
        pendingPinView = null
        showPage("devices")
    }
}
