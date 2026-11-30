package app.vplusstudio.browser

import android.content.Context
import java.security.SecureRandom
import android.util.Base64

class Prefs(context: Context) {
    private val p = context.getSharedPreferences("vplus_browser", Context.MODE_PRIVATE)

    var relayUrl: String
        get() = p.getString("relay", DEFAULT_RELAY) ?: DEFAULT_RELAY
        set(v) = p.edit().putString("relay", v).apply()

    var lastUrl: String
        get() = p.getString("last_url", HOME) ?: HOME
        set(v) = p.edit().putString("last_url", v).apply()

    /** Open tabs (URLs) and the selected one, restored on the next start. */
    var tabUrls: List<String>
        get() = (p.getString("tabs", "") ?: "").split("\n").filter { it.isNotBlank() }
        set(v) = p.edit().putString("tabs", v.joinToString("\n")).apply()

    var tabIndex: Int
        get() = p.getInt("tab_index", 0)
        set(v) = p.edit().putInt("tab_index", v).apply()

    /** Text size for every page, 1.0 = 100% .. 2.0 = 200% (pinch with two fingers). */
    var textScale: Float
        get() = p.getFloat("text_scale", 1f)
        set(v) = p.edit().putFloat("text_scale", v).apply()

    /** Text size per site (host without www./m.), 1.0 .. 2.0. Sites not in the map use 1.0. */
    fun siteScale(host: String): Float {
        val o = try { org.json.JSONObject(p.getString("site_text", "{}") ?: "{}") } catch (_: Exception) { org.json.JSONObject() }
        return o.optDouble(host, 1.0).toFloat()
    }

    fun setSiteScale(host: String, scale: Float) {
        if (host.isEmpty()) return
        val o = try { org.json.JSONObject(p.getString("site_text", "{}") ?: "{}") } catch (_: Exception) { org.json.JSONObject() }
        if (scale <= 1.001f) o.remove(host) else o.put(host, scale.toDouble())
        p.edit().putString("site_text", o.toString()).apply()
    }

    /** Last Claude Code page in the panel (so it reopens the same conversation). */
    var claudeUrl: String
        get() = p.getString("claude_url", CLAUDE_HOME) ?: CLAUDE_HOME
        set(v) = p.edit().putString("claude_url", v).apply()

    /** Text size while the Claude panel is open, 1.0 .. 1.5. */
    var panelScale: Float
        get() = p.getFloat("panel_scale", 1f)
        set(v) = p.edit().putFloat("panel_scale", v).apply()

    var desktopMode: Boolean
        get() = p.getBoolean("desktop", false)
        set(v) = p.edit().putBoolean("desktop", v).apply()

    /** Hide ads on every page until the owner turns it off (menu). */
    var hideAds: Boolean
        get() = p.getBoolean("hide_ads", false)
        set(v) = p.edit().putBoolean("hide_ads", v).apply()

    var remoteEnabled: Boolean
        get() = p.getBoolean("remote", true)
        set(v) = p.edit().putBoolean("remote", v).apply()

    /** Pairing token shared with the Claude Code session (saved there through the secure credential form). */
    val token: String
        get() = p.getString("token", null) ?: newToken()

    fun newToken(): String {
        val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
        val t = "vb_" + Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        p.edit().putString("token", t).apply()
        return t
    }

    companion object {
        const val DEFAULT_RELAY = "wss://browser-relay.vplusstudio.app/phone"
        const val HOME = "https://www.google.com"
        const val CLAUDE_HOME = "https://claude.ai/code"
    }
}
