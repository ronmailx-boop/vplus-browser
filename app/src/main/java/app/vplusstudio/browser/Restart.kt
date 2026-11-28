package app.vplusstudio.browser

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Process

/**
 * Restarts the app process (the Gecko engine reads the display density only at start).
 * A tiny activity in its own process kills the main process and starts the browser again.
 */
class Restart : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Process.killProcess(intent.getIntExtra(KEY_PID, -1))
        startActivity(
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        )
        finish()
        Runtime.getRuntime().exit(0)
    }

    companion object {
        private const val KEY_PID = "pid"

        fun now(context: Context) {
            context.startActivity(
                Intent(context, Restart::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(KEY_PID, Process.myPid())
            )
            if (context is Activity) context.finish()
            Runtime.getRuntime().exit(0)
        }
    }
}
