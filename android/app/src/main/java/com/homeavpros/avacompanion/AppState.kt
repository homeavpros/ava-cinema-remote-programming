package com.homeavpros.avacompanion

import android.content.Context
import java.security.SecureRandom

/** State shared between the screen, the streaming service and the control service. */
object AppState {
    const val TCP_PORT = 47801      // the computer connects here
    const val BEACON_PORT = 47800   // we announce ourselves here (UDP broadcast)

    @Volatile var sharing = false
    @Volatile var appOpen = false   // the companion UI is in the foreground
    @Volatile var connectedComputer: String? = null
    @Volatile var lastError: String? = null

    /** Last hardware keys pressed on the remote (for the Keypad test section). */
    val recentKeys = java.util.concurrent.ConcurrentLinkedDeque<String>()
    fun noteKey(text: String) {
        recentKeys.addFirst(text)
        while (recentKeys.size > 6) recentKeys.pollLast()
    }

    private const val PREFS = "companion"
    private val random = SecureRandom()

    /** A 6-digit PIN shown on the remote. A computer must enter it once to pair. */
    fun pin(ctx: Context): String {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var pin = prefs.getString("pin", null)
        if (pin == null) {
            pin = String.format("%06d", random.nextInt(1_000_000))
            prefs.edit().putString("pin", pin).apply()
        }
        return pin
    }

    /** A name the user set for this remote, overriding the Android device name. */
    fun remoteName(ctx: Context): String? =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("remoteName", null)?.takeIf { it.isNotBlank() }

    fun setRemoteName(ctx: Context, name: String) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        val n = name.trim()
        if (n.isEmpty()) p.remove("remoteName") else p.putString("remoteName", n.take(60))
        p.apply()
    }

    /** Keep a background connection to the relay so the desktop can locate/reach this remote
     *  even when nobody has started sharing. Default on (these are dealer installs). */
    fun alwaysReachable(ctx: Context) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("alwaysReachable", true)

    fun setAlwaysReachable(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("alwaysReachable", on).apply()
    }

    /** Beep every few minutes when the battery is at/below 10% and not charging, so a
     *  dealer-installed remote gets plugged back in before it dies. Default on. */
    fun batteryTone(ctx: Context) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("batteryTone", true)

    fun setBatteryTone(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("batteryTone", on).apply()
    }

    /** The user can mute the low-battery tone for 4 hours from the on-screen popup. */
    fun batteryMuteUntil(ctx: Context) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("batteryMuteUntil", 0L)

    fun muteBatteryTone(ctx: Context, hours: Int = 4) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong("batteryMuteUntil", System.currentTimeMillis() + hours * 3_600_000L).apply()
    }

    fun clearBatteryMute(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("batteryMuteUntil").apply()
    }

    /** The installing dealer's contact info, pushed from the desktop app, shown on the main page. */
    fun dealerName(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("dealerName", "") ?: ""
    fun dealerPhone(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("dealerPhone", "") ?: ""
    fun dealerEmail(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("dealerEmail", "") ?: ""
    fun dealerWebsite(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("dealerWebsite", "") ?: ""
    /** The dealer's logo as a base64 data URL (or ""). Shown left of the details on the main page. */
    fun dealerLogo(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("dealerLogo", "") ?: ""
    fun hasDealer(ctx: Context) = dealerName(ctx).isNotEmpty() || dealerPhone(ctx).isNotEmpty() ||
        dealerEmail(ctx).isNotEmpty() || dealerWebsite(ctx).isNotEmpty() || dealerLogo(ctx).isNotEmpty()

    fun setDealer(ctx: Context, name: String, phone: String, email: String, website: String, logo: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("dealerName", name.trim().take(80))
            .putString("dealerPhone", phone.trim().take(40))
            .putString("dealerEmail", email.trim().take(120))
            .putString("dealerWebsite", website.trim().take(120))
            .putString("dealerLogo", logo.take(400_000))
            .apply()
    }

    fun newPin(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("pin").apply()
    }

    /** Computers that entered the PIN get a random token so they don't need it again. */
    fun isTrusted(ctx: Context, token: String): Boolean {
        if (token.length < 16) return false
        val set = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet("tokens", emptySet()) ?: emptySet()
        return token in set
    }

    fun trustNewComputer(ctx: Context): String {
        val bytes = ByteArray(24).also { random.nextBytes(it) }
        val token = bytes.joinToString("") { "%02x".format(it) }
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val set = HashSet(prefs.getStringSet("tokens", emptySet()) ?: emptySet())
        set.add(token)
        prefs.edit().putStringSet("tokens", set).apply()
        return token
    }

    fun forgetComputers(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("tokens").apply()
        newPin(ctx)
    }

    /** Hide this remote's on-screen keyboard while a computer is connected (typing comes from the computer). */
    fun hideKeyboardWhenConnected(ctx: Context) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("hideKeyboard", true)

    fun setHideKeyboardWhenConnected(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("hideKeyboard", on).apply()
        updateKeyboard(ctx)
    }

    /** Apply the setting now: hidden only while a computer is connected and the setting is on. */
    fun updateKeyboard(ctx: Context) {
        val hide = connectedComputer != null && hideKeyboardWhenConnected(ctx)
        android.os.Handler(android.os.Looper.getMainLooper()).post { ControlService.instance?.setKeyboardHidden(hide) }
    }
}
