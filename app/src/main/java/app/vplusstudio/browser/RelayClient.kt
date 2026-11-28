package app.vplusstudio.browser

import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Keeps a WebSocket open to the relay and hands every command to [onCommand]. Reconnects with backoff. */
class RelayClient(
    private val urlProvider: () -> String,
    private val tokenProvider: () -> String,
    private val onState: (State, String) -> Unit,
    private val onCommand: (JSONObject) -> Unit,
) {
    enum class State { OFF, CONNECTING, CONNECTED, ERROR }

    private val main = Handler(Looper.getMainLooper())
    private val client = OkHttpClient.Builder()
        .pingInterval(25, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private var ws: WebSocket? = null
    private var wanted = false
    private var backoffMs = 1000L
    private var generation = 0

    fun start() {
        if (wanted) return
        wanted = true
        connect()
    }

    fun stop() {
        wanted = false
        generation++
        main.removeCallbacksAndMessages(null)
        ws?.close(1000, "stopped")
        ws = null
        onState(State.OFF, "")
    }

    fun restart() { stop(); start() }

    fun send(obj: JSONObject) { ws?.send(obj.toString()) }

    private fun connect() {
        val gen = ++generation
        onState(State.CONNECTING, "")
        val req = Request.Builder()
            .url(urlProvider())
            .header("Authorization", "Bearer " + tokenProvider())
            .build()
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                main.post {
                    if (gen != generation) return@post
                    backoffMs = 1000L
                    onState(State.CONNECTED, "")
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text == "pong") return
                val obj = try { JSONObject(text) } catch (e: Exception) { return }
                main.post { if (gen == generation) onCommand(obj) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                main.post { if (gen == generation) retry(if (code == 4000) "התחברה מכשיר אחר" else "") }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val why = when (response?.code) {
                    403 -> "הטוקן לא תואם לצימוד"
                    404, 522, 530 -> "השרת לא נמצא"
                    null -> "אין חיבור"
                    else -> "שגיאה " + response.code
                }
                main.post { if (gen == generation) retry(why) }
            }
        })
    }

    private fun retry(why: String) {
        ws = null
        if (!wanted) return
        onState(State.ERROR, why)
        main.postDelayed({ if (wanted) connect() }, backoffMs)
        backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
    }
}
