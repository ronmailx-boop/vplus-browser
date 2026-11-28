package app.vplusstudio.browser

import android.app.Application
import android.content.Context
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings

class App : Application() {
    val runtime: GeckoRuntime by lazy {
        val builder = GeckoRuntimeSettings.Builder()
            .consoleOutput(false)
            .aboutConfigEnabled(false)
            .forceUserScalableEnabled(true) // pinch-zoom also on sites that block it
        val rt = GeckoRuntime.create(this, builder.build())
        // Text size is set per site (MainActivity.applySiteTextSize); start at 100%.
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
