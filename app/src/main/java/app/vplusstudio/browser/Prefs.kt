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

    var desktopMode: Boolean
        get() = p.getBoolean("desktop", false)
        set(v) = p.edit().putBoolean("desktop", v).apply()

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
    }
}
