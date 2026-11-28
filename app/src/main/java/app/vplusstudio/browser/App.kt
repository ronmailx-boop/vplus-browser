package app.vplusstudio.browser

import android.app.Application
import android.content.Context
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings

class App : Application() {
    val runtime: GeckoRuntime by lazy {
        // Page zoom ("display size" for the web): a higher display density makes every site lay out for a
        // narrower screen, so pages grow and still fit the width. Read once at start; changing it restarts the app.
        val zoom = Prefs(this).textScale.coerceIn(1f, 2f)
        val builder = GeckoRuntimeSettings.Builder()
            .consoleOutput(false)
            .aboutConfigEnabled(false)
            .forceUserScalableEnabled(true) // pinch-zoom also on sites that block it
        if (zoom > 1.001f) builder.displayDensityOverride(resources.displayMetrics.density * zoom)
        val rt = GeckoRuntime.create(this, builder.build())
        // Older versions enlarged only the font (text spilled off the screen): keep that at 100%.
        rt.settings.setAutomaticFontSizeAdjustment(false)
        rt.settings.setFontSizeFactor(1f)
        rt
    }

    override fun onCreate() {
        super.onCreate()
        // Keep the last crash so the next start can show it and Claude can read it (info command).
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                getSharedPreferences(CRASH_PREFS, Context.MODE_PRIVATE).edit()
                    .putString("crash", android.util.Log.getStackTraceString(e).take(4000))
                    .putBoolean("shown", false)
                    .commit()
            } catch (_: Throwable) {}
            previous?.uncaughtException(t, e)
        }
    }

    companion object {
        private const val CRASH_PREFS = "crash"

        /** The last crash once (null after it was shown). */
        fun lastCrash(c: Context): String? {
            val p = c.getSharedPreferences(CRASH_PREFS, Context.MODE_PRIVATE)
            if (p.getBoolean("shown", true)) return null
            p.edit().putBoolean("shown", true).apply()
            return p.getString("crash", null)
        }

        fun crashText(c: Context): String =
            c.getSharedPreferences(CRASH_PREFS, Context.MODE_PRIVATE).getString("crash", "") ?: ""
    }
}
