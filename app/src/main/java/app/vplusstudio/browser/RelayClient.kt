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
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private var ws: WebSocket? = null
    private var wanted = false
    private var backoffMs = 1000L
    private var generation = 0
    private var lastPong = 0L

    // Protocol-level pings are not answered reliably by the relay (hibernating Durable Object), so the app
    // sends a text "ping" that the relay auto-answers with "pong"; no pong for 50 s means the socket is dead.
    private val heartbeat = object : Runnable {
        override fun run() {
            val w = ws ?: return
            if (System.currentTimeMillis() - lastPong > 50_000) {
                w.cancel()
                return
            }
            w.send("ping")
            main.postDelayed(this, 15_000)
        }
    }

    // The bar used to say "connected" while the relay had no open socket from this phone (Claude saw
    // "phone not connected"). Every 30 s ask the relay itself, with the same /status Claude uses;
    // two "no" answers in a row mean our socket is a ghost: drop it and reconnect.
    private var ghostChecks = 0
    private val verify: Runnable = object : Runnable {
        override fun run() {
            val w = ws ?: return
            val gen = generation
            val url = urlProvider().replaceFirst(Regex("^ws", RegexOption.IGNORE_CASE), "http")
                .replace(Regex("/phone/?$"), "/status")
            val req = Request.Builder().url(url).header("Authorization", "Bearer " + tokenProvider()).build()
            client.newCall(req).enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    main.post { if (gen == generation) main.postDelayed(verify, 30_000) }
                }

                override fun onResponse(call: okhttp3.Call, response: Response) {
                    val connected = response.use {
                        if (!it.isSuccessful) null
                        else try { JSONObject(it.body?.string() ?: "").optBoolean("phoneConnected", true) }
                        catch (e: Exception) { null }
                    }
                    main.post {
                        if (gen != generation || ws !== w) return@post
                        ghostChecks = if (connected == false) ghostChecks + 1 else 0
                        if (ghostChecks >= 2) {
                            ghostChecks = 0
                            generation++
                            w.cancel()
                            retry("החיבור נפל")
                        } else main.postDelayed(verify, if (connected == false) 5_000 else 30_000)
                    }
                }
            })
        }
    }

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
                    lastPong = System.currentTimeMillis()
                    main.removeCallbacks(heartbeat)
                    main.postDelayed(heartbeat, 15_000)
                    ghostChecks = 0
                    main.removeCallbacks(verify)
                    main.postDelayed(verify, 10_000)
                    onState(State.CONNECTED, "")
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text == "pong") { main.post { if (gen == generation) lastPong = System.currentTimeMillis() }; return }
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
        main.removeCallbacks(heartbeat)
        main.removeCallbacks(verify)
        ws = null
        if (!wanted) return
        onState(State.ERROR, why)
        main.postDelayed({ if (wanted) connect() }, backoffMs)
        backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
    }
}
