package com.homeavpros.avadealer

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * All persistent state for the dealer app, in SharedPreferences:
 *   - the relay address (defaults to the built-in homeavpros relay)
 *   - saved remotes (keyed by relay room), each with its pairing token and flags
 *   - the dealer's own contact info, which can be pushed to any remote
 */
object Store {
    private const val PREFS = "dealer"
    const val DEFAULT_RELAY = "https://ava-remote-relay.holy-dawn-5738.workers.dev"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---------- relay ----------

    fun relayBase(ctx: Context): String =
        (prefs(ctx).getString("relayUrl", null) ?: DEFAULT_RELAY).trimEnd('/')

    fun relayIsDefault(ctx: Context): Boolean = prefs(ctx).getString("relayUrl", null) == null

    fun setRelayUrl(ctx: Context, url: String?) {
        val e = prefs(ctx).edit()
        if (url.isNullOrBlank()) e.remove("relayUrl") else e.putString("relayUrl", url.trimEnd('/'))
        e.apply()
    }

    // ---------- saved remotes ----------

    fun loadRemotes(ctx: Context): JSONObject =
        try { JSONObject(prefs(ctx).getString("remotes", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }

    private fun saveRemotes(ctx: Context, o: JSONObject) =
        prefs(ctx).edit().putString("remotes", o.toString()).apply()

    fun remote(ctx: Context, room: String): JSONObject? = loadRemotes(ctx).optJSONObject(room)

    fun remoteList(ctx: Context): List<JSONObject> {
        val o = loadRemotes(ctx)
        val out = ArrayList<JSONObject>()
        for (k in o.keys()) o.optJSONObject(k)?.let { out.add(it) }
        return out
    }

    fun normDisplays(d: JSONArray?): JSONArray {
        val out = JSONArray()
        if (d != null && d.length() > 0) {
            var i = 0
            while (i < d.length() && i < 8) {
                val x = d.optJSONObject(i)
                if (x != null) out.put(JSONObject()
                    .put("id", x.optInt("id", 0))
                    .put("width", x.optInt("width", 0))
                    .put("height", x.optInt("height", 0)))
                i++
            }
        }
        if (out.length() == 0) out.put(JSONObject().put("id", 0).put("width", 0).put("height", 0))
        return out
    }

    fun upsertRemote(ctx: Context, room: String, id: String, name: String, displays: JSONArray, reachable: Boolean, batteryTone: Boolean): JSONObject {
        val all = loadRemotes(ctx)
        val prev = all.optJSONObject(room)
        val rem = JSONObject()
            .put("room", room)
            .put("id", id.take(64))
            .put("name", (if (name.isBlank()) "AVA Remote" else name).take(80))
            .put("displays", normDisplays(displays))
            .put("token", prev?.optString("token") ?: "")
            .put("reachable", reachable)
            .put("batteryTone", batteryTone)
        all.put(room, rem)
        saveRemotes(ctx, all)
        return rem
    }

    fun removeRemote(ctx: Context, room: String) {
        val all = loadRemotes(ctx)
        all.remove(room)
        saveRemotes(ctx, all)
    }

    fun getToken(ctx: Context, room: String): String = remote(ctx, room)?.optString("token") ?: ""

    fun setToken(ctx: Context, room: String, token: String) {
        val all = loadRemotes(ctx)
        all.optJSONObject(room)?.let { it.put("token", token); saveRemotes(ctx, all) }
    }

    fun setFlag(ctx: Context, room: String, key: String, value: Boolean) {
        val all = loadRemotes(ctx)
        all.optJSONObject(room)?.let { it.put(key, value); saveRemotes(ctx, all) }
    }

    // ---------- dealer contact info (pushed to remotes) ----------

    fun dealerName(ctx: Context) = prefs(ctx).getString("dealerName", "") ?: ""
    fun dealerPhone(ctx: Context) = prefs(ctx).getString("dealerPhone", "") ?: ""
    fun dealerEmail(ctx: Context) = prefs(ctx).getString("dealerEmail", "") ?: ""
    fun dealerWebsite(ctx: Context) = prefs(ctx).getString("dealerWebsite", "") ?: ""
    fun dealerLogo(ctx: Context) = prefs(ctx).getString("dealerLogo", "") ?: ""

    fun hasDealer(ctx: Context) = dealerName(ctx).isNotBlank() || dealerPhone(ctx).isNotBlank() ||
        dealerEmail(ctx).isNotBlank() || dealerWebsite(ctx).isNotBlank()

    fun setDealer(ctx: Context, name: String, phone: String, email: String, website: String, logo: String) {
        prefs(ctx).edit()
            .putString("dealerName", name.trim())
            .putString("dealerPhone", phone.trim())
            .putString("dealerEmail", email.trim())
            .putString("dealerWebsite", website.trim())
            .putString("dealerLogo", logo)
            .apply()
    }

    fun dealerJson(ctx: Context): JSONObject = JSONObject()
        .put("name", dealerName(ctx))
        .put("phone", dealerPhone(ctx))
        .put("email", dealerEmail(ctx))
        .put("website", dealerWebsite(ctx))
        .put("logo", dealerLogo(ctx))
}
